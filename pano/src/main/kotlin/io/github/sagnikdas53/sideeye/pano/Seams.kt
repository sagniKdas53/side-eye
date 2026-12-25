package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos

/**
 * Decides which shot each part of the panorama comes from, on an even grid over the whole sphere. Cuts between
 * shots go where both show the same thing, so they do not run through a railing or a person.
 */
internal class Seams private constructor(private val owners: IntArray) {
    /** Names the shots chosen at the four grid points around direction [d], and how near each point is. */
    fun around(d: Vec3, use: (shot: Int, share: Double) -> Unit) {
        val gx = (d.yaw + PI) / (2 * PI) * WIDTH - 0.5
        val gy = ((PI / 2 - d.pitch) / PI * HEIGHT - 0.5).coerceIn(0.0, HEIGHT - 1.0)
        val x = Math.floor(gx).toInt()
        val y = minOf(gy.toInt(), HEIGHT - 2)
        val fx = gx - x
        val fy = gy - y
        use(at(x, y), (1 - fx) * (1 - fy))
        use(at(x + 1, y), fx * (1 - fy))
        use(at(x, y + 1), (1 - fx) * fy)
        use(at(x + 1, y + 1), fx * fy)
    }

    private fun at(x: Int, y: Int) = owners[y * WIDTH + Math.floorMod(x, WIDTH)]

    /** One shot as the grid sees it. */
    private class Layer(
        /** Grid points that the shot covers, and for every grid point its place in that list, or -1. */
        val points: IntArray,
        val index: IntArray,
        /** What it costs to use the shot at each covered point. */
        val price: IntArray,
        /** [LOOKS] numbers for each covered point, to compare with other shots. */
        val looks: ByteArray,
    )

    companion object {
        const val WIDTH = 512
        const val HEIGHT = WIDTH / 2
        const val LOOKS = 7
        private const val SCALE = 1000
        private const val SAME = 25 // The cost of a cut where both shots look the same.
        private const val WHOLE_PRICE = 1000 // What a cut costs on top of that where it would show.
        private const val DIFFERENT = 45 // Difference in brightness that counts as completely different.
        private const val SWEEPS = 2
        private val direction = PanoramaArea(WIDTH, 0, 0, WIDTH, HEIGHT).directions()

        /**
         * [price] says what it costs to use a shot in a direction, or a negative number if it does not reach.
         * [looks] fills in [LOOKS] brightness values around a direction. [whole] says where cuts should stay away.
         */
        fun find(
            shots: Int, onProgress: (Float) -> Unit, price: (Int, Vec3) -> Double, looks: (Int, Vec3, ByteArray, Int) -> Unit,
            whole: (Vec3) -> Boolean,
        ): Seams {
            val counter = Counter((SWEEPS + 1) * shots, onProgress)
            val layers = arrayOfNulls<Layer>(shots)
            parallel(shots) {
                layers[it] = layer(it, price, looks)
                counter.tick()
            }
            val seams = Search(layers.map { it!! }, BooleanArray(WIDTH * HEIGHT) { whole(direction(it)) })
            repeat(SWEEPS) {
                for (i in 0 until shots) {
                    seams.grow(i)
                    counter.tick()
                }
            }
            return Seams(seams.owners)
        }

        private fun layer(shot: Int, price: (Int, Vec3) -> Double, looks: (Int, Vec3, ByteArray, Int) -> Unit): Layer {
            val index = IntArray(WIDTH * HEIGHT) { -1 }
            val points = IntArray(WIDTH * HEIGHT)
            val prices = IntArray(WIDTH * HEIGHT)
            var n = 0
            for (at in index.indices) {
                val d = direction(at)
                val p = price(shot, d)
                if (p < 0) continue
                index[at] = n
                points[n] = at
                prices[n++] = (p * SCALE * widthOf(at)).toInt()
            }
            val seen = ByteArray(n * LOOKS)
            for (i in 0 until n) looks(shot, direction(points[i]), seen, i * LOOKS)
            return Layer(points.copyOf(n), index, prices.copyOf(n), seen)
        }

        /** How wide a grid cell is, compared with one on the horizon. */
        private fun widthOf(at: Int) = maxOf(0.03, cos(PI / 2 - (at / WIDTH + 0.5) / HEIGHT * PI))

        private val STEP_X = intArrayOf(1, -1, 0, 0)
        private val STEP_Y = intArrayOf(0, 0, 1, -1)

        private fun neighbour(at: Int, k: Int): Int {
            val y = at / WIDTH + STEP_Y[k]
            return if (y !in 0 until HEIGHT) -1 else y * WIDTH + Math.floorMod(at % WIDTH + STEP_X[k], WIDTH)
        }
    }

    /**
     * Improves the choice one shot at a time: each step finds the best region to hand over to that shot,
     * which is the same problem as the most water that can flow through a network of pipes.
     */
    private class Search(private val layers: List<Layer>, private val whole: BooleanArray) {
        val owners = IntArray(WIDTH * HEIGHT) { at ->
            layers.indices.filter { layers[it].index[at] >= 0 }.minByOrNull { layers[it].price[layers[it].index[at]] } ?: -1
        }

        /** How different two shots look at one grid point. */
        private fun difference(a: Int, b: Int, at: Int): Int {
            if (a == b) return 0
            if (a < 0 || b < 0) return 0
            val ia = layers[a].index[at]
            val ib = layers[b].index[at]
            if (ia < 0 || ib < 0) return SCALE
            var colour = 0
            for (c in 0..2) colour = maxOf(colour, gap(a, ia, b, ib, c))
            var detail = 0
            for (c in 3 until LOOKS) detail = maxOf(detail, gap(a, ia, b, ib, c))
            return (if (whole[at]) WHOLE_PRICE else 0) + minOf(SCALE, SAME + (colour + detail) * SCALE / (2 * DIFFERENT))
        }

        private fun gap(a: Int, ia: Int, b: Int, ib: Int, c: Int) =
            abs((layers[a].looks[ia * LOOKS + c].toInt() and 255) - (layers[b].looks[ib * LOOKS + c].toInt() and 255))

        /** The cost of a cut between grid point [p] taken from shot [a] and [q] taken from shot [b]. */
        private fun cut(a: Int, b: Int, p: Int, q: Int): Int {
            if (a == b) return 0
            val cost = difference(a, b, p) + difference(a, b, q)
            // A cut between two points above each other is as long as the cell is wide.
            return if (p / WIDTH == q / WIDTH) cost else (cost * widthOf(minOf(p, q))).toInt()
        }

        /** Counts the steps, and remembers the one that last changed each grid point and the one that last grew each shot. */
        private var step = 0
        private val changed = IntArray(WIDTH * HEIGHT)
        private val grown = IntArray(layers.size) { -1 }

        fun grow(shot: Int) {
            val layer = layers[shot]
            step++
            // Nothing has changed around this shot since its last turn, so it would come to the same answer.
            if (grown[shot] >= 0 && layer.points.none { changed[it] > grown[shot] }) return
            grown[shot] = step
            val points = layer.points.filter { owners[it] != shot }.toIntArray()
            if (points.isEmpty()) return
            val local = IntArray(WIDTH * HEIGHT) { -1 }
            for (i in points.indices) local[points[i]] = i
            val flow = Flow(points.size)
            parallel(points.size) { i ->
                val p = points[i]
                val old = owners[p]
                // Above 0 the point would rather stay with its owner.
                var stay = layer.price[layer.index[p]] - layers[old].price[layers[old].index[p]]
                for (k in 0..3) {
                    val q = neighbour(p, k)
                    if (q < 0) continue
                    val other = owners[q]
                    val j = local[q]
                    flow.next[4 * i + k] = j
                    if (j < 0) {
                        stay += cut(shot, other, p, q) - cut(old, other, p, q)
                    } else {
                        // Every pair is met from both ends. The first end carries the cost of both.
                        if (k % 2 == 0) {
                            val now = cut(old, other, p, q)
                            val onlyP = cut(shot, other, p, q)
                            stay += onlyP - now
                            flow.room[4 * i + k] = maxOf(0, onlyP + cut(old, shot, p, q) - now)
                        } else {
                            stay -= cut(old, shot, p, q)
                        }
                    }
                }
                flow.excess[i] = stay
            }
            val stays = flow.run()
            for (i in points.indices) if (!stays[i]) {
                owners[points[i]] = shot
                changed[points[i]] = step
            }
        }
    }

    /** Dinic's algorithm on a grid. Points with [excess] above 0 are springs, those below 0 are drains. */
    private class Flow(private val count: Int) {
        val next = IntArray(4 * count) { -1 }
        val room = IntArray(4 * count)
        val excess = IntArray(count)

        /** Returns which points stay connected to a spring. */
        fun run(): BooleanArray {
            val level = IntArray(count)
            val queue = IntArray(count)
            val tried = IntArray(count)
            val path = IntArray(count + 1)
            while (true) {
                level.fill(-1)
                var tail = 0
                for (i in 0 until count) if (excess[i] > 0) {
                    level[i] = 0
                    queue[tail++] = i
                }
                var head = 0
                var drained = false
                while (head < tail) {
                    val p = queue[head++]
                    if (excess[p] < 0) drained = true
                    for (e in 4 * p until 4 * p + 4) {
                        val q = next[e]
                        if (q >= 0 && room[e] > 0 && level[q] < 0) {
                            level[q] = level[p] + 1
                            queue[tail++] = q
                        }
                    }
                }
                if (!drained) return BooleanArray(count) { level[it] >= 0 }
                tried.fill(0)
                for (s in 0 until count) if (level[s] == 0) while (excess[s] > 0 && push(s, level, tried, path)) Unit
            }
        }

        /** Sends water from one spring down one path to a drain. */
        private fun push(spring: Int, level: IntArray, tried: IntArray, path: IntArray): Boolean {
            var depth = 0
            var p = spring
            while (true) {
                if (excess[p] < 0) {
                    var amount = minOf(excess[spring], -excess[p])
                    for (i in 0 until depth) amount = minOf(amount, room[path[i]])
                    for (i in 0 until depth) {
                        room[path[i]] -= amount
                        room[back(path[i])] += amount
                    }
                    excess[spring] -= amount
                    excess[p] += amount
                    return true
                }
                if (tried[p] == 4) {
                    if (depth == 0) return false
                    p = path[--depth] / 4
                    tried[p]++
                    continue
                }
                val e = 4 * p + tried[p]
                val q = next[e]
                if (q >= 0 && room[e] > 0 && level[q] == level[p] + 1) {
                    path[depth++] = e
                    p = q
                } else {
                    tried[p]++
                }
            }
        }

        /** The same pipe seen from its other end. Directions come in opposite pairs. */
        private fun back(e: Int) = 4 * next[e] + (e % 4 xor 1)
    }
}
