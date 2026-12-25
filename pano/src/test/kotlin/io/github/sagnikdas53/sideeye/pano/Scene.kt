package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt

/** A made-up world with detail in every direction, so results can be compared with the truth. */
object Scene {
    private const val WIDTH = 2048
    private val world = PanoramaArea(WIDTH, 0, 0, WIDTH, WIDTH / 2)

    /** Working out the scene is slow, so it is done once and looked up after that. */
    private val map: Planes by lazy {
        val channels = Array(3) { FloatArray(WIDTH * WIDTH / 2) }
        parallel(WIDTH / 2) { y ->
            for (x in 0 until WIDTH) {
                val rgb = paint(world.direction(x.toDouble(), y.toDouble()))
                for (c in 0..2) channels[c][y * WIDTH + x] = rgb[c].toFloat()
            }
        }
        Planes(WIDTH, WIDTH / 2, channels)
    }

    fun colour(d: Vec3): DoubleArray {
        val x = (d.yaw + PI) / (2 * PI) * WIDTH - 0.5
        val y = (PI / 2 - d.pitch) / PI * WIDTH / 2 - 0.5
        return DoubleArray(3) { map.sample(it, x, y).toDouble() }
    }

    private fun paint(d: Vec3): DoubleArray {
        val broad = noise(d, 2.0, 1) * 0.5
        val fine = noise(d, 9.0, 2) * 0.35 + noise(d, 30.0, 3) * 0.3 + noise(d, 90.0, 4) * 0.2
        return DoubleArray(3) { c -> (70 + 130 * (broad + fine * (0.8 + 0.2 * noise(d, 5.0, 10 + c)))).coerceIn(5.0, 250.0) }
    }

    fun photograph(
        camera: Camera, rotation: Rotation, gain: Double = 1.0, vignette: Double = 0.0, person: Vec3? = null, room: Vec3? = null,
    ): RgbImage {
        val image = RgbImage(camera.width, camera.height)
        parallel(camera.height) { y ->
            for (x in 0 until camera.width) {
                val local = camera.direction(x.toDouble(), y.toDouble())
                val light = gain * (1 - vignette * (1 - local.z.pow(4)))
                val d = if (room == null) rotation * local else ontoWall(rotation, rotation * local, room)
                val rgb = if (person != null && isPerson(d, person)) PERSON else colour(d)
                var pixel = 255
                for (c in 0..2) pixel = pixel shl 8 or (rgb[c] * light).roundToInt().coerceIn(0, 255)
                image.pixels[y * camera.width + x] = pixel
            }
        }
        return image
    }

    /**
     * Where a ray from a camera at arm's length ends on the walls of a box, [room] arm's lengths from the middle
     * to each side. From the middle, the walls look like the usual scene.
     */
    private fun ontoWall(rotation: Rotation, ray: Vec3, room: Vec3): Vec3 {
        val camera = rotation * Vec3(0.0, 0.0, 1.0)
        fun reach(from: Double, step: Double, side: Double) =
            if (step > 0) (side - from) / step else if (step < 0) (-side - from) / step else Double.MAX_VALUE
        val along = minOf(reach(camera.x, ray.x, room.x), reach(camera.y, ray.y, room.y), reach(camera.z, ray.z, room.z))
        return (camera + ray * along).unit()
    }

    val PERSON = doubleArrayOf(230.0, 30.0, 30.0)

    /** A red figure, 4 degrees wide and 14 degrees tall. */
    fun isPerson(d: Vec3, person: Vec3) =
        abs(d.yaw - person.yaw) < radians(2.0) && abs(d.pitch - person.pitch) < radians(7.0)

    private fun noise(d: Vec3, scale: Double, seed: Int): Double {
        val x = d.x * scale
        val y = d.y * scale
        val z = d.z * scale
        val x0 = floor(x).toInt()
        val y0 = floor(y).toInt()
        val z0 = floor(z).toInt()
        fun ease(t: Double) = t * t * (3 - 2 * t)
        val fx = ease(x - x0)
        val fy = ease(y - y0)
        val fz = ease(z - z0)
        var sum = 0.0
        for (i in 0..7) {
            val dx = i and 1
            val dy = i shr 1 and 1
            val dz = i shr 2
            sum += hash(x0 + dx, y0 + dy, z0 + dz, seed) *
                (if (dx == 1) fx else 1 - fx) * (if (dy == 1) fy else 1 - fy) * (if (dz == 1) fz else 1 - fz)
        }
        return sum
    }

    private fun hash(x: Int, y: Int, z: Int, seed: Int): Double {
        var h = x * 374761393 + y * 668265263 + z * 1274126177 + seed * 1911520717
        h = (h xor (h ushr 13)) * 1274126177
        h = h xor (h ushr 16)
        return (h and 0xffffff) / 16777215.0
    }
}
