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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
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

@Composable
fun BeerGlassScreen() {
    val context = LocalContext.current

    // Raw sensor gravity vector
    var gravityX by remember { mutableFloatStateOf(0f) }
    var gravityY by remember { mutableFloatStateOf(9.81f) }
    var gravityZ by remember { mutableFloatStateOf(0f) }

    // Liquid physics state
    var fillLevel by remember { mutableFloatStateOf(0.88f) }
    var isRefilling by remember { mutableStateOf(false) }
    var liquidAngle by remember { mutableFloatStateOf(0f) }
    var angularVelocity by remember { mutableFloatStateOf(0f) }
    var wavePhase by remember { mutableFloatStateOf(0f) }
    var waveAmplitude by remember { mutableFloatStateOf(6f) }
    var isPouring by remember { mutableStateOf(false) }
    var pourDirection by remember { mutableFloatStateOf(1f) }

    // Rising carbonation bubbles
    val bubbles = remember {
        List(75) {
            Bubble(
                xFraction = Random.nextFloat(),
                yFraction = Random.nextFloat(),
                radius = Random.nextFloat() * 6f + 2f,
                speed = Random.nextFloat() * 0.22f + 0.08f,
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
    DisposableEffect(context) {
        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val alpha = 0.18f
                gravityX += alpha * (event.values[0] - gravityX)
                gravityY += alpha * (event.values[1] - gravityY)
                gravityZ += alpha * (event.values[2] - gravityZ)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

        sensor?.let {
            sensorManager.registerListener(listener, it, SensorManager.SENSOR_DELAY_GAME)
        }

        onDispose {
            sensorManager.unregisterListener(listener)
        }
    }

    // Frame-synced physics loop
    LaunchedEffect(Unit) {
        var lastTimeNanos = 0L
        while (true) {
            withFrameNanos { frameTimeNanos ->
                if (lastTimeNanos == 0L) {
                    lastTimeNanos = frameTimeNanos
                    return@withFrameNanos
                }
                val dt = ((frameTimeNanos - lastTimeNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
                lastTimeNanos = frameTimeNanos

                val isLyingFlat = abs(gravityZ) > 8.6f
                val targetAngle = if (isLyingFlat) {
                    0f
                } else {
                    Math.toDegrees(atan2(gravityX.toDouble(), gravityY.toDouble())).toFloat()
                }

                // Damped spring physics for realistic sloshing
                val angleDiff = shortestAngleDelta(liquidAngle, targetAngle)
                val stiffness = 28f
                val damping = 4.2f
                val accel = angleDiff * stiffness - angularVelocity * damping
                angularVelocity += accel * dt
                liquidAngle += angularVelocity * dt

                // Ripple wave reacts to slosh speed
                wavePhase += dt * (4.5f + abs(angularVelocity) * 0.05f)
                val targetWaveAmp = (12f + abs(angularVelocity) * 0.48f).coerceAtMost(58f)
                waveAmplitude += (targetWaveAmp - waveAmplitude) * (dt * 6f)

                // Drinking logic: drain when tilted past 42 degrees (and not lying flat)
                val totalTilt = abs(Math.toDegrees(
                    atan2(hypot(gravityX, gravityZ).toDouble(), gravityY.toDouble())
                ).toFloat())
                val tiltMagnitude = if (isLyingFlat) 0f else totalTilt
                isPouring = !isLyingFlat && tiltMagnitude > 42f && fillLevel > 0f
                if (isPouring) {
                    pourDirection = when {
                        abs(gravityX) > abs(gravityZ) -> if (gravityX >= 0f) 1f else -1f
                        else -> if (gravityZ >= 0f) 1f else -1f
                    }
                }
                wavePhase += dt * if (isPouring) 7f else 0f
                if (isRefilling) {
                    fillLevel = (fillLevel + 0.45f * dt).coerceAtMost(0.90f)
                    waveAmplitude = 22f
                    if (fillLevel >= 0.90f) isRefilling = false
                } else if (!isLyingFlat && tiltMagnitude > 42f && fillLevel > 0f) {
                    val drinkIntensity = ((tiltMagnitude - 42f) / 75f).coerceIn(0.15f, 1.2f)
                    fillLevel = (fillLevel - 0.24f * drinkIntensity * dt).coerceAtLeast(0f)
                }

                // Update rising carbonation bubbles
                for (b in bubbles) {
                    b.yFraction -= b.speed * dt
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
            .pointerInput(Unit) {
                detectTapGestures(
                    onDoubleTap = { isRefilling = true },
                    onTap = {
                        if (fillLevel <= 0.05f) isRefilling = true
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val diagonal = hypot(w, h)

            // Empty glass background
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(
                        Color(0xFF1E140B),
                        Color(0xFF2B1C0E),
                        Color(0xFF140C06)
                    )
                )
            )

            if (fillLevel > 0f) {
                val surfaceY = h * (1f - fillLevel)
                val visibleWaveAmplitude =
                    waveAmplitude * (fillLevel / 0.15f).coerceIn(0f, 1f)
                val pivot = Offset(w / 2f, surfaceY)

                withTransform({
                    rotate(degrees = liquidAngle, pivot = pivot)
                }) {
                    val left = -diagonal
                    val right = w + diagonal
                    val bottom = h + diagonal
                    val liquidPath = buildWavyLiquidPath(
                        left = left,
                        right = right,
                        surfaceY = surfaceY,
                        bottom = bottom,
                        wavePhase = wavePhase,
                        waveAmplitude = visibleWaveAmplitude
                    )

                    // 1. Backlit golden lager body
                    clipPath(liquidPath) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color(0xFF9A4A16),
                                    Color(0xFF6D2D0B),
                                    Color(0xFF421806),
                                    Color(0xFF210B04)
                                ),
                                startY = surfaceY,
                                endY = surfaceY + h
                            ),
                            topLeft = Offset(left, surfaceY - 50f),
                            size = Size(right - left, bottom - surfaceY + 50f)
                        )

                        // Warm backlit center glow
                        drawRect(
                            brush = Brush.radialGradient(
                                colors = listOf(
                                    Color(0x66D88838),
                                    Color(0x22844A22),
                                    Color.Transparent
                                ),
                                center = Offset(w * 0.5f, surfaceY + h * 0.4f),
                                radius = w * 0.85f
                            ),
                            topLeft = Offset(left, surfaceY),
                            size = Size(right - left, bottom - surfaceY)
                        )

                        // 2. Rising CO2 carbonation bubbles
                        for (b in bubbles) {
                            val bx = (b.xFraction * w) + sin(wavePhase + b.wobblePhase) * 8f
                            val by = surfaceY + b.yFraction * h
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

                    // 3. Creamy layered foam head
                    if (fillLevel > 0.025f) {
                        val foamThickness = (h * 0.09f * fillLevel).coerceAtLeast(4f)
                        drawFoamHead(
                            left = left,
                            right = right,
                            surfaceY = surfaceY,
                            foamThickness = foamThickness,
                            wavePhase = wavePhase,
                            waveAmplitude = visibleWaveAmplitude
                        )
                    }
                }
            }

            if (isPouring) {
                drawPourStream(
                    width = w,
                    height = h,
                    surfaceY = h * (1f - fillLevel),
                    direction = pourDirection,
                    pourPhase = wavePhase
                )
            }

            // 4. Cylindrical glass specular lighting
            drawGlassLighting(w, h)

            // 5. Cold condensation droplets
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
    surfaceY: Float,
    bottom: Float,
    wavePhase: Float,
    waveAmplitude: Float
): Path {
    return Path().apply {
        val step = 24f
        moveTo(left, bottom)
        lineTo(left, liquidSurfaceY(left, surfaceY, wavePhase, waveAmplitude))
        var previousX = left
        var previousY = liquidSurfaceY(left, surfaceY, wavePhase, waveAmplitude)
        var x = left + step
        while (x < right) {
            val y = liquidSurfaceY(x, surfaceY, wavePhase, waveAmplitude)
            val midX = (previousX + x) / 2f
            val midY = (previousY + y) / 2f
            quadraticTo(previousX, previousY, midX, midY)
            previousX = x
            previousY = y
            x += step
        }
        val rightY = liquidSurfaceY(right, surfaceY, wavePhase, waveAmplitude)
        quadraticTo(previousX, previousY, (previousX + right) / 2f, (previousY + rightY) / 2f)
        lineTo(right, rightY)
        lineTo(right, bottom)
        close()
    }
}

private fun liquidSurfaceY(x: Float, surfaceY: Float, phase: Float, amplitude: Float): Float =
    surfaceY +
        sin(x * 0.0045f + phase) * amplitude * 0.58f +
        sin(x * 0.013f - phase * 1.25f) * amplitude * 0.30f +
        cos(x * 0.027f + phase * 0.7f) * amplitude * 0.12f

private fun DrawScope.drawFoamHead(
    left: Float,
    right: Float,
    surfaceY: Float,
    foamThickness: Float,
    wavePhase: Float,
    waveAmplitude: Float
) {
    val foamPath = Path().apply {
        val step = 24f
        moveTo(left, surfaceY - foamThickness)
        var x = left
        while (x <= right) {
            val topWave = surfaceY - foamThickness +
                sin(x * 0.010f + wavePhase * 0.8f) * (waveAmplitude * 0.55f)
            lineTo(x, topWave)
            x += step
        }
        while (x >= left) {
            val bottomWave = liquidSurfaceY(x, surfaceY, wavePhase, waveAmplitude)
            lineTo(x, bottomWave + 14f)
            x -= step
        }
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
            startY = surfaceY - foamThickness,
            endY = surfaceY + 20f
        )
    )
}

private fun DrawScope.drawPourStream(
    width: Float,
    height: Float,
    surfaceY: Float,
    direction: Float,
    pourPhase: Float
) {
    val startX = if (direction > 0f) width * 0.82f else width * 0.18f
    val endX = startX + direction * width * 0.24f
    val startY = surfaceY + sin(pourPhase * 1.2f) * 10f
    val streamPath = Path().apply {
        moveTo(startX, startY)
        cubicTo(
            startX + direction * width * 0.08f,
            startY + height * 0.05f,
            startX + direction * width * 0.13f + sin(pourPhase) * 10f,
            startY + height * 0.12f,
            endX,
            startY + height * 0.16f
        )
    }
    drawPath(
        path = streamPath,
        color = Color(0xFF8A3D12),
        style = androidx.compose.ui.graphics.drawscope.Stroke(
            width = (width * 0.018f).coerceIn(9f, 22f),
            cap = androidx.compose.ui.graphics.StrokeCap.Round
        )
    )
    drawPath(
        path = streamPath,
        color = Color(0xFFCE7A32),
        style = androidx.compose.ui.graphics.drawscope.Stroke(
            width = (width * 0.007f).coerceIn(3f, 8f),
            cap = androidx.compose.ui.graphics.StrokeCap.Round
        )
    )

    val dripX = endX + sin(pourPhase * 1.8f) * 14f
    val dripY = startY + height * (0.18f + ((pourPhase * 0.14f) % 0.06f))
    drawOval(
        color = Color(0xFFC8752F),
        topLeft = Offset(dripX - 7f, dripY - 13f),
        size = Size(14f, 26f)
    )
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

private fun shortestAngleDelta(current: Float, target: Float): Float {
    var diff = (target - current) % 360f
    if (diff > 180f) diff -= 360f
    if (diff < -180f) diff += 360f
    return diff
}
