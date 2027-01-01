package com.example.virtualbeer

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

internal data class Point2(val x: Float, val y: Float)

internal data class SurfaceFrame(
    val downX: Float,
    val downY: Float,
    val threshold: Float,
    val pivotX: Float,
    val pivotY: Float,
    val displayedFill: Float,
    val maxHoldableFill: Float,
    val localMinX: Float,
    val localMaxX: Float,
    val localMaxY: Float
)

internal data class WetRimSegment(
    val startX: Float,
    val endX: Float
) {
    val width: Float get() = endX - startX
    val centerX: Float get() = (startX + endX) * 0.5f
}

internal data class PourState(
    val isPouring: Boolean,
    val intensity: Float,
    val pourRate: Float,
    val rimSegment: WetRimSegment?,
    val downX: Float,
    val downY: Float,
    val isPitchPour: Boolean
)

/**
 * Pure hydrostatic and slosh-physics helpers for a 2D rectangular glass
 * (width x height, screen coordinates: +X right, +Y down, open rim at y = 0).
 */
internal object LiquidPhysics {

    /** Approximate front-to-back glass depth relative to glass height. */
    const val GLASS_DEPTH_ASPECT = 0.38f

    /** Shortest signed angular delta in degrees within [-180, 180]. */
    fun shortestAngleDelta(current: Float, target: Float): Float {
        var diff = (target - current) % 360f
        if (diff > 180f) diff -= 360f
        if (diff < -180f) diff += 360f
        return diff
    }

    /**
     * Converts Android sensor gravity (points straight UP in device frame: +X right, +Y up, +Z out)
     * into the in-plane liquid tilt angle in degrees for Compose rotate().
     *
     * Tilting the phone LEFT (left edge down) yields +gx, producing a positive clockwise angle
     * so the liquid surface stays horizontal and climbs the left wall.
     */
    fun targetAngleDegrees(gravityX: Float, gravityY: Float): Float =
        Math.toDegrees(atan2(gravityX.toDouble(), gravityY.toDouble())).toFloat()

    /**
     * Unit downward vector in screen coordinates (+X right, +Y down) corresponding to [angleDegrees].
     * Matches Compose rotate(degrees = angleDegrees) applied to local vector (0, 1).
     */
    fun downVector(angleDegrees: Float): Pair<Float, Float> {
        val rad = Math.toRadians(angleDegrees.toDouble())
        return (-sin(rad)).toFloat() to cos(rad).toFloat()
    }

    /**
     * Exact area of the rectangle [0, width] x [0, height] lying on the submerged side
     * of the half-plane: x * downX + y * downY >= threshold.
     *
     * Uses Sutherland-Hodgman polygon clipping followed by the shoelace formula,
     * which handles all angles and edge cases (triangles, quads, pentagons) with no singularities.
     */
    fun submergedArea(
        width: Float,
        height: Float,
        downX: Float,
        downY: Float,
        threshold: Float
    ): Float {
        if (width <= 0f || height <= 0f) return 0f

        var poly = arrayOf(
            Point2(0f, 0f),
            Point2(width, 0f),
            Point2(width, height),
            Point2(0f, height)
        )

        val clipped = ArrayList<Point2>(5)
        for (i in poly.indices) {
            val a = poly[i]
            val b = poly[(i + 1) % poly.size]
            val da = a.x * downX + a.y * downY - threshold
            val db = b.x * downX + b.y * downY - threshold
            val aInside = da >= 0f
            val bInside = db >= 0f

            if (aInside) {
                clipped.add(a)
                if (!bInside) {
                    val t = da / (da - db)
                    clipped.add(Point2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
                }
            } else if (bInside) {
                val t = da / (da - db)
                clipped.add(Point2(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t))
            }
        }

        if (clipped.size < 3) return 0f

        var twiceArea = 0f
        for (i in clipped.indices) {
            val p1 = clipped[i]
            val p2 = clipped[(i + 1) % clipped.size]
            twiceArea += p1.x * p2.y - p2.x * p1.y
        }
        return abs(twiceArea) * 0.5f
    }

    /**
     * Finds the exact surface threshold T such that the submerged area fraction of
     * [0, width] x [0, height] for half-plane x*downX + y*downY >= T equals [fillFraction].
     */
    fun thresholdForFillFraction(
        width: Float,
        height: Float,
        downX: Float,
        downY: Float,
        fillFraction: Float
    ): Float {
        val c0 = 0f
        val c1 = width * downX
        val c2 = height * downY
        val c3 = c1 + c2
        val minP = min(min(c0, c1), min(c2, c3))
        val maxP = max(max(c0, c1), max(c2, c3))

        val clampedFill = fillFraction.coerceIn(0f, 1f)
        if (clampedFill <= 0f) return maxP
        if (clampedFill >= 1f) return minP

        val targetArea = clampedFill * width * height
        var lo = minP
        var hi = maxP
        repeat(24) {
            val mid = (lo + hi) * 0.5f
            if (submergedArea(width, height, downX, downY, mid) > targetArea) {
                lo = mid
            } else {
                hi = mid
            }
        }
        return (lo + hi) * 0.5f
    }

    /**
     * Maximum fill fraction [0, 1] the glass can hold without spilling over the open top rim (y = 0)
     * under gravity direction (downX, downY).
     */
    fun maxHoldableFillRoll(
        width: Float,
        height: Float,
        downX: Float,
        downY: Float
    ): Float {
        if (width <= 0f || height <= 0f) return 0f
        val totalArea = width * height
        val rimThreshold = max(0f, width * downX)
        return (submergedArea(width, height, downX, downY, rimThreshold) / totalArea).coerceIn(0f, 1f)
    }

    /**
     * Forward-pitch angle in radians in [0, PI/2] where 0 is upright and PI/2 is flat face-down.
     * Only tilts toward the user's mouth (gravityZ < 0) produce pitch > 0; resting face-up tilts
     * (gravityZ >= 0) return 0 so holding the phone normally never spills.
     * Uses hypot(gravityX, gravityY) so the function is continuous across the entire sphere
     * with no sudden snap when crossing gz = 0 while upside down.
     */
    fun forwardPitchRadians(gravityX: Float, gravityY: Float, gravityZ: Float): Float {
        if (gravityZ >= 0f) return 0f
        val inPlaneG = hypot(gravityX, gravityY)
        return atan2((-gravityZ).toDouble(), inPlaneG.toDouble()).toFloat()
            .coerceIn(0f, (PI * 0.5).toFloat())
    }

    /**
     * Fraction of the front glass wall (the screen, z = D) that is wet when pitching forward
     * by [pitchRadians] (0 = upright, PI/2 = face-down) using exact 2D area conservation
     * on the (z, y) side-view cross-section.
     */
    fun frontWallWetFraction(
        depthAspect: Float,
        pitchRadians: Float,
        fillFraction: Float
    ): Float {
        val fill = fillFraction.coerceIn(0f, 1f)
        if (fill <= 0f) return 0f
        if (pitchRadians <= 0.001f) return fill

        val downZ = sin(pitchRadians)
        val downY = cos(pitchRadians)
        if (downY <= 1e-4f) return 1f

        val threshold = thresholdForFillFraction(depthAspect, 1f, downZ, downY, fill)
        val yAtFront = ((threshold - depthAspect * downZ) / downY).coerceIn(0f, 1f)
        return (1f - yAtFront).coerceIn(0f, 1f)
    }

    /**
     * Maximum fill fraction the glass can hold when tilted forward by [pitchRadians]
     * toward the user's mouth without spilling over the top-front rim.
     */
    fun maxHoldableFillPitch(
        depthAspect: Float,
        pitchRadians: Float
    ): Float {
        if (pitchRadians <= 0.001f) return 1f
        val downZ = sin(pitchRadians)
        val downY = cos(pitchRadians)
        return maxHoldableFillRoll(depthAspect, 1f, downZ, downY)
    }

    /**
     * Returns the submerged portion [startX, endX] along the open top rim y = 0
     * for surface threshold [threshold] and down vector x-component [downX], or null if dry.
     */
    fun topRimWetSegment(
        width: Float,
        downX: Float,
        threshold: Float
    ): WetRimSegment? {
        if (abs(downX) < 1e-5f) {
            return if (0f >= threshold) WetRimSegment(0f, width) else null
        }
        return if (downX > 0f) {
            val start = (threshold / downX).coerceAtLeast(0f)
            if (start <= width) WetRimSegment(start, width) else null
        } else {
            val end = (threshold / downX).coerceAtMost(width)
            if (end >= 0f) WetRimSegment(0f, end) else null
        }
    }

    /**
     * Computes the exact volume-conserving surface coordinate frame for rendering
     * inside a glass rectangle of size [width] x [height].
     */
    fun computeSurfaceFrame(
        width: Float,
        height: Float,
        liquidAngleDegrees: Float,
        liquidPitchDegrees: Float,
        fillLevel: Float
    ): SurfaceFrame {
        val (downX, downY) = downVector(liquidAngleDegrees)
        val pitchRad = Math.toRadians(liquidPitchDegrees.toDouble()).toFloat().coerceIn(0f, PI.toFloat())

        val holdRoll = maxHoldableFillRoll(width, height, downX, downY)
        val holdPitch = maxHoldableFillPitch(GLASS_DEPTH_ASPECT, pitchRad)
        val maxHoldable = min(holdRoll, holdPitch)

        val frontWet = frontWallWetFraction(GLASS_DEPTH_ASPECT, pitchRad, fillLevel)
        val displayedFill = max(fillLevel, frontWet).coerceIn(0f, 1f)

        val threshold = thresholdForFillFraction(width, height, downX, downY, displayedFill)

        // Point on the line x*downX + y*downY = threshold closest to glass center
        val cx = width * 0.5f
        val cy = height * 0.5f
        val centerProj = cx * downX + cy * downY
        val shift = threshold - centerProj
        val pivotX = cx + downX * shift
        val pivotY = cy + downY * shift

        // Project all 4 glass corners into the local rotated surface frame:
        // localX runs along (cos a, sin a) = (downY, -downX)
        // localY runs along (downX, downY)
        val tanX = downY
        val tanY = -downX
        var localMinX = Float.POSITIVE_INFINITY
        var localMaxX = Float.NEGATIVE_INFINITY
        var localMaxY = Float.NEGATIVE_INFINITY

        val corners = arrayOf(
            0f to 0f,
            width to 0f,
            width to height,
            0f to height
        )
        for ((x, y) in corners) {
            val rx = x - pivotX
            val ry = y - pivotY
            val lx = rx * tanX + ry * tanY
            val ly = rx * downX + ry * downY
            if (lx < localMinX) localMinX = lx
            if (lx > localMaxX) localMaxX = lx
            if (ly > localMaxY) localMaxY = ly
        }

        return SurfaceFrame(
            downX = downX,
            downY = downY,
            threshold = threshold,
            pivotX = pivotX,
            pivotY = pivotY,
            displayedFill = displayedFill,
            maxHoldableFill = maxHoldable,
            localMinX = localMinX,
            localMaxX = localMaxX,
            localMaxY = localMaxY
        )
    }

    /**
     * Computes whether liquid is actively spilling over the top rim and at what rate.
     */
    fun computePourState(
        width: Float,
        height: Float,
        surfaceFrame: SurfaceFrame,
        fillLevel: Float,
        liquidPitchDegrees: Float,
        waveAmplitudePx: Float,
        isLyingFlatFaceUp: Boolean
    ): PourState {
        if (isLyingFlatFaceUp || fillLevel <= 0f) {
            return PourState(
                isPouring = false,
                intensity = 0f,
                pourRate = 0f,
                rimSegment = null,
                downX = surfaceFrame.downX,
                downY = surfaceFrame.downY,
                isPitchPour = false
            )
        }

        val visibleWaveNorm = (waveAmplitudePx / max(1f, height) * 0.35f).coerceIn(0f, 0.035f)
        val excess = (fillLevel + visibleWaveNorm) - surfaceFrame.maxHoldableFill
        if (excess <= 0.001f) {
            return PourState(
                isPouring = false,
                intensity = 0f,
                pourRate = 0f,
                rimSegment = null,
                downX = surfaceFrame.downX,
                downY = surfaceFrame.downY,
                isPitchPour = false
            )
        }

        val intensity = (excess / 0.25f).coerceIn(0.05f, 1f)
        // Gravity drive boosts draining as glass tips closer to upside-down or face-down.
        val pitchRad = Math.toRadians(liquidPitchDegrees.toDouble()).toFloat()
        val rollTiltSin = max(abs(surfaceFrame.downX), if (surfaceFrame.downY < 0f) 1f else 0f)
        val pitchTiltSin = if (pitchRad > PI.toFloat() * 0.5f) 1f else sin(pitchRad)
        val tiltDrive = (0.35f + max(rollTiltSin, pitchTiltSin) * 0.65f).coerceIn(0.35f, 1f)

        // Slow dribble just past the rim (~0.04/s), brisk chug when tipped far (~0.42/s)
        val pourRate = (0.035f + excess * 0.85f).coerceAtMost(0.42f) * tiltDrive

        val rollExcess = (fillLevel + visibleWaveNorm) -
            maxHoldableFillRoll(width, height, surfaceFrame.downX, surfaceFrame.downY)
        val pitchExcess = (fillLevel + visibleWaveNorm) -
            maxHoldableFillPitch(GLASS_DEPTH_ASPECT, pitchRad)
        val isPitchPour = pitchExcess > rollExcess && pitchRad > 0.05f

        val rimSeg = if (isPitchPour) {
            // Pour across the wet top lip centered slightly toward the lower X side
            val spread = (width * (0.14f + intensity * 0.26f)).coerceAtMost(width * 0.45f)
            val bias = (-surfaceFrame.downX * width * 0.28f).coerceIn(-width * 0.26f, width * 0.26f)
            val center = (width * 0.5f + bias).coerceIn(spread, width - spread)
            WetRimSegment(center - spread, center + spread)
        } else {
            topRimWetSegment(width, surfaceFrame.downX, surfaceFrame.threshold)
                ?: if (surfaceFrame.downX < 0f) {
                    WetRimSegment(0f, width * 0.14f)
                } else {
                    WetRimSegment(width * 0.86f, width)
                }
        }

        return PourState(
            isPouring = true,
            intensity = intensity,
            pourRate = pourRate,
            rimSegment = rimSeg,
            downX = surfaceFrame.downX,
            downY = surfaceFrame.downY,
            isPitchPour = isPitchPour
        )
    }

    /** True when the phone is resting nearly flat face-up (screen facing ceiling). */
    fun isLyingFlatFaceUp(gravityX: Float, gravityY: Float, gravityZ: Float): Boolean {
        val inPlaneG = hypot(gravityX, gravityY)
        return gravityZ > 8.7f && inPlaneG < 3.6f
    }

    /** Multi-harmonic surface wave offset in pixels along the local liquid surface axis. */
    fun waveOffset(x: Float, phase: Float, amplitude: Float, widthPx: Float): Float {
        val scale = (1080f / max(1f, widthPx)).coerceIn(0.6f, 1.8f)
        val sx = x * scale
        return sin(sx * 0.0052f + phase) * amplitude * 0.58f +
            sin(sx * 0.0135f - phase * 1.25f) * amplitude * 0.30f +
            cos(sx * 0.026f + phase * 0.72f) * amplitude * 0.12f
    }
}
