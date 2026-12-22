package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * World directions: x is right of the starting view, y is straight ahead, z is up.
 * Camera directions: x is right in the picture, y is down in the picture, z is out through the lens.
 */

data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(s: Double) = Vec3(x * s, y * s, z * s)
    infix fun dot(o: Vec3) = x * o.x + y * o.y + z * o.z
    infix fun cross(o: Vec3) = Vec3(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
    val length: Double get() = sqrt(this dot this)
    fun unit() = this * (1 / length)

    /** The angle to another direction. Accurate for tiny angles too. */
    fun angleTo(o: Vec3) = atan2((this cross o).length, this dot o)

    /** Left to right position on the sphere, from -PI to PI. */
    val yaw: Double get() = atan2(x, y)
    val pitch: Double get() = asin((z / length).coerceIn(-1.0, 1.0))

    companion object {
        fun of(yaw: Double, pitch: Double) = Vec3(cos(pitch) * sin(yaw), cos(pitch) * cos(yaw), sin(pitch))
    }
}

/** A rotation, stored as a matrix. Camera rotations turn camera directions into world directions. */
class Rotation private constructor(private val m: DoubleArray) {
    operator fun times(v: Vec3) = Vec3(
        m[0] * v.x + m[1] * v.y + m[2] * v.z,
        m[3] * v.x + m[4] * v.y + m[5] * v.z,
        m[6] * v.x + m[7] * v.y + m[8] * v.z,
    )

    operator fun times(o: Rotation) = Rotation(DoubleArray(9) { i ->
        val row = i / 3 * 3
        val col = i % 3
        m[row] * o.m[col] + m[row + 1] * o.m[col + 3] + m[row + 2] * o.m[col + 6]
    })

    fun inverse() = Rotation(doubleArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]))

    /** The rotation as an axis whose length is the angle. Not valid close to half a turn. */
    fun toVector(): Vec3 {
        val v = Vec3(m[7] - m[5], m[2] - m[6], m[3] - m[1]) * 0.5
        val sine = v.length
        return if (sine < 1e-12) v else v * (atan2(sine, (m[0] + m[4] + m[8] - 1) / 2) / sine)
    }

    companion object {
        val IDENTITY = Rotation(doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 1.0))

        fun columns(a: Vec3, b: Vec3, c: Vec3) =
            Rotation(doubleArrayOf(a.x, b.x, c.x, a.y, b.y, c.y, a.z, b.z, c.z))

        /** Turns around [v] by its length in radians. */
        fun around(v: Vec3): Rotation {
            val angle = v.length
            if (angle < 1e-15) return IDENTITY
            val (x, y, z) = v * (1 / angle)
            val c = cos(angle)
            val s = sin(angle)
            val t = 1 - c
            return Rotation(doubleArrayOf(
                t * x * x + c, t * x * y - s * z, t * x * z + s * y,
                t * x * y + s * z, t * y * y + c, t * y * z - s * x,
                t * x * z - s * y, t * y * z + s * x, t * z * z + c,
            ))
        }

        /** A camera pointing at a direction. [roll] turns the camera clockwise around its own lens. */
        fun looking(yaw: Double, pitch: Double, roll: Double = 0.0): Rotation {
            val forward = Vec3.of(yaw, pitch)
            val right = Vec3(cos(yaw), -sin(yaw), 0.0)
            return columns(right, forward cross right, forward) * around(Vec3(0.0, 0.0, roll))
        }

        /** The rotation that best carries each first direction to its second one. Needs two or more pairs. */
        fun between(a1: Vec3, a2: Vec3, b1: Vec3, b2: Vec3): Rotation {
            fun frame(p: Vec3, q: Vec3): Rotation {
                val x = (p + q).unit()
                val z = (p cross q).unit()
                return columns(x, z cross x, z)
            }
            return frame(b1, b2) * frame(a1, a2).inverse()
        }
    }
}

/** A lens without distortion, which is what Android delivers by default. Sizes and focal length are in pixels. */
data class Camera(val width: Int, val height: Int, val focal: Double) {
    val centreX: Double get() = (width - 1) / 2.0
    val centreY: Double get() = (height - 1) / 2.0
    val fieldOfViewX: Double get() = 2 * atan(width / 2.0 / focal)
    val fieldOfViewY: Double get() = 2 * atan(height / 2.0 / focal)

    fun direction(x: Double, y: Double) = Vec3((x - centreX) / focal, (y - centreY) / focal, 1.0).unit()

    fun scaledTo(newWidth: Int, newHeight: Int) = Camera(newWidth, newHeight, focal * newWidth / width)

    companion object {
        fun fromSensor(width: Int, height: Int, focalMm: Double, sensorWidthMm: Double) =
            Camera(width, height, focalMm / sensorWidthMm * width)
    }
}

internal fun radians(degrees: Double) = degrees * PI / 180
internal fun degrees(radians: Double) = radians * 180 / PI
