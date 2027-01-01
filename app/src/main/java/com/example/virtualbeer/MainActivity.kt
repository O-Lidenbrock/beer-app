package com.example.virtualbeer

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Keep screen awake and hide status/navigation bars for full-glass immersion
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setContent {
            BeerGlassScreen()
        }
    }
}

private data class Bubble(
    var xFraction: Float,
    var yFraction: Float,
    val radius: Float,
    val speed: Float,
    val wobblePhase: Float,
    val alpha: Float
)

private data class CondensationDrop(
    val xFraction: Float,
    val yFraction: Float,
    val radius: Float,
    val stretchY: Float
)

/**
 * Ice cream scoop state stored in isotropic glass coordinates normalized to glass height
 * (x in [0, aspect], y in [0, 1]), so gravity, buoyancy, and wall collisions behave
 * accurately at any screen aspect ratio and tilt angle.
 */
private data class IceCreamScoop(
    val x: Float,
    val y: Float,
    val vx: Float,
    val vy: Float,
    val rotationDeg: Float,
    val angularVelDeg: Float,
    val bubbleLife: Float,
    val hasSplashed: Boolean,
    val enteredGlass: Boolean
)

private const val MAX_SCOOPS = 10
private const val SCOOP_RADIUS_WIDTH_FRACTION = 0.38f

@Composable
fun BeerGlassScreen() {
    val context = LocalContext.current

    // Smoothed sensor gravity vector (points straight UP in device coords)
    var gravityX by remember { mutableFloatStateOf(0f) }
    var gravityY by remember { mutableFloatStateOf(9.81f) }
    var gravityZ by remember { mutableFloatStateOf(0f) }

    // Lateral linear acceleration impulse for shake/slosh feedback
    var linearAccelX by remember { mutableFloatStateOf(0f) }

    // Actual rendered canvas size
    val initMetrics = remember(context) { context.resources.displayMetrics }
    var canvasWidthPx by remember { mutableFloatStateOf(initMetrics.widthPixels.toFloat().coerceAtLeast(1f)) }
    var canvasHeightPx by remember { mutableFloatStateOf(initMetrics.heightPixels.toFloat().coerceAtLeast(1f)) }

    // Liquid physics state
    var fillLevel by remember { mutableFloatStateOf(0.88f) }
    var isRefilling by remember { mutableStateOf(false) }
    var liquidAngle by remember { mutableFloatStateOf(0f) }
    var angularVelocity by remember { mutableFloatStateOf(0f) }
    var liquidPitch by remember { mutableFloatStateOf(0f) }
    var pitchVelocity by remember { mutableFloatStateOf(0f) }
    var wavePhase by remember { mutableFloatStateOf(0f) }
    var waveAmplitudePx by remember { mutableFloatStateOf(initMetrics.heightPixels * 0.004f) }
    var pourState by remember {
        mutableStateOf(
            PourState(
                isPouring = false,
                intensity = 0f,
                pourRate = 0f,
                rimSegment = null,
                downX = 0f,
                downY = 1f,
                isPitchPour = false
            )
        )
    }
    var surfaceFrame by remember {
        mutableStateOf(
            LiquidPhysics.computeSurfaceFrame(
                width = canvasWidthPx,
                height = canvasHeightPx,
                liquidAngleDegrees = 0f,
                liquidPitchDegrees = 0f,
                fillLevel = 0.88f
            )
        )
    }
    val scoops = remember { mutableStateListOf<IceCreamScoop>() }

    // Rising carbonation bubbles distributed across the full rotated liquid surface
    val bubbles = remember {
        List(85) {
            Bubble(
                xFraction = Random.nextFloat(),
                yFraction = Random.nextFloat(),
                radius = Random.nextFloat() * 5.5f + 2f,
                speed = Random.nextFloat() * 0.24f + 0.09f,
                wobblePhase = Random.nextFloat() * (2f * PI.toFloat()),
                alpha = Random.nextFloat() * 0.45f + 0.25f
            )
        }
    }

    // Static condensation droplets on the outside of the glass
    val droplets = remember {
        List(45) {
            CondensationDrop(
                xFraction = Random.nextFloat(),
                yFraction = Random.nextFloat(),
                radius = Random.nextFloat() * 5.5f + 2f,
                stretchY = Random.nextFloat() * 0.6f + 1.05f
            )
        }
    }

    // Listen to Gravity sensor (falls back to Accelerometer if unavailable)
    // and optionally Linear Acceleration for lateral slosh impulses.
    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
        val accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val linearSensor = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        val useAccelFallback = gravitySensor == null

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                when (event.sensor.type) {
                    Sensor.TYPE_GRAVITY -> {
                        val alpha = 0.20f
                        gravityX += alpha * (event.values[0] - gravityX)
                        gravityY += alpha * (event.values[1] - gravityY)
                        gravityZ += alpha * (event.values[2] - gravityZ)
                    }

                    Sensor.TYPE_ACCELEROMETER -> if (useAccelFallback) {
                        val alpha = 0.18f
                        val prevX = gravityX
                        gravityX += alpha * (event.values[0] - gravityX)
                        gravityY += alpha * (event.values[1] - gravityY)
                        gravityZ += alpha * (event.values[2] - gravityZ)
                        val highPassX = (event.values[0] - prevX).coerceIn(-12f, 12f)
                        if (abs(highPassX) > 1.2f) {
                            linearAccelX = highPassX
                        }
                    }

                    Sensor.TYPE_LINEAR_ACCELERATION -> {
                        val rawX = event.values[0].coerceIn(-14f, 14f)
                        if (abs(rawX) > 0.7f) {
                            linearAccelX = rawX
                        }
                    }
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        gravitySensor?.let {
            sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }
        if (useAccelFallback) {
            accelSensor?.let {
                sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
            }
        }
        linearSensor?.let {
            sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }

        onDispose {
            sensorManager.unregisterListener(listener)
        }
    }

    // Frame-synced physics loop with sub-stepping for spring stability
    LaunchedEffect(Unit) {
        var lastTimeNanos = 0L
        while (true) {
            withFrameNanos { frameTimeNanos ->
                if (lastTimeNanos == 0L) {
                    lastTimeNanos = frameTimeNanos
                    return@withFrameNanos
                }
                val frameDt = ((frameTimeNanos - lastTimeNanos) / 1_000_000_000f)
                    .coerceIn(0.001f, 0.05f)
                lastTimeNanos = frameTimeNanos

                val w = canvasWidthPx.coerceAtLeast(1f)
                val h = canvasHeightPx.coerceAtLeast(1f)
                val aspect = w / h

                // Split large frames into smaller physics steps (<= 16 ms)
                val subSteps = max(1, (frameDt / 0.016f).toInt() + 1).coerceAtMost(4)
                val dt = frameDt / subSteps

                val isFlatFaceUp = LiquidPhysics.isLyingFlatFaceUp(gravityX, gravityY, gravityZ)
                val inPlaneG = hypot(gravityX, gravityY)
                val inPlaneStrength = (inPlaneG / 9.81f).coerceIn(0f, 1f)
                val targetAngle = if (inPlaneG > 1.2f) {
                    LiquidPhysics.targetAngleDegrees(gravityX, gravityY)
                } else {
                    0f
                }
                val targetPitch = Math.toDegrees(
                    LiquidPhysics.forwardPitchRadians(gravityX, gravityY, gravityZ).toDouble()
                ).toFloat().coerceIn(0f, 90f)

                var waveImpulse = 0f

                repeat(subSteps) {
                    // 1. Damped rotational slosh spring scaled smoothly by in-plane gravity
                    val angleDiff = LiquidPhysics.shortestAngleDelta(liquidAngle, targetAngle)
                    val effectiveStiffness = if (inPlaneG > 1.2f) {
                        30f * (0.20f + 0.80f * inPlaneStrength)
                    } else {
                        // Gentle leveling with no harsh snapping when resting flat
                        2.5f
                    }
                    val damping = if (inPlaneG > 1.2f) 4.4f else 6.0f
                    val sloshTorque = (linearAccelX * 36f).coerceIn(-480f, 480f)
                    val accel = angleDiff * effectiveStiffness - angularVelocity * damping + sloshTorque
                    angularVelocity += accel * dt
                    // Guard against runaway velocity on extreme shakes
                    angularVelocity = angularVelocity.coerceIn(-720f, 720f)
                    liquidAngle += angularVelocity * dt
                    // Normalize angle to [-180, 180]
                    liquidAngle = ((liquidAngle + 180f) % 360f + 360f) % 360f - 180f

                    // Decay linear shake impulse
                    linearAccelX *= (1f - (dt * 12f).coerceIn(0f, 1f))

                    // 2. Smooth forward-pitch spring (only activates when tilting top toward mouth)
                    val pitchAccel = (targetPitch - liquidPitch) * 24f - pitchVelocity * 7.2f
                    pitchVelocity += pitchAccel * dt
                    liquidPitch = (liquidPitch + pitchVelocity * dt).coerceIn(0f, 90f)

                    // 3. Exact volume-conserving surface frame
                    val frame = LiquidPhysics.computeSurfaceFrame(
                        width = w,
                        height = h,
                        liquidAngleDegrees = liquidAngle,
                        liquidPitchDegrees = liquidPitch,
                        fillLevel = fillLevel
                    )
                    surfaceFrame = frame

                    // 4. Exact hydrostatic rim-overflow pour detection & rate
                    val pour = LiquidPhysics.computePourState(
                        width = w,
                        height = h,
                        surfaceFrame = frame,
                        fillLevel = fillLevel,
                        liquidPitchDegrees = liquidPitch,
                        waveAmplitudePx = waveAmplitudePx,
                        isLyingFlatFaceUp = isFlatFaceUp
                    )
                    pourState = pour

                    // 5. Resolution-independent slosh wave dynamics
                    val restWavePx = h * 0.0032f
                    val sloshBoostPx = abs(angularVelocity) * (h * 0.00024f) +
                        abs(sloshTorque) * (h * 0.00004f) +
                        pour.intensity * (h * 0.007f)
                    val targetWavePx = (restWavePx + sloshBoostPx + waveImpulse)
                        .coerceAtMost(h * 0.036f)
                    waveAmplitudePx += (targetWavePx - waveAmplitudePx) * (dt * 7.5f).coerceIn(0f, 1f)
                    waveImpulse *= (1f - (dt * 6f).coerceIn(0f, 1f))

                    val phaseSpeed = 3.8f + abs(angularVelocity) * 0.035f +
                        if (pour.isPouring) 4.5f * pour.intensity else 0f
                    wavePhase += dt * phaseSpeed

                    // 6. Refill or drain liquid
                    if (isRefilling) {
                        fillLevel = (fillLevel + 0.48f * dt).coerceAtMost(0.90f)
                        waveImpulse = max(waveImpulse, h * 0.010f)
                        if (fillLevel >= 0.90f) {
                            fillLevel = 0.90f
                            isRefilling = false
                        }
                    } else if (pour.isPouring) {
                        fillLevel = (fillLevel - pour.pourRate * dt).coerceAtLeast(0f)
                    }

                    // 7. Ice cream scoop rigid-body + buoyancy + wave-bobbing physics
                    val scoopRadius = SCOOP_RADIUS_WIDTH_FRACTION * aspect
                    val downX = frame.downX
                    val downY = frame.downY
                    val tanX = downY
                    val tanY = -downX
                    val surfaceThresholdNorm = frame.threshold / h
                    val hasLiquid = frame.displayedFill > 0.01f
                    val gravityAccel = 2.65f

                    for (i in scoops.indices) {
                        val scoop = scoops[i]
                        var x = scoop.x
                        var y = scoop.y
                        var vx = scoop.vx
                        var vy = scoop.vy
                        var rot = scoop.rotationDeg
                        var angVel = scoop.angularVelDeg
                        var bubbleLife = (scoop.bubbleLife - dt * 1.4f).coerceAtLeast(0f)
                        var hasSplashed = scoop.hasSplashed
                        val enteredGlass = scoop.enteredGlass || y >= scoopRadius * 0.15f

                        // Gravity along world down
                        vx += downX * gravityAccel * dt
                        vy += downY * gravityAccel * dt

                        if (hasLiquid) {
                            // Local wave offset beneath the scoop along the surface tangent
                            val rxPx = x * h - frame.pivotX
                            val ryPx = y * h - frame.pivotY
                            val localXPx = rxPx * tanX + ryPx * tanY
                            val waveYNorm = LiquidPhysics.waveOffset(
                                localXPx,
                                wavePhase,
                                waveAmplitudePx * (frame.displayedFill / 0.15f).coerceIn(0f, 1f),
                                w
                            ) / h

                            // Signed distance below the instantaneous wavy surface (+ = submerged)
                            val projNorm = x * downX + y * downY
                            val depth = projNorm - (surfaceThresholdNorm + waveYNorm)

                            if (depth > -scoopRadius * 0.92f) {
                                // Scoop sits on/in the liquid
                                val speedDown = vx * downX + vy * downY
                                if (!hasSplashed && speedDown > 0.16f) {
                                    bubbleLife = 1f
                                    hasSplashed = true
                                    waveImpulse = max(
                                        waveImpulse,
                                        (speedDown * 0.014f * h).coerceAtMost(h * 0.024f)
                                    )
                                }

                                // Buoyancy spring pulls center to floatDepth (~62% above surface)
                                val targetFloatDepth = -scoopRadius * 0.28f
                                val depthError = depth - targetFloatDepth
                                val buoyAccel = (depthError * 34f).coerceIn(-6f, 22f)
                                vx -= downX * buoyAccel * dt
                                vy -= downY * buoyAccel * dt

                                // Separate drag along surface normal (damps bobbing) and tangent (gentle slide)
                                val vNorm = vx * downX + vy * downY
                                val vTan = vx * tanX + vy * tanY
                                val dampedNorm = vNorm * (1f - (dt * 6.5f).coerceIn(0f, 1f))
                                val dampedTan = vTan * (1f - (dt * 2.4f).coerceIn(0f, 1f))
                                vx = downX * dampedNorm + tanX * dampedTan
                                vy = downY * dampedNorm + tanY * dampedTan

                                // Soft rotational alignment with tilted surface + slosh wobble
                                val rotTarget = liquidAngle + (vTan * 18f).coerceIn(-20f, 20f)
                                val rotDiff = LiquidPhysics.shortestAngleDelta(rot, rotTarget)
                                angVel += (rotDiff * 14f - angVel * 4.5f) * dt
                                rot += angVel * dt
                            } else {
                                // Falling through air
                                val airDrag = (1f - (dt * 0.4f).coerceIn(0f, 1f))
                                vx *= airDrag
                                vy *= airDrag
                                rot += angVel * dt
                                angVel *= (1f - (dt * 0.8f).coerceIn(0f, 1f))
                            }
                        } else {
                            // Empty glass: settle scoops to the bottom wall and reset splash state
                            hasSplashed = false
                            val airDrag = (1f - (dt * 0.8f).coerceIn(0f, 1f))
                            vx *= airDrag
                            vy *= airDrag
                            rot += angVel * dt
                            angVel *= (1f - (dt * 3f).coerceIn(0f, 1f))
                        }

                        x += vx * dt
                        y += vy * dt

                        // Soft wall containment inside the glass
                        val wallX = scoopRadius * 0.68f
                        val minX = min(wallX, aspect * 0.5f)
                        val maxX = max(aspect - wallX, aspect * 0.5f)
                        if (x < minX) {
                            x = minX
                            if (vx < 0f) vx *= -0.18f
                        } else if (x > maxX) {
                            x = maxX
                            if (vx > 0f) vx *= -0.18f
                        }

                        val maxY = (1f - scoopRadius * 0.56f).coerceAtLeast(0.1f)
                        if (y > maxY) {
                            y = maxY
                            if (vy > 0f) vy *= -0.16f
                            vx *= (1f - (dt * 6f).coerceIn(0f, 1f))
                        }

                        // Keep scoops visible inside the glass after entering (even when pouring upside down)
                        val minY = if (enteredGlass) (scoopRadius * 0.42f).coerceAtMost(0.45f) else -0.35f
                        if (y < minY) {
                            y = minY
                            if (vy < 0f) vy *= -0.16f
                            vx *= (1f - (dt * 4f).coerceIn(0f, 1f))
                        }

                        scoops[i] = scoop.copy(
                            x = x,
                            y = y,
                            vx = vx,
                            vy = vy,
                            rotationDeg = rot,
                            angularVelDeg = angVel,
                            bubbleLife = bubbleLife,
                            hasSplashed = hasSplashed,
                            enteredGlass = enteredGlass
                        )
                    }

                    // Gentle scoop-to-scoop separation so multiple scoops spread nicely
                    if (scoops.size > 1) {
                        val minSep = scoopRadius * 0.72f
                        for (i in 0 until scoops.size) {
                            for (j in i + 1 until scoops.size) {
                                val a = scoops[i]
                                val b = scoops[j]
                                var dx = b.x - a.x
                                var dy = b.y - a.y
                                val dist = hypot(dx, dy)
                                if (dist < minSep) {
                                    if (dist < 1e-4f) {
                                        dx = 1f
                                        dy = 0f
                                    } else {
                                        dx /= dist
                                        dy /= dist
                                    }
                                    val push = (minSep - dist) * 0.35f * (dt * 20f).coerceIn(0f, 1f)
                                    val newAx = (a.x - dx * push).coerceIn(
                                        min(scoopRadius * 0.68f, aspect * 0.5f),
                                        max(aspect - scoopRadius * 0.68f, aspect * 0.5f)
                                    )
                                    val newBx = (b.x + dx * push).coerceIn(
                                        min(scoopRadius * 0.68f, aspect * 0.5f),
                                        max(aspect - scoopRadius * 0.68f, aspect * 0.5f)
                                    )
                                    scoops[i] = a.copy(
                                        x = newAx,
                                        y = (a.y - dy * push).coerceAtMost((1f - scoopRadius * 0.56f).coerceAtLeast(0.1f))
                                    )
                                    scoops[j] = b.copy(
                                        x = newBx,
                                        y = (b.y + dy * push).coerceAtMost((1f - scoopRadius * 0.56f).coerceAtLeast(0.1f))
                                    )
                                }
                            }
                        }
                    }
                }

                // Update rising carbonation bubbles (always rising against gravity)
                for (b in bubbles) {
                    b.yFraction -= b.speed * frameDt
                    if (b.yFraction < 0f) {
                        b.yFraction = 1f
                        b.xFraction = Random.nextFloat()
                    }
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF140D07))
            .onSizeChanged { size ->
                if (size.width > 0 && size.height > 0) {
                    canvasWidthPx = size.width.toFloat()
                    canvasHeightPx = size.height.toFloat()
                }
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { isRefilling = true },
                    onTap = {
                        if (fillLevel <= 0f) {
                            isRefilling = true
                        } else {
                            isRefilling = false
                            val aspect = canvasWidthPx / canvasHeightPx.coerceAtLeast(1f)
                            val spreadAngle = scoops.size * 2.399963f
                            val spawnX = (aspect * 0.5f + cos(spreadAngle) * aspect * 0.14f)
                                .coerceIn(aspect * 0.25f, aspect * 0.75f)
                            if (scoops.size >= MAX_SCOOPS) {
                                scoops.removeAt(0)
                            }
                            scoops += IceCreamScoop(
                                x = spawnX,
                                y = -0.22f,
                                vx = 0f,
                                vy = 0.25f,
                                rotationDeg = (Random.nextFloat() - 0.5f) * 18f,
                                angularVelDeg = (Random.nextFloat() - 0.5f) * 20f,
                                bubbleLife = 0f,
                                hasSplashed = false,
                                enteredGlass = false
                            )
                        }
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val diagonal = hypot(w, h)
            val frame = surfaceFrame

            // 1. Empty glass background
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF1E140B),
                        Color(0xFF2B1C0E),
                        Color(0xFF140C06)
                    )
                )
            )

            // 2. Root beer liquid + CO2 bubbles + creamy foam head in exact surface frame
            if (frame.displayedFill > 0.001f) {
                val visibleWaveAmplitude =
                    waveAmplitudePx * (frame.displayedFill / 0.15f).coerceIn(0f, 1f)
                val pad = 48f
                val left = frame.localMinX - pad
                val right = frame.localMaxX + pad
                val bottom = frame.localMaxY + diagonal * 0.25f

                withTransform({
                    translate(left = frame.pivotX, top = frame.pivotY)
                    rotate(degrees = liquidAngle, pivot = Offset.Zero)
                }) {
                    val liquidPath = buildWavyLiquidPath(
                        left = left,
                        right = right,
                        bottom = bottom,
                        wavePhase = wavePhase,
                        waveAmplitude = visibleWaveAmplitude,
                        widthPx = w
                    )

                    val bodyDepth = max(h * 0.35f, frame.localMaxY)
                    clipPath(liquidPath) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color(0xFF9A4A16),
                                    Color(0xFF6D2D0B),
                                    Color(0xFF421806),
                                    Color(0xFF210B04)
                                ),
                                startY = -visibleWaveAmplitude,
                                endY = bodyDepth
                            ),
                            topLeft = Offset(left, -visibleWaveAmplitude - 60f),
                            size = Size(right - left, bottom + visibleWaveAmplitude + 60f)
                        )

                        // Warm backlit center glow
                        val glowCenterX = (frame.localMinX + frame.localMaxX) * 0.5f
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0x66D88838),
                                    Color(0x22844A22),
                                    Color.Transparent
                                ),
                                center = Offset(glowCenterX, bodyDepth * 0.42f),
                                radius = max(w, bodyDepth) * 0.72f
                            ),
                            topLeft = Offset(left, -visibleWaveAmplitude - 20f),
                            size = Size(right - left, bottom + visibleWaveAmplitude + 20f)
                        )

                        // Rising CO2 carbonation bubbles distributed across the full glass width in surface frame
                        val spanX = (frame.localMaxX - frame.localMinX).coerceAtLeast(1f)
                        val spanY = frame.localMaxY.coerceAtLeast(1f)
                        for (b in bubbles) {
                            val bx = frame.localMinX + b.xFraction * spanX +
                                sin(wavePhase + b.wobblePhase) * 7f
                            val by = b.yFraction * spanY
                            drawCircle(
                                color = Color(0xFFFFF3C4).copy(alpha = b.alpha),
                                radius = b.radius,
                                center = Offset(bx, by)
                            )
                            drawCircle(
                                color = Color.White.copy(alpha = b.alpha * 0.9f),
                                radius = b.radius * 0.35f,
                                center = Offset(bx - b.radius * 0.3f, by - b.radius * 0.3f)
                            )
                        }
                    }

                    // Creamy layered foam head riding the exact liquid wave
                    if (frame.displayedFill > 0.02f) {
                        val foamThickness =
                            (h * 0.088f * (0.35f + 0.65f * frame.displayedFill)).coerceAtLeast(4f)
                        drawFoamHead(
                            left = left,
                            right = right,
                            foamThickness = foamThickness,
                            wavePhase = wavePhase,
                            waveAmplitude = visibleWaveAmplitude,
                            widthPx = w
                        )
                    }
                }
            }

            // 3. Oversized vanilla scoops floating INSIDE the glass
            val scoopRadiusPx = w * SCOOP_RADIUS_WIDTH_FRACTION
            for (scoop in scoops) {
                val center = Offset(scoop.x * h, scoop.y * h)
                drawVanillaScoop(center, scoopRadiusPx, scoop.rotationDeg)
                if (scoop.bubbleLife > 0f) {
                    drawIceCreamBubbles(
                        scoopCenter = center,
                        scoopRadius = scoopRadiusPx,
                        width = w,
                        height = h,
                        downX = frame.downX,
                        downY = frame.downY,
                        life = scoop.bubbleLife
                    )
                }
            }

            // 4. Gravity-aligned pour stream & spillover ribbon at the exact wet rim
            val pour = pourState
            if (pour.isPouring && pour.rimSegment != null) {
                drawPourStream(
                    width = w,
                    height = h,
                    pour = pour,
                    pourPhase = wavePhase
                )
            }

            // 5. Cylindrical glass specular lighting (on glass surface)
            drawGlassLighting(w, h)

            // 6. Cold condensation droplets (on outside of glass)
            drawCondensation(w, h, droplets)
        }

        if (fillLevel <= 0.02f) {
            Text(
                text = "Tap to refill",
                color = Color(0x99FFF3D6),
                fontSize = 18.sp,
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(16.dp)
            )
        }
    }
}

private fun buildWavyLiquidPath(
    left: Float,
    right: Float,
    bottom: Float,
    wavePhase: Float,
    waveAmplitude: Float,
    widthPx: Float
): Path {
    return Path().apply {
        val step = 22f
        moveTo(left, bottom)
        var previousX = left
        var previousY = LiquidPhysics.waveOffset(left, wavePhase, waveAmplitude, widthPx)
        lineTo(previousX, previousY)

        var x = left + step
        while (x < right) {
            val y = LiquidPhysics.waveOffset(x, wavePhase, waveAmplitude, widthPx)
            val midX = (previousX + x) * 0.5f
            val midY = (previousY + y) * 0.5f
            quadraticTo(previousX, previousY, midX, midY)
            previousX = x
            previousY = y
            x += step
        }
        val rightY = LiquidPhysics.waveOffset(right, wavePhase, waveAmplitude, widthPx)
        quadraticTo(previousX, previousY, right, rightY)
        lineTo(right, bottom)
        close()
    }
}

private fun DrawScope.drawFoamHead(
    left: Float,
    right: Float,
    foamThickness: Float,
    wavePhase: Float,
    waveAmplitude: Float,
    widthPx: Float
) {
    val step = 22f
    val xs = ArrayList<Float>(((right - left) / step).toInt() + 2)
    var x = left
    while (x < right) {
        xs.add(x)
        x += step
    }
    xs.add(right)

    val foamPath = Path().apply {
        // Top crest of foam rides the liquid surface wave with a softer secondary ripple
        val firstTopY = -foamThickness +
            LiquidPhysics.waveOffset(xs[0], wavePhase + 0.15f, waveAmplitude * 0.85f, widthPx)
        moveTo(xs[0], firstTopY)
        var prevX = xs[0]
        var prevY = firstTopY
        for (i in 1 until xs.size) {
            val cx = xs[i]
            val cy = -foamThickness +
                LiquidPhysics.waveOffset(cx, wavePhase + 0.15f, waveAmplitude * 0.85f, widthPx)
            quadraticTo(prevX, prevY, (prevX + cx) * 0.5f, (prevY + cy) * 0.5f)
            prevX = cx
            prevY = cy
        }
        lineTo(prevX, prevY)

        // Bottom edge hugs the exact liquid surface with slight overlap to prevent seams
        val lastBotY = LiquidPhysics.waveOffset(xs.last(), wavePhase, waveAmplitude, widthPx) + 12f
        lineTo(xs.last(), lastBotY)
        prevX = xs.last()
        prevY = lastBotY
        for (i in xs.size - 2 downTo 0) {
            val cx = xs[i]
            val cy = LiquidPhysics.waveOffset(cx, wavePhase, waveAmplitude, widthPx) + 12f
            quadraticTo(prevX, prevY, (prevX + cx) * 0.5f, (prevY + cy) * 0.5f)
            prevX = cx
            prevY = cy
        }
        lineTo(prevX, prevY)
        close()
    }

    drawPath(
        path = foamPath,
        brush = Brush.verticalGradient(
            colors = listOf(
                Color(0xFFFFFDF7),
                Color(0xFFF7EBD2),
                Color(0xFFE6C891),
                Color(0x88D99B26)
            ),
            startY = -foamThickness - waveAmplitude,
            endY = 20f + waveAmplitude
        )
    )
}

/**
 * Draws the foaming spillover lip and gravity-directed pouring stream anchored directly
 * to the wet top-rim segment [PourState.rimSegment].
 */
private fun DrawScope.drawPourStream(
    width: Float,
    height: Float,
    pour: PourState,
    pourPhase: Float
) {
    val seg = pour.rimSegment ?: return
    val intensity = pour.intensity
    val downX = pour.downX
    val downY = pour.downY

    // Foamy spillover crest hugging the submerged segment of the top rim (y = 0)
    val rimPulse = sin(pourPhase * 2.1f) * 6f
    val lipHeight = (16f + intensity * 24f + rimPulse).coerceAtLeast(8f)
    val rimBrush = Brush.verticalGradient(
        colors = listOf(
            Color(0xFFFFF8E6).copy(alpha = 0.78f + intensity * 0.2f),
            Color(0xFFE8B468).copy(alpha = 0.55f),
            Color.Transparent
        ),
        startY = 0f,
        endY = lipHeight
    )
    drawRect(
        brush = rimBrush,
        topLeft = Offset(seg.startX, 0f),
        size = Size(seg.width.coerceAtLeast(18f), lipHeight)
    )

    // Anchor stream inside the wet rim segment (biased toward the lowest corner when rolling)
    val strokeWidth = (width * (0.016f + intensity * 0.022f)).coerceIn(8f, 36f)
    val startX = when {
        pour.isPitchPour -> seg.centerX
        downX < 0f -> (seg.startX + strokeWidth * 0.65f).coerceAtMost(width * 0.45f)
        else -> (seg.endX - strokeWidth * 0.65f).coerceAtLeast(width * 0.55f)
    }
    val startY = 2f

    // Stream flows downward along world gravity (clamped downward in screen Y so the arc reads clearly)
    val flowLen = height * (0.14f + intensity * 0.14f)
    val flowDirX = (downX * 0.42f).coerceIn(-0.42f, 0.42f)
    val flowDirY = if (downY > 0.2f) downY.coerceIn(0.45f, 1f) else 0.9f
    val norm = hypot(flowDirX, flowDirY).coerceAtLeast(0.01f)
    val dirX = flowDirX / norm
    val dirY = flowDirY / norm
    val wobble = sin(pourPhase * 1.6f) * (8f + intensity * 10f)

    val endX = startX + dirX * flowLen + wobble
    val endY = startY + dirY * flowLen

    val streamPath = Path().apply {
        moveTo(startX, startY)
        cubicTo(
            startX + dirX * flowLen * 0.3f,
            startY + dirY * flowLen * 0.32f,
            startX + dirX * flowLen * 0.7f + wobble * 0.6f,
            startY + dirY * flowLen * 0.68f,
            endX,
            endY
        )
    }

    // Outer rich root beer stream
    drawPath(
        path = streamPath,
        color = Color(0xFF7D330C).copy(alpha = 0.92f),
        style = Stroke(width = strokeWidth, cap = StrokeCap.Round)
    )
    // Bright amber core
    drawPath(
        path = streamPath,
        color = Color(0xFFD17E34).copy(alpha = 0.9f),
        style = Stroke(width = strokeWidth * 0.48f, cap = StrokeCap.Round)
    )
    // Specular foam highlight
    drawPath(
        path = streamPath,
        color = Color(0xFFFFF3D4).copy(alpha = 0.55f),
        style = Stroke(width = strokeWidth * 0.18f, cap = StrokeCap.Round)
    )

    // Animated falling droplets leaving the stream along the flow vector
    val dropProgress = ((pourPhase * 0.18f) % 1f)
    val dropCount = 2
    for (i in 0 until dropCount) {
        val t = (dropProgress + i * 0.5f) % 1f
        val dripX = endX + dirX * (t * height * 0.08f) + sin(pourPhase * 1.9f + i * 2.1f) * 8f
        val dripY = endY + dirY * (t * height * 0.08f)
        val dripAlpha = (1f - t).coerceIn(0f, 1f) * 0.9f
        val rx = (strokeWidth * 0.28f * (1f - t * 0.3f)).coerceAtLeast(4f)
        val ry = rx * 1.75f
        drawOval(
            color = Color(0xFFC8752F).copy(alpha = dripAlpha),
            topLeft = Offset(dripX - rx, dripY - ry),
            size = Size(rx * 2f, ry * 2f)
        )
    }
}

private fun DrawScope.drawVanillaScoop(
    center: Offset,
    radius: Float,
    rotationDeg: Float
) {
    withTransform({
        rotate(degrees = rotationDeg, pivot = center)
    }) {
        drawOval(
            color = Color(0x660F0804),
            topLeft = Offset(center.x - radius * 0.78f, center.y + radius * 0.48f),
            size = Size(radius * 1.56f, radius * 0.52f)
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(
                    Color(0xFFFFF8E8),
                    Color(0xFFF2E5C8),
                    Color(0xFFD8C39C)
                ),
                center = Offset(center.x - radius * 0.32f, center.y - radius * 0.4f),
                radius = radius * 1.5f
            ),
            radius = radius,
            center = center
        )

        drawCircle(
            color = Color(0xFFFFF8E8),
            radius = radius * 0.38f,
            center = Offset(center.x - radius * 0.5f, center.y - radius * 0.28f)
        )
        drawCircle(
            color = Color(0xFFF8EED9),
            radius = radius * 0.34f,
            center = Offset(center.x + radius * 0.45f, center.y - radius * 0.3f)
        )
        drawOval(
            color = Color(0xAAFFFFFF),
            topLeft = Offset(center.x - radius * 0.56f, center.y - radius * 0.58f),
            size = Size(radius * 0.56f, radius * 0.22f)
        )

        val swirl = Path().apply {
            moveTo(center.x - radius * 0.38f, center.y + radius * 0.2f)
            cubicTo(
                center.x - radius * 0.12f,
                center.y - radius * 0.28f,
                center.x + radius * 0.18f,
                center.y - radius * 0.25f,
                center.x + radius * 0.36f,
                center.y + radius * 0.08f
            )
        }
        drawPath(
            path = swirl,
            color = Color(0x66C7AD7E),
            style = Stroke(width = radius * 0.055f, cap = StrokeCap.Round)
        )
    }
}

private fun DrawScope.drawIceCreamBubbles(
    scoopCenter: Offset,
    scoopRadius: Float,
    width: Float,
    height: Float,
    downX: Float,
    downY: Float,
    life: Float
) {
    val elapsed = 1f - life
    val tanX = downY
    val tanY = -downX
    // Origin sits at the scoop's submerged contact point along the gravity axis
    val origin = Offset(
        scoopCenter.x + downX * scoopRadius * 0.55f,
        scoopCenter.y + downY * scoopRadius * 0.55f
    )
    repeat(18) { index ->
        val angle = (index / 18f) * (2f * PI.toFloat())
        val spread = elapsed * width * (0.04f + (index % 4) * 0.014f)
        val u = cos(angle) * spread
        val v = sin(angle) * spread * 0.38f - height * elapsed * 0.06f
        val center = Offset(
            origin.x + tanX * u + downX * v,
            origin.y + tanY * u + downY * v
        )
        val radius = (4f + (index % 3) * 2f + elapsed * 5f) * life
        drawCircle(
            color = Color(0x55FFF2D4).copy(alpha = life),
            radius = radius,
            center = center
        )
        drawCircle(
            color = Color(0xDDFFF0C8).copy(alpha = life),
            radius = radius,
            center = center,
            style = Stroke(width = 1.5f)
        )
        drawCircle(
            color = Color.White.copy(alpha = life * 0.8f),
            radius = radius * 0.22f,
            center = Offset(center.x - radius * 0.26f, center.y - radius * 0.28f)
        )
    }
}

private fun DrawScope.drawGlassLighting(w: Float, h: Float) {
    drawRect(
        brush = Brush.horizontalGradient(
            0.00f to Color(0x66000000),
            0.12f to Color(0x18000000),
            0.22f to Color(0x28FFFFFF),
            0.28f to Color.Transparent,
            0.84f to Color.Transparent,
            0.90f to Color(0x20FFFFFF),
            1.00f to Color(0x66000000)
        ),
        size = Size(w, h)
    )
}

private fun DrawScope.drawCondensation(
    w: Float,
    h: Float,
    droplets: List<CondensationDrop>
) {
    for (drop in droplets) {
        val cx = drop.xFraction * w
        val cy = drop.yFraction * h
        drawOval(
            color = Color(0x22000000),
            topLeft = Offset(cx - drop.radius, cy - drop.radius * drop.stretchY + 2f),
            size = Size(drop.radius * 2f, drop.radius * 2f * drop.stretchY)
        )
        drawOval(
            color = Color(0x26FFFFFF),
            topLeft = Offset(cx - drop.radius, cy - drop.radius * drop.stretchY),
            size = Size(drop.radius * 2f, drop.radius * 2f * drop.stretchY)
        )
        drawCircle(
            color = Color(0x66FFFFFF),
            radius = drop.radius * 0.35f,
            center = Offset(cx - drop.radius * 0.28f, cy - drop.radius * 0.35f)
        )
    }
}
