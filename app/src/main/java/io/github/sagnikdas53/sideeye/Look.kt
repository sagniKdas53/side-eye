package io.github.sagnikdas53.sideeye

import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import io.github.sagnikdas53.sideeye.pano.Vec3
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Where someone is looking inside a panorama. Close up it is like a normal camera. Zooming out bends the view
 * more and more until the whole sphere shows as a little planet.
 */
data class Look(
    val yaw: Double,
    val pitch: Double,
    /** The angle from the middle of the view to the nearer edges of the screen. */
    val reach: Double,
    private val limits: Limits,
) {
    /** How far the middle of the view may move. A [round] panorama goes all the way around. */
    data class Limits(val yaw: ClosedFloatingPointRange<Double>, val pitch: ClosedFloatingPointRange<Double>, val round: Boolean)

    /** 0 is the view of a normal camera, and 1 is a map that keeps shapes but stretches sizes. */
    val roundness: Double
        get() {
            val part = ((reach - STRAIGHT) / (ROUND - STRAIGHT)).coerceIn(0.0, 1.0)
            return part * part * (3 - 2 * part)
        }

    /** The distance from the middle to the nearer edges on the flat view, where 1 is a radian in the middle. */
    val edge: Double get() = (1 + roundness) * sin(reach) / (roundness + cos(reach))

    val forward: Vec3 get() = Vec3.of(yaw, pitch)
    val right: Vec3 get() = Vec3(cos(yaw), -sin(yaw), 0.0)
    val up: Vec3 get() = right cross forward

    /** Moves the picture along with a finger. The distances are parts of half the shorter side of the screen. */
    fun dragged(x: Double, y: Double): Look {
        // Near the top and bottom of the sphere, the same turn moves the picture less.
        val turn = x * edge / max(0.25, cos(pitch))
        return moved(yaw - turn, pitch + y * edge)
    }

    fun zoomed(factor: Double) = copy(reach = (reach / factor).coerceIn(CLOSEST, WIDEST))

    private fun moved(newYaw: Double, newPitch: Double) = copy(
        yaw = if (limits.round) Math.IEEEremainder(newYaw, 2 * PI) else newYaw.coerceIn(limits.yaw),
        pitch = newPitch.coerceIn(limits.pitch),
    )

    companion object {
        private const val STRAIGHT = 0.8
        private const val ROUND = 1.9
        private const val CLOSEST = 0.12
        private const val WIDEST = 2.6
        private const val START = 0.62

        fun into(placement: PhotoSphere.Placement): Look {
            val area = placement.area
            val step = 2 * PI / area.fullWidth
            val first = area.left * step - PI
            val last = first + area.width * step
            val top = PI / 2 - area.top * step
            val bottom = top - area.height * step
            // A vertical panorama lies on its side: its left to right is the way up.
            val limits = when {
                placement.vertical -> Limits(-top..-bottom, max(first, -PI / 2)..min(last, PI / 2), round = false)
                else -> Limits(first..last, max(bottom, -PI / 2)..min(top, PI / 2), round = area.width >= area.fullWidth - 1)
            }
            val yaw = if (limits.round) 0.0 else (limits.yaw.start + limits.yaw.endInclusive) / 2
            return Look(yaw, 0.0.coerceIn(limits.pitch), START, limits)
        }
    }
}
