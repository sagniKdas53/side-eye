package io.github.sagnikdas53.sideeye.pano

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Small, smooth shifts that bring near things into the same place in every shot. No single position of the
 * cameras can do that, because near things really do look different from where each shot was taken.
 */
internal class Warp private constructor(
    private val cameras: List<Camera>,
    /** For each shot, how far to shift each point of an even grid over the picture, in camera directions. */
    private val grids: List<Array<FloatArray>>,
) {
    /** Where shot [i] shows what the panorama shows in camera direction [v]. */
    fun bend(i: Int, v: Vec3): Vec3 {
        if (v.z < 0.05) return v
        val grid = grids[i]
        val gx = place(v.x / v.z, cameras[i].width, cameras[i].focal)
        val gy = place(v.y / v.z, cameras[i].height, cameras[i].focal)
        val x = minOf(gx.toInt(), SIDE - 2)
        val y = minOf(gy.toInt(), SIDE - 2)
        val fx = (gx - x).toFloat()
        val fy = (gy - y).toFloat()
        val at = y * SIDE + x
        fun shift(c: Int): Double {
            val g = grid[c]
            val top = g[at] + (g[at + 1] - g[at]) * fx
            val bottom = g[at + SIDE] + (g[at + SIDE + 1] - g[at + SIDE]) * fx
            return (top + (bottom - top) * fy).toDouble()
        }
        return Vec3(v.x + shift(0), v.y + shift(1), v.z + shift(2))
    }

    companion object {
        private const val SIDE = 15
        private const val REACH = 1.1 // The grid goes a little past the edge of the picture.
        private const val ROUNDS = 6
        private const val STEPS = 80
        private const val STIFF = 0.6 // How strongly the shift keeps its slope from one grid point to the next.
        private const val LEVEL = 0.03 // How strongly it stays the same.
        private const val SMALL = 0.002 // How strongly it stays near zero.
        private val OUTLIER = radians(0.5)
        private val UNSURE = radians(0.6)

        private fun place(tangent: Double, size: Int, focal: Double) =
            ((tangent * 2 * focal / size / REACH + 1) / 2 * (SIDE - 1)).coerceIn(0.0, SIDE - 1.0)

        /** One matched point: the four grid points around it in each of its two shots, and their shares. */
        private class Pin(val a: IntArray, val b: IntArray, val shareA: DoubleArray, val shareB: DoubleArray)

        fun find(sightings: List<Sighting>, cameras: List<Camera>, rotations: List<Rotation>): Warp {
            val nodes = SIDE * SIDE
            val inverses = rotations.map { it.inverse() }
            // The shifts are solved as world directions, so those of two shots can be compared.
            var field = Array(3) { DoubleArray(nodes * cameras.size) }

            fun pinTo(shot: Int, d: Vec3): Pair<IntArray, DoubleArray> {
                val v = inverses[shot] * d
                val z = maxOf(v.z, 0.05)
                val gx = place(v.x / z, cameras[shot].width, cameras[shot].focal)
                val gy = place(v.y / z, cameras[shot].height, cameras[shot].focal)
                val x = minOf(floor(gx).toInt(), SIDE - 2)
                val y = minOf(floor(gy).toInt(), SIDE - 2)
                val at = shot * nodes + y * SIDE + x
                val fx = gx - x
                val fy = gy - y
                return intArrayOf(at, at + 1, at + SIDE, at + SIDE + 1) to
                    doubleArrayOf((1 - fx) * (1 - fy), fx * (1 - fy), (1 - fx) * fy, fx * fy)
            }

            fun shift(at: IntArray, share: DoubleArray): Vec3 {
                fun sum(f: DoubleArray) = f[at[0]] * share[0] + f[at[1]] * share[1] + f[at[2]] * share[2] + f[at[3]] * share[3]
                return Vec3(sum(field[0]), sum(field[1]), sum(field[2]))
            }

            var places = sightings.map { it.place }
            repeat(ROUNDS) {
                val pins = sightings.indices.map { i ->
                    val (a, shareA) = pinTo(sightings[i].a, places[i])
                    val (b, shareB) = pinTo(sightings[i].b, places[i])
                    Pin(a, b, shareA, shareB)
                }
                val trust = DoubleArray(pins.size) { i ->
                    val s = sightings[i]
                    val miss = (shift(pins[i].a, pins[i].shareA) - shift(pins[i].b, pins[i].shareB) - (s.pa - s.pb)).length
                    if (it == 0) 1.0 else 1 / (1 + (miss / OUTLIER) * (miss / OUTLIER))
                }
                val solved = Array(3) { DoubleArray(0) }
                parallel(3) { c ->
                    fun part(v: Vec3) = when (c) { 0 -> v.x; 1 -> v.y; else -> v.z }
                    solved[c] = solve(
                        field[c], cameras.size, pins, trust,
                        DoubleArray(pins.size) { i -> part(sightings[i].pa - sightings[i].pb) },
                        DoubleArray(pins.size) { i -> part(sightings[i].pa - sightings[i].place) },
                        DoubleArray(pins.size) { i -> part(sightings[i].pb - sightings[i].place) },
                        DoubleArray(pins.size) { i -> sureness(sightings[i].placeError) },
                    )
                }
                field = solved
                places = sightings.indices.map { i ->
                    val s = sightings[i]
                    (s.pa - shift(pins[i].a, pins[i].shareA) + s.pb - shift(pins[i].b, pins[i].shareB)).unit()
                }
            }
            return Warp(cameras, cameras.indices.map { i ->
                val grid = Array(3) { FloatArray(nodes) }
                for (n in 0 until nodes) {
                    val at = i * nodes + n
                    val v = inverses[i] * Vec3(field[0][at], field[1][at], field[2][at])
                    grid[0][n] = v.x.toFloat()
                    grid[1][n] = v.y.toFloat()
                    grid[2][n] = v.z.toFloat()
                }
                grid
            })
        }

        private fun sureness(error: Double) = 0.3 / (1 + (error / UNSURE) * (error / UNSURE))

        /** Conjugate gradients, because the grids have thousands of points and each touches only a few others. */
        private fun solve(
            start: DoubleArray, shots: Int, pins: List<Pin>, trust: DoubleArray,
            apart: DoubleArray, fromA: DoubleArray, fromB: DoubleArray, sure: DoubleArray,
        ): DoubleArray {
            fun apply(x: DoubleArray, out: DoubleArray, targets: Boolean) {
                out.fill(0.0)
                fun spread(at: IntArray, share: DoubleArray, value: Double) {
                    for (k in 0..3) out[at[k]] += share[k] * value
                }
                for (i in pins.indices) {
                    val p = pins[i]
                    var a = 0.0
                    var b = 0.0
                    if (!targets) for (k in 0..3) {
                        a += x[p.a[k]] * p.shareA[k]
                        b += x[p.b[k]] * p.shareB[k]
                    }
                    val both = trust[i] * (if (targets) apart[i] else a - b)
                    val own = trust[i] * sure[i]
                    spread(p.a, p.shareA, both + own * (if (targets) fromA[i] else a))
                    spread(p.b, p.shareB, -both + own * (if (targets) fromB[i] else b))
                }
                if (targets) return
                for (s in 0 until shots) for (y in 0 until SIDE) for (n in 0 until SIDE) {
                    val row = s * SIDE * SIDE + y * SIDE + n
                    out[row] += SMALL * x[row]
                    for (step in intArrayOf(1, SIDE)) {
                        val place = if (step == 1) n else y
                        if (place + 1 < SIDE) {
                            val d = LEVEL * (x[row + step] - x[row])
                            out[row + step] += d
                            out[row] -= d
                        }
                        if (place + 2 < SIDE) {
                            val d = STIFF * (x[row] - 2 * x[row + step] + x[row + 2 * step])
                            out[row] += d
                            out[row + step] -= 2 * d
                            out[row + 2 * step] += d
                        }
                    }
                }
            }

            val x = start.copyOf()
            val right = DoubleArray(x.size)
            val product = DoubleArray(x.size)
            apply(x, right, targets = true)
            apply(x, product, targets = false)
            val rest = DoubleArray(x.size) { right[it] - product[it] }
            val direction = rest.copyOf()
            var size = rest.sumOf { it * it }
            for (step in 0 until STEPS) {
                if (sqrt(size) < 1e-7) break
                apply(direction, product, targets = false)
                var bend = 0.0
                for (i in x.indices) bend += direction[i] * product[i]
                if (abs(bend) < 1e-30) break
                val along = size / bend
                for (i in x.indices) {
                    x[i] += along * direction[i]
                    rest[i] -= along * product[i]
                }
                val next = rest.sumOf { it * it }
                for (i in x.indices) direction[i] = rest[i] + next / size * direction[i]
                size = next
            }
            return x
        }
    }
}

/** One point seen in two shots, as world directions from each camera. */
internal class Sighting(
    val a: Int,
    val b: Int,
    val pa: Vec3,
    val pb: Vec3,
    /** Its direction from the point the phone was turned around, and how far off that may be. */
    val place: Vec3,
    val placeError: Double,
)
