package io.github.sagnikdas53.sideeye.pano

import java.util.BitSet
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Finds people and other things that moved between shots. Where most moments agree on what is in a
 * direction, the shots that show something else are marked, so the panorama uses the others. Nothing
 * is ever invented: every pixel still comes from a real shot.
 */
internal class Movement private constructor(private val marked: List<BitSet>, val unsettled: List<Target>) {

    fun covers(shot: Int, d: Vec3): Boolean = marked[shot].get(cell(d))

    companion object {
        private const val WIDTH = 1024
        private const val HEIGHT = WIDTH / 2
        private const val GROW = 3 // Cells, about 1 degree, to take in soft edges and shadows.
        private const val TOLERANCE = 24f
        private val LOOSE = radians(0.6)
        private const val BLOCK = 32 // Cells in one side of a reported area, about 11 degrees.
        private const val MIN_CELLS = 40
        private val WHOLE = PanoramaArea(WIDTH, 0, 0, WIDTH, HEIGHT)

        private fun cell(d: Vec3): Int {
            val x = ((d.yaw + PI) / (2 * PI) * WIDTH).toInt().coerceIn(0, WIDTH - 1)
            val y = ((PI / 2 - d.pitch) / PI * HEIGHT).toInt().coerceIn(0, HEIGHT - 1)
            return y * WIDTH + x
        }

        /**
         * [moments] tells which shots were taken together, because those agree without proving anything.
         * [edge] and [colour] look into a shot in a given direction. Colours are compared as the range found
         * within [LOOSE] of the direction, so an edge that is slightly out of place does not count as movement.
         */
        fun find(
            moments: List<Int>, onProgress: (Float) -> Unit, edge: (Int, Vec3) -> Double, colour: (Int, Vec3) -> FloatArray,
        ): Movement {
            val counter = Counter(HEIGHT, onProgress)
            val rows = Array(HEIGHT) { emptyList<Pair<Int, Int>>() }
            val disputes = AtomicIntegerArray((WIDTH / BLOCK) * (HEIGHT / BLOCK))
            parallel(HEIGHT) { y ->
                val found = mutableListOf<Pair<Int, Int>>()
                for (x in 0 until WIDTH) {
                    val d = WHOLE.direction(x.toDouble(), y.toDouble())
                    // One vote for each moment, from the shot that sees this direction nearest its centre.
                    val edges = DoubleArray(moments.size) { edge(it, d) }
                    val voters = moments.indices.filter { edges[it] > 0.01 }.groupBy { moments[it] }.values
                        .map { shots -> shots.maxBy { edges[it] } }
                    if (voters.size < 2) continue
                    // Most of the time the shots agree on the very point, and then there is no need to look around it.
                    val exact = voters.map { Range(listOf(colour(it, d))) }
                    if (exact.all { near(exact[0], it) }) continue
                    val around = nearby(d)
                    val colours = voters.map { shot -> Range(around.map { colour(shot, it) }) }
                    val agreeing = colours.indices.map { i -> colours.indices.filter { near(colours[i], colours[it]) } }
                        .maxBy { it.size }
                    if (agreeing.size == voters.size) continue
                    if (agreeing.size >= 2 && agreeing.size * 2 > voters.size) {
                        val outvoted = voters.indices.filter { it !in agreeing }.map { moments[voters[it]] }
                        for (i in moments.indices) if (moments[i] in outvoted) found += i to y * WIDTH + x
                    } else {
                        disputes.incrementAndGet(y / BLOCK * (WIDTH / BLOCK) + x / BLOCK)
                    }
                }
                rows[y] = found
                counter.tick()
            }

            val marked = moments.map { BitSet(WIDTH * HEIGHT) }
            for (row in rows) for ((shot, cell) in row) for (dy in -GROW..GROW) for (dx in -GROW..GROW) {
                val y = cell / WIDTH + dy
                if (y in 0 until HEIGHT) marked[shot].set(y * WIDTH + Math.floorMod(cell % WIDTH + dx, WIDTH))
            }
            val unsettled = (0 until disputes.length()).filter { disputes[it] >= MIN_CELLS }.map {
                val centre = WHOLE.direction(
                    (it % (WIDTH / BLOCK) + 0.5) * BLOCK - 0.5, (it / (WIDTH / BLOCK) + 0.5) * BLOCK - 0.5,
                )
                Target(centre.yaw, centre.pitch)
            }
            return Movement(marked, unsettled)
        }

        private class Range(colours: List<FloatArray>) {
            val low = FloatArray(3) { c -> colours.minOf { it[c] } }
            val high = FloatArray(3) { c -> colours.maxOf { it[c] } }
        }

        private fun nearby(d: Vec3): List<Vec3> {
            val side = (if (abs(d.z) < 0.9) d cross Vec3(0.0, 0.0, 1.0) else d cross Vec3(1.0, 0.0, 0.0)).unit() * LOOSE
            val up = (side cross d)
            return listOf(d, d + side, d - side, d + up, d - up)
        }

        private fun near(a: Range, b: Range): Boolean {
            var sum = 0f
            for (c in 0..2) {
                val gap = maxOf(a.low[c] - b.high[c], b.low[c] - a.high[c], 0f)
                sum += gap * gap
            }
            return sqrt(sum) < TOLERANCE
        }
    }
}
