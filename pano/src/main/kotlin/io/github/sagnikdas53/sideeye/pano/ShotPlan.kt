package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos

/** A direction to point the phone in. */
data class Target(val yaw: Double, val pitch: Double)

object ShotPlan {
    /**
     * Directions that cover the whole sphere, in level rings from the horizon up and down.
     * [overlap] is the share of each picture that its neighbour repeats, which alignment needs.
     */
    fun sphere(fieldOfViewX: Double, fieldOfViewY: Double, overlap: Double = 0.3): List<Target> {
        require(overlap in 0.05..0.8) { "Overlap must be between 0.05 and 0.8" }
        val tall = fieldOfViewY * (1 - overlap)
        val wide = fieldOfViewX * (1 - overlap)
        val rings = mutableListOf(0.0)
        // Add rings above and below the horizon until the top one reaches past the pole.
        while (rings.last() + fieldOfViewY / 2 < PI / 2 + POLE_MARGIN) rings += minOf(rings.last() + tall, PI / 2)
        return rings.flatMap { pitch -> if (pitch == 0.0) listOf(0.0) else listOf(pitch, -pitch) }.flatMap { pitch ->
            // Rings shrink towards the poles, and the edge of a ring nearest the horizon is the longest.
            val nearest = (abs(pitch) - tall / 2).coerceAtLeast(0.0)
            val count = if (abs(pitch) == PI / 2) 1 else ceil(2 * PI * cos(nearest) / wide).toInt()
            (0 until count).map { Target(it * 2 * PI / count, pitch) }
        }
    }

    private val POLE_MARGIN = radians(5.0)
}
