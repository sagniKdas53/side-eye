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

    /** Directions all the way around at eye level. */
    fun horizontal(fieldOfViewX: Double, overlap: Double = ROW_OVERLAP): List<Target> {
        val count = ceil(2 * PI / (fieldOfViewX * (1 - overlap))).toInt()
        return (0 until count).map { Target(it * 2 * PI / count, 0.0) }
    }

    /**
     * Where to look again in a busy place, after all of [first]: level with the people, halfway between the first
     * shots. By then someone who stood still may have left, and everything there is seen at least twice.
     */
    fun secondLook(first: List<Target>): List<Target> {
        val row = first.filter { it.pitch == 0.0 }
        if (row.size > 1) return row.map { Target(it.yaw + PI / row.size, 0.0) }
        return first.sortedBy { it.pitch }.zipWithNext { a, b -> Target(a.yaw, (a.pitch + b.pitch) / 2) }
            .filter { abs(it.pitch) < PEOPLE_HEIGHT }
    }

    /** Directions from the ground in front of you to straight up. */
    fun vertical(fieldOfViewY: Double, overlap: Double = ROW_OVERLAP): List<Target> {
        val step = fieldOfViewY * (1 - overlap)
        val up = generateSequence(0.0) { if (it >= PI / 2) null else minOf(it + step, PI / 2) }.toList()
        return (up + -step).map { Target(0.0, it) }
    }

    private val PEOPLE_HEIGHT = radians(45.0)
    private const val ROW_OVERLAP = 0.4 // More than a sphere, because each shot has only two neighbours.
    private val POLE_MARGIN = radians(5.0)
}
