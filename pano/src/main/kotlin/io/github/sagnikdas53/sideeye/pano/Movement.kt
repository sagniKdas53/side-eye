package io.github.sagnikdas53.sideeye.pano

import java.util.BitSet
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Finds people and other things that were not in one place for the whole capture. Where two shots taken at
 * different times disagree, one of them shows something in front of the scene. Its outline gives it away: a
 * person ends sharply there, while the scene behind them runs on. The shot with the person is marked, so the
 * panorama uses the other one. That also works for someone who stood still for half of the shots, because it
 * does not count how many shots saw them.
 *
 * Nothing is ever invented: every pixel still comes from a real shot. A person whose background was only partly
 * seen is left in whole, instead of cut in two.
 */
internal class Movement private constructor(
    private val marked: List<BitSet>, private val shifted: BitSet, val unsettled: List<Target>,
) {

    fun covers(shot: Int, d: Vec3): Boolean = marked[shot].get(cell(d))

    /** Whether something here is in a slightly different place in each shot, so a cut through it would show. */
    fun shifts(d: Vec3): Boolean = shifted.get(cell(d))

    /** One shot on the grid: the cells it covers, in rising order, and the darkest and brightest colour around each. */
    private class Layer(val cells: IntArray, val looks: ByteArray)

    /** A place where shot [a] and shot [b] disagree. [odd] is the shot with something in front, or -1 if unclear. */
    private class Dispute(val a: Int, val b: Int, val cells: IntArray, val odd: Int)

    companion object {
        private const val WIDTH = 1024
        private const val HEIGHT = WIDTH / 2
        private const val SIZE = WIDTH * HEIGHT
        const val LOOKS = 6
        private const val TOLERANCE = 24
        private const val FAINT = 12 // Enough next to a clear difference, such as grey trousers on a grey road.
        private const val GROW = 3 // Cells, about 1 degree, to take in soft edges and shadows.
        private const val ACROSS = 8 // Cells, from the side of a person to the middle.
        private const val OUTSIDE = 4 // Cells from a dispute to where the scene is surely undisturbed.
        private const val MIN_AREA = 14.0 // Cells at eye level, about 1.7 square degrees.
        private const val MIN_OUTLINE = 6
        private const val SURE = 0.25 // How much sharper the outline must be in one shot, as a share of the dispute.
        private const val NOTHING = -2
        private const val MIXED = 0.25 // The share of the outline that may point to the other shot.
        private const val CORE = 5 // Cells across. Something out of place by a little is thinner than this.
        private const val OPEN = 3 // Cells. Fewer than this say nothing about whether a person goes on.
        private const val ONE_LOOK = 25.0 // Degrees. One more shot settles everything this near to its middle.
        private val direction = PanoramaArea(WIDTH, 0, 0, WIDTH, HEIGHT).directions()
        private val STEPS = arrayOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, -1 to 1, 1 to -1, -1 to -1)

        private fun cell(d: Vec3): Int {
            val x = ((d.yaw + PI) / (2 * PI) * WIDTH).toInt().coerceIn(0, WIDTH - 1)
            val y = ((PI / 2 - d.pitch) / PI * HEIGHT).toInt().coerceIn(0, HEIGHT - 1)
            return y * WIDTH + x
        }

        private fun neighbour(cell: Int, step: Pair<Int, Int>): Int {
            val y = cell / WIDTH + step.second
            return if (y !in 0 until HEIGHT) -1 else y * WIDTH + Math.floorMod(cell % WIDTH + step.first, WIDTH)
        }

        /** How big a group of cells looks. Cells get narrower towards the poles. */
        private fun areaOf(cells: IntArray) = cells.sumOf { cos(PI / 2 - (it / WIDTH + 0.5) / HEIGHT * PI) }

        /**
         * [moments] tells which shots were taken together, because those agree without proving anything.
         * [reaches] says whether a shot can be trusted to show a direction. [looks] fills in the lowest red, green
         * and blue around a direction, and then the highest. Comparing ranges keeps an edge that is slightly out
         * of place from counting as movement.
         */
        fun find(
            moments: List<Int>, onProgress: (Float) -> Unit, reaches: (Int, Vec3) -> Boolean, looks: (Int, Vec3, ByteArray, Int) -> Unit,
        ): Movement {
            val shots = moments.size
            val counter = Counter(2 * shots, onProgress)
            val layers = arrayOfNulls<Layer>(shots)
            parallel(shots) { i ->
                val cells = IntArray(SIZE)
                var n = 0
                for (cell in 0 until SIZE) if (reaches(i, direction(cell))) cells[n++] = cell
                val seen = ByteArray(n * LOOKS)
                for (k in 0 until n) looks(i, direction(cells[k]), seen, k * LOOKS)
                layers[i] = Layer(cells.copyOf(n), seen)
                counter.tick()
            }
            val found = ConcurrentLinkedQueue<Dispute>()
            parallel(shots) { a ->
                val compare = Comparison(layers.map { it!! }, a)
                for (b in a + 1 until shots) if (moments[a] != moments[b]) found += compare.disputes(b)
                counter.tick()
            }
            val odd = List(shots) { BitSet(SIZE) }
            for (dispute in found) if (dispute.odd >= 0) for (cell in grown(dispute.cells, GROW)) odd[dispute.odd].set(cell)
            val places = layers.map { layer -> BitSet(SIZE).also { set -> layer!!.cells.forEach(set::set) } }
            val open = keepWhole(moments, places, odd)
            val doubtful = found.filter { it.odd < 0 && hasCore(it.cells) }
            val shifted = BitSet(SIZE)
            for (dispute in doubtful) for (cell in grown(dispute.cells, ACROSS)) shifted.set(cell)
            // A third shot may have shown already that someone was there in both.
            val left = doubtful.filter { d -> d.cells.count { odd[d.a].get(it) || odd[d.b].get(it) } * 2 < d.cells.size }
            return Movement(odd, shifted, targets(open + left.map { it.cells }))
        }

        /** Compares shot [a] with others. */
        private class Comparison(private val layers: List<Layer>, private val a: Int) {
            private val first = layers[a]
            private val placeA = IntArray(SIZE) { -1 }.also { for ((n, cell) in first.cells.withIndex()) it[cell] = n }

            fun disputes(b: Int): List<Dispute> {
                val second = layers[b]
                val both = second.cells.indices.filter { placeA[second.cells[it]] >= 0 }
                if (both.isEmpty()) return emptyList()
                val placeB = IntArray(SIZE) { -1 }
                val state = ByteArray(SIZE) // 1 where the shots disagree, 2 once that place has been looked at.
                val strong = BitSet(SIZE)
                for (n in both) {
                    val cell = second.cells[n]
                    placeB[cell] = n
                    val gap = gap(first, placeA[cell], second, n)
                    if (gap > FAINT) state[cell] = 1
                    if (gap > TOLERANCE) strong.set(cell)
                }
                val found = mutableListOf<Dispute>()
                for (n in both) {
                    val start = second.cells[n]
                    if (state[start] != 1.toByte()) continue
                    val group = connected(start) { cell -> (state[cell] == 1.toByte()).also { if (it) state[cell] = 2 } }
                    if (areaOf(group.filter(strong::get).toIntArray()) < MIN_AREA) continue
                    val odd = oddOne(b, group, placeB, state)
                    if (odd != NOTHING) found += Dispute(a, b, group, odd)
                }
                return found
            }

            /**
             * Which of the two shots changes suddenly at the outline of [group], or -1 if that is unclear. [NOTHING]
             * if there is hardly an outline, as with clouds and glare.
             */
            private fun oddOne(b: Int, group: IntArray, placeB: IntArray, state: ByteArray): Int {
                val second = layers[b]
                val source = HashMap<Int, Int>()
                group.forEach { source[it] = it }
                var edge = group.toList()
                repeat(OUTSIDE) {
                    val next = ArrayList<Int>()
                    for (cell in edge) for (step in STEPS) {
                        val q = neighbour(cell, step)
                        if (q >= 0 && q !in source) {
                            source[q] = source.getValue(cell)
                            next += q
                        }
                    }
                    edge = next
                }
                var sharpA = 0.0
                var sharpB = 0.0
                var between = 0.0
                var sharperA = 0
                var sharperB = 0
                var n = 0
                for (cell in edge) {
                    if (placeA[cell] < 0 || placeB[cell] < 0 || state[cell] > 0) continue
                    val inside = source.getValue(cell)
                    val stepA = minOf(MAX_GAP, gap(first, placeA[cell], first, placeA[inside]))
                    val stepB = minOf(MAX_GAP, gap(second, placeB[cell], second, placeB[inside]))
                    sharpA += stepA
                    sharpB += stepB
                    if (stepA > stepB + TOLERANCE) sharperA++
                    if (stepB > stepA + TOLERANCE) sharperB++
                    between += minOf(MAX_GAP, gap(first, placeA[inside], second, placeB[inside]))
                    n++
                }
                if (n < MIN_OUTLINE) return -1
                if (maxOf(sharpA, sharpB) < between * SURE) return NOTHING
                val lead = (sharpA - sharpB) / between
                // Someone who stands still looks shifted when the phone swings, and then each shot has a side of its own.
                if (minOf(sharperA, sharperB) > maxOf(sharperA, sharperB) * MIXED) return -1
                return if (lead > SURE) a else if (lead < -SURE) b else -1
            }
        }

        private const val MAX_GAP = 100.0

        /** The distance between two ranges of colours, or 0 if they touch. */
        private fun gap(a: Layer, ia: Int, b: Layer, ib: Int): Double {
            var sum = 0
            for (c in 0..2) {
                val lowA = a.looks[ia * LOOKS + c].toInt() and 255
                val highA = a.looks[ia * LOOKS + c + 3].toInt() and 255
                val lowB = b.looks[ib * LOOKS + c].toInt() and 255
                val highB = b.looks[ib * LOOKS + c + 3].toInt() and 255
                val gap = maxOf(lowA - highB, lowB - highA, 0)
                sum += gap * gap
            }
            return sqrt(sum.toDouble())
        }

        /** All cells that can be reached from [start]. [take] says whether a cell belongs, and must do so only once. */
        private inline fun connected(start: Int, take: (Int) -> Boolean): IntArray {
            val group = ArrayList<Int>()
            if (take(start)) group += start
            var at = 0
            while (at < group.size) {
                val cell = group[at++]
                for (step in STEPS) {
                    val q = neighbour(cell, step)
                    if (q >= 0 && take(q)) group += q
                }
            }
            return group.toIntArray()
        }

        private fun grown(cells: IntArray, by: Int) = BitSet(SIZE).apply {
            for (cell in cells) for (dy in -by..by) for (dx in -by..by) {
                val q = neighbour(cell, dx to dy)
                if (q >= 0) set(q)
            }
        }.stream().toArray()

        /**
         * Takes away the marks of anyone whose background was seen only in part, because leaving out that part
         * would cut the person in two. Returns the places where that happened.
         */
        private fun keepWhole(moments: List<Int>, places: List<BitSet>, odd: List<BitSet>): List<IntArray> {
            val open = List(odd.size) { i ->
                val left = odd[i].clone() as BitSet
                val groups = mutableListOf<IntArray>()
                while (true) {
                    val start = left.nextSetBit(0)
                    if (start < 0) break
                    groups += connected(start) { cell -> left.get(cell).also { left.clear(cell) } }
                }
                groups.filter { group ->
                    group.count { cell ->
                        STEPS.any { step ->
                            val q = neighbour(cell, step)
                            // The person may go on here, and no shot shows the scene on both sides of this line.
                            q >= 0 && places[i].get(q) && !odd[i].get(q) && places[i].get(cell) &&
                                odd.indices.none { moments[it] != moments[i] && places[it].get(cell) && places[it].get(q) && !odd[it].get(cell) }
                        }
                    } >= OPEN
                }
            }
            for ((i, groups) in open.withIndex()) for (group in groups) for (cell in group) odd[i].clear(cell)
            return open.flatten()
        }

        /** Whether a place is more than a thin line along something that is slightly out of place. */
        private fun hasCore(cells: IntArray): Boolean {
            val all = cells.toHashSet()
            return cells.any { cell -> (0 until CORE * CORE).all { neighbour(cell, it % CORE to it / CORE) in all } }
        }

        /** Directions for more shots, so that each group is near the middle of one. The biggest groups come first. */
        private fun targets(groups: List<IntArray>): List<Target> {
            val chosen = mutableListOf<Vec3>()
            for (group in groups.sortedByDescending(::areaOf)) {
                val middle = group.map(direction).reduce { a, b -> a + b }.unit()
                if (chosen.none { degrees(it.angleTo(middle)) < ONE_LOOK }) chosen += middle
            }
            return chosen.map { Target(it.yaw, it.pitch) }
        }
    }
}
