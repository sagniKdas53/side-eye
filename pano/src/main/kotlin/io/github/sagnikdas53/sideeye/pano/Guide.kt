package io.github.sagnikdas53.sideeye.pano

import java.util.ArrayDeque
import kotlin.math.cos
import kotlin.math.sin

/** Remembers where the phone pointed over the last few seconds, so each picture gets the direction it was taken in. */
class PoseHistory(private val keepNs: Long = 3_000_000_000) {
    private class Sample(val timeNs: Long, val rotation: Rotation)

    private val samples = ArrayDeque<Sample>()

    @Synchronized fun add(timeNs: Long, rotation: Rotation) {
        if (samples.isNotEmpty() && timeNs <= samples.last.timeNs) return
        samples.addLast(Sample(timeNs, rotation))
        while (timeNs - samples.first.timeNs > keepNs) samples.removeFirst()
    }

    @Synchronized fun latest(): Rotation? = samples.peekLast()?.rotation

    /**
     * The time to look up for a picture. Normally its own, but some phones time their cameras by another
     * clock, and then the newest reading is the best guess.
     */
    @Synchronized fun timeFor(pictureNs: Long): Long? =
        if (at(pictureNs) != null) pictureNs else samples.peekLast()?.timeNs

    /** The direction at a moment, worked out between the two nearest readings. Null if it is too far from any. */
    @Synchronized fun at(timeNs: Long): Rotation? {
        var before: Sample? = null
        for (sample in samples) {
            if (sample.timeNs < timeNs) {
                before = sample
                continue
            }
            if (before == null) return sample.rotation.takeIf { sample.timeNs - timeNs < MAX_GAP_NS }
            val part = (timeNs - before.timeNs).toDouble() / (sample.timeNs - before.timeNs)
            return Rotation.around((sample.rotation * before.rotation.inverse()).toVector() * part) * before.rotation
        }
        return before?.rotation?.takeIf { timeNs - before.timeNs < MAX_GAP_NS }
    }

    /** How fast the phone was turning, in degrees per second. */
    fun speedAt(timeNs: Long): Double {
        val now = at(timeNs) ?: return Double.MAX_VALUE
        val earlier = at(timeNs - SPEED_NS) ?: return Double.MAX_VALUE
        return degrees((now * earlier.inverse()).toVector().length) / (SPEED_NS / 1e9)
    }

    private companion object {
        const val MAX_GAP_NS = 100_000_000L
        const val SPEED_NS = 100_000_000L
    }
}

object PhoneAxes {
    /**
     * Turns rear camera directions into phone directions. The phone's x is right and y is up on the upright
     * screen, and z comes out of the screen. [sensorOrientation] is what Android reports for the camera.
     */
    fun rearCamera(sensorOrientation: Int): Rotation {
        val angle = radians(sensorOrientation.toDouble())
        return Rotation.columns(
            Vec3(cos(angle), -sin(angle), 0.0),
            Vec3(-sin(angle), -cos(angle), 0.0),
            Vec3(0.0, 0.0, -1.0),
        )
    }

    /** Builds a rotation from Android's nine-number, row by row matrix. */
    fun fromMatrix(m: FloatArray) = Rotation.columns(
        Vec3(m[0].toDouble(), m[3].toDouble(), m[6].toDouble()),
        Vec3(m[1].toDouble(), m[4].toDouble(), m[7].toDouble()),
        Vec3(m[2].toDouble(), m[5].toDouble(), m[8].toDouble()),
    )

    /** A turn around the vertical that brings the given yaw to 0. */
    fun levelTurn(yaw: Double) = Rotation.around(Vec3(0.0, 0.0, yaw))
}

/** Decides when to take a shot, and where to point next. */
class CaptureGuide(
    val targets: List<Target>,
    private val shotsPerSpot: Int,
    private val pauseNs: Long,
) {
    private val directions = targets.map { Vec3.of(it.yaw, it.pitch) }
    private val taken = IntArray(targets.size)
    private var lastSpot = -1
    private var lastShotNs = 0L

    fun shotsAt(spot: Int) = taken[spot]
    fun isDone(spot: Int) = taken[spot] >= shotsPerSpot
    val spotsDone: Int get() = targets.indices.count(::isDone)
    val finished: Boolean get() = spotsDone == targets.size

    /** The spot to photograph right now, or null if the phone is not pointing at one or is still moving. */
    fun spotToShoot(timeNs: Long, forward: Vec3, degreesPerSecond: Double): Int? {
        if (degreesPerSecond > MAX_SPEED) return null
        val spot = nearest(forward) ?: return null
        if (degrees(forward.angleTo(directions[spot])) > MAX_MISS_DEGREES) return null
        // People need time to walk on before the next shot of the same spot can help.
        if (spot == lastSpot && timeNs - lastShotNs < pauseNs) return null
        return spot
    }

    /** The closest spot that still needs shots. */
    fun nearest(forward: Vec3): Int? =
        targets.indices.filterNot(::isDone).minByOrNull { forward.angleTo(directions[it]) }

    fun took(spot: Int, timeNs: Long) {
        taken[spot]++
        lastSpot = spot
        lastShotNs = timeNs
    }

    companion object {
        const val MAX_MISS_DEGREES = 4.0
        const val MAX_SPEED = 4.0
    }
}
