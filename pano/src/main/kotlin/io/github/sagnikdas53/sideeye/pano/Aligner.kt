package io.github.sagnikdas53.sideeye.pano

import java.util.Random
import java.util.stream.Collectors
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A small copy of a shot. All small copies share one scale, so patches from different lenses compare directly. */
internal class SmallShot(val lens: String, val grey: GreyImage, val camera: Camera) {
    private val levels = mapOf(1 to grey, 2 to grey.shrink(2), 4 to grey.shrink(4))
    val features = findFeatures(grey)

    /** The picture shrunk by 1, 2 or 4. */
    fun level(factor: Int) = levels.getValue(factor)

    companion object {
        const val FOCAL = 320.0
        private const val CELL = 20
        private const val MARGIN = 4
        private const val MIN_CORNER = 12f

        /** The strongest corner in each cell. Flat areas such as clear sky give none. */
        private fun findFeatures(image: GreyImage): List<DoubleArray> {
            val soft = image.blurred(1.0)
            val w = image.width
            val h = image.height
            val xx = FloatArray(w * h)
            val yy = FloatArray(w * h)
            val xy = FloatArray(w * h)
            for (y in 1 until h - 1) for (x in 1 until w - 1) {
                val i = y * w + x
                val gx = (soft.data[i + 1] - soft.data[i - 1]) / 2
                val gy = (soft.data[i + w] - soft.data[i - w]) / 2
                xx[i] = gx * gx
                yy[i] = gy * gy
                xy[i] = gx * gy
            }
            val a = blur(xx, w, h, 2.5)
            val b = blur(yy, w, h, 2.5)
            val c = blur(xy, w, h, 2.5)
            val found = mutableListOf<DoubleArray>()
            for (top in MARGIN until h - MARGIN step CELL) for (left in MARGIN until w - MARGIN step CELL) {
                var best = MIN_CORNER / 10
                var at = -1
                for (y in top until min(top + CELL, h - MARGIN)) for (x in left until min(left + CELL, w - MARGIN)) {
                    val i = y * w + x
                    val half = (a[i] - b[i]) / 2
                    val strength = (a[i] + b[i]) / 2 - sqrt(half * half + c[i] * c[i])
                    if (strength > best) {
                        best = strength
                        at = i
                    }
                }
                if (at >= 0) found += doubleArrayOf((at % w).toDouble(), (at / w).toDouble())
            }
            return found
        }
    }
}

/** The same point seen in two shots, in small-copy pixels. */
internal class Match(val a: Int, val b: Int, val ax: Double, val ay: Double, val bx: Double, val by: Double)

internal class Alignment(
    val rotations: List<Rotation>,
    /** For each lens, the number to multiply its expected focal length by. */
    val focalScales: Map<String, Double>,
    /** For each lens, how much it bends straight lines. See [Camera.bend]. */
    val bends: Map<String, Double>,
    /** The matched points, for lining up near things. */
    val sightings: List<Sighting>,
    val errorDegrees: Double,
)

/**
 * Corrects the phone's motion sensor readings, which can be a few degrees off, by lining up the
 * detail that neighbouring shots share. Also measures each lens's focal length and distortion.
 *
 * A phone held in the hands swings around the person instead of turning on the spot, so near things shift
 * against far ones. The camera is therefore placed at arm's length from the turning point. A near thing may
 * then sit anywhere along the line that its unknown distance allows, and only a miss sideways of that line
 * counts fully as an alignment error.
 */
internal class Aligner(
    private val shots: List<SmallShot>,
    private val sensed: List<Rotation>,
    /** Leaders are lined up with each other. Any other shot is lined up with the leaders of its own spot. */
    private val leaders: List<Boolean>,
    private val spots: List<Int>,
    private val moments: List<Int>,
    private val onProgress: (Float) -> Unit = {},
) {
    private val lenses = shots.map { it.lens }.distinct()

    /** What is known about each lens so far, in the order of [lenses]. */
    private class Optics(val scales: DoubleArray, val bends: DoubleArray)

    /** Everything the matches are used to work out. */
    private class State(
        val rotations: List<Rotation>,
        val optics: Optics,
        /** How far each moment's camera was from its expected place at arm's length. */
        val shifts: List<Vec3>,
        /** How each lens is turned compared with the first one, as an axis in camera directions. */
        val mounts: List<Vec3>,
        /** How near things typically are, in arm's lengths divided by distance. */
        val nearness: Double,
    )

    private val momentNumbers = moments.distinct()
    private val momentOf = moments.map { momentNumbers.indexOf(it) }

    /** Shots from two lenses at one moment. The lenses are fixed in the phone, so one places the other. */
    private val partners = shots.indices.flatMap { a ->
        (a + 1 until shots.size).filter { moments[it] == moments[a] && shots[it].lens != shots[a].lens }.map { a to it }
    }

    /** Matches are first searched in pictures shrunk by [factor]. */
    private class Round(val factor: Int, val radius: Int, val toleranceDegrees: Double)

    fun align(): Alignment {
        var state = State(
            sensed, Optics(DoubleArray(lenses.size) { 1.0 }, DoubleArray(lenses.size)),
            momentNumbers.map { ZERO }, lenses.map { ZERO }, MAX_NEARNESS,
        )
        var matches = emptyList<Match>()
        for ((done, round) in ROUNDS.withIndex()) {
            val pairs = overlappingPairs(state.rotations)
            val counter = Counter(pairs.size) { onProgress((done + it) / ROUNDS.size) }
            // An even spread of points is enough, and keeps the time in check when there are many pairs.
            val budget = if (round === ROUNDS.last()) MAX_POINTS else MAX_POINTS / 2
            val points = (budget / max(1, pairs.size)).coerceIn(60, 1000)
            matches = IntStream.range(0, pairs.size).parallel()
                .mapToObj { i -> matchPair(pairs[i].first, pairs[i].second, state, round, points).also { counter.tick() } }
                .collect(Collectors.toList()).flatten()
            state = solve(state, matches)
            state = State(state.rotations, state.optics, state.shifts, state.mounts, typicalNearness(matches, state))
        }
        val errors = matches.map { degrees(compare(it, state).miss) }
        return Alignment(
            state.rotations, lenses.indices.associate { lenses[it] to state.optics.scales[it] },
            lenses.indices.associate { lenses[it] to state.optics.bends[it] },
            matches.map { sighting(it, state) },
            if (errors.isEmpty()) 0.0 else errors.sorted()[errors.size / 2],
        )
    }

    /** A view with nothing near leaves no doubt about distances, which makes the alignment more exact. */
    private fun typicalNearness(matches: List<Match>, state: State): Double {
        val near = matches.filter { momentOf[it.a] != momentOf[it.b] }.map { compare(it, state).nearness }
        if (near.isEmpty()) return MAX_NEARNESS
        return (4 * sqrt(near.sumOf { it * it } / near.size)).coerceIn(MIN_NEARNESS, MAX_NEARNESS)
    }

    private fun centre(shot: Int, state: State) = state.rotations[shot] * FORWARD + state.shifts[momentOf[shot]]

    /** How the two sightings of one point differ. */
    private class Difference(val pa: Vec3, val pb: Vec3, base: Vec3) {
        private val error = pa - pb
        private val slide = pa * (pa dot base) - base
        val length = slide.length

        /** The direction in which a near point shifts, and the one square to it. */
        val along = if (length > 1e-6) slide * (1 / length) else (pa cross LEFT).unit()
        val across = pa cross along
        val errorAlong = error dot along
        val errorAcross = error dot across

        /** Arm's lengths divided by distance: 0 is far away. */
        val nearness = if (length > 1e-6) (errorAlong / length).coerceIn(0.0, MAX_NEARNESS) else 0.0
        val freedom = if (errorAlong > 0 && errorAlong < MAX_NEARNESS * length) length else 0.0
        val miss = hypot(errorAcross, errorAlong - nearness * length)
    }

    private fun sighting(m: Match, state: State): Sighting {
        val seen = compare(m, state)
        val fromA = seen.pa + centre(m.a, state) * seen.nearness
        val fromB = seen.pb + centre(m.b, state) * seen.nearness
        // The further apart the cameras were, the better the distance to the point is known.
        return Sighting(m.a, m.b, seen.pa, seen.pb, (fromA + fromB).unit(), MATCH_SIGMA / 3 / max(seen.length, 1e-3))
    }

    private fun compare(m: Match, state: State) = Difference(
        ray(m.a, m.ax, m.ay, state.rotations, state.optics), ray(m.b, m.bx, m.by, state.rotations, state.optics),
        centre(m.a, state) - centre(m.b, state),
    )

    private fun lensOf(shot: Int) = lenses.indexOf(shots[shot].lens)

    private fun camera(shot: Int, optics: Optics, factor: Int = 1): Camera {
        val image = shots[shot].level(factor)
        val base = shots[shot].camera.scaledTo(image.width, image.height)
        val lens = lensOf(shot)
        return base.copy(focal = base.focal * optics.scales[lens], bend = optics.bends[lens])
    }

    private fun Camera.sees(d: Vec3): Boolean {
        if (d.z < 0.1) return false
        val reach = reach(d)
        return abs(d.x / d.z * reach) < width / 2.0 && abs(d.y / d.z * reach) < height / 2.0
    }

    private fun ray(shot: Int, x: Double, y: Double, rotations: List<Rotation>, optics: Optics) =
        rotations[shot] * camera(shot, optics).direction(x, y)

    private fun overlappingPairs(rotations: List<Rotation>): List<Pair<Int, Int>> {
        val steps = 7
        fun shared(a: Int, b: Int): Int {
            val ca = shots[a].camera
            val cb = shots[b].camera
            val turn = rotations[b].inverse() * rotations[a]
            var inside = 0
            for (iy in 0 until steps) for (ix in 0 until steps) {
                val d = turn * ca.direction((ix + 0.5) / steps * ca.width, (iy + 0.5) / steps * ca.height)
                if (cb.sees(d)) inside++
            }
            return inside
        }
        // The narrower shot goes first, because more of it is inside the other one.
        return shots.indices.flatMap { a -> (a + 1 until shots.size).map { b ->
            if (shots[a].camera.width <= shots[b].camera.width) a to b else b to a
        } }.filter { (a, b) ->
            (leaders[a] && leaders[b] || (leaders[a] || leaders[b]) && spots[a] == spots[b]) && shared(a, b) >= MIN_SHARED
        }
    }

    private fun matchPair(a: Int, b: Int, state: State, round: Round, points: Int): List<Match> {
        val optics = state.optics
        val turn = state.rotations[b].inverse() * state.rotations[a]
        val base = state.rotations[b].inverse() * (centre(a, state) - centre(b, state))
        val fullA = camera(a, optics)
        val fullB = camera(b, optics)
        val shared = shots[a].features.filter { (x, y) -> fullB.sees(turn * fullA.direction(x, y)) }
        val step = max(1, shared.size / points)
        val found = shared.filterIndexed { i, _ -> i % step == 0 }.mapNotNull { (x, y) ->
            val expected = turn * fullA.direction(x, y)
            var place = search(a, b, optics, round.factor, turn, x, y, expected, nearest(expected, base, state.nearness), round.radius)
            if (place != null && round.factor < 4) {
                val near = fullB.direction(place.first, place.second)
                place = search(a, b, optics, 1, turn, x, y, near, near, REFINE)
            }
            place?.let { (bx, by) -> Match(a, b, x, y, bx, by) }
        }
        return keepConsistent(found, optics, turn, base, radians(round.toleranceDegrees))
    }

    /** Where a point would be if it were as near as [nearness] says, but still in front of the camera. */
    private fun nearest(far: Vec3, base: Vec3, nearness: Double): Vec3 {
        val drop = -base.z * nearness
        return far + base * (nearness * if (drop > far.z / 2) far.z / 2 / drop else 1.0)
    }

    /**
     * Looks for the patch around one point of A in B, within [radius] of the line that runs from where the
     * point would be if it were far away to where it would be if it were near.
     */
    private fun search(
        shotA: Int, shotB: Int, optics: Optics, factor: Int, turn: Rotation, fullX: Double, fullY: Double,
        far: Vec3, near: Vec3, radius: Int,
    ): Pair<Double, Double>? {
        val a = shots[shotA].level(factor)
        val b = shots[shotB].level(factor)
        val ca = camera(shotA, optics, factor)
        val cb = camera(shotB, optics, factor)
        val x = (fullX + 0.5) / factor - 0.5
        val y = (fullY + 0.5) / factor - 0.5
        val count = (2 * PATCH + 1) * (2 * PATCH + 1)
        val patch = FloatArray(count)
        val px = DoubleArray(count)
        val py = DoubleArray(count)
        var n = 0
        for (dy in -PATCH..PATCH) for (dx in -PATCH..PATCH) {
            val sx = x + dx
            val sy = y + dy
            if (sx < 0 || sy < 0 || sx > a.width - 1 || sy > a.height - 1) return null
            val d = turn * ca.direction(sx, sy)
            if (d.z < 0.1) return null
            patch[n] = a.sample(sx, sy)
            val reach = cb.reach(d)
            px[n] = d.x / d.z * reach + cb.centreX
            py[n] = d.y / d.z * reach + cb.centreY
            n++
        }
        if (far.z < 0.1 || contrast(patch) < MIN_CONTRAST) return null

        // The line, as steps from where the patch would be if it were far away.
        val centre = count / 2
        val startX = far.x / far.z * cb.reach(far) + cb.centreX - px[centre]
        val startY = far.y / far.z * cb.reach(far) + cb.centreY - py[centre]
        var lineX = near.x / near.z * cb.reach(near) + cb.centreX - px[centre] - startX
        var lineY = near.y / near.z * cb.reach(near) + cb.centreY - py[centre] - startY
        val tooLong = hypot(lineX, lineY) / (MAX_LINE / factor)
        if (tooLong > 1) {
            lineX /= tooLong
            lineY /= tooLong
        }
        val lineSquared = lineX * lineX + lineY * lineY
        val left = floor(startX + min(0.0, lineX)).toInt() - radius
        val right = ceil(startX + max(0.0, lineX)).toInt() + radius
        val top = floor(startY + min(0.0, lineY)).toInt() - radius
        val bottom = ceil(startY + max(0.0, lineY)).toInt() + radius
        val wide = right - left + 1
        val high = bottom - top + 1

        val scores = FloatArray(wide * high) { UNSEEN }
        val whole = Probe(b, patch, px, py, 1) ?: return null
        val rough = Probe(b, patch, px, py, 2)
        val minX = px.min()
        val minY = py.min()
        val maxX = px.max()
        val maxY = py.max()
        var best = -1
        for (oy in top..bottom) for (ox in left..right) {
            val along = if (lineSquared < 1e-9) 0.0
                else (((ox - startX) * lineX + (oy - startY) * lineY) / lineSquared).coerceIn(0.0, 1.0)
            if (max(abs(ox - startX - along * lineX), abs(oy - startY - along * lineY)) > radius + 0.5) continue
            if (minX + ox < 0 || minY + oy < 0 || maxX + ox >= b.width - 1 || maxY + oy >= b.height - 1) continue
            // A quarter of the patch is enough to rule out most places.
            val guess = rough?.score(ox, oy) ?: 1f
            val score = if (guess < ROUGH_SCORE) guess else whole.score(ox, oy)
            if (score == UNSEEN) continue
            val at = (oy - top) * wide + ox - left
            scores[at] = score
            if (best < 0 || score > scores[best]) best = at
        }
        if (best < 0 || scores[best] < MIN_SCORE) return null
        val bx = best % wide
        val by = best / wide
        // A best score on the border means the true position is probably outside the search area.
        if (bx == 0 || by == 0 || bx == wide - 1 || by == high - 1) return null
        if (intArrayOf(best - 1, best + 1, best - wide, best + wide).any { scores[it] == UNSEEN }) return null
        // Repeating detail such as fence bars has several equally good positions, which says nothing.
        for (i in scores.indices) {
            if (max(abs(i % wide - bx), abs(i / wide - by)) > 2 && scores[i] > scores[best] - MIN_LEAD) return null
        }
        fun toFull(v: Double) = (v + 0.5) * factor - 0.5
        return Pair(
            toFull(px[centre] + bx + left + peak(scores[best - 1], scores[best], scores[best + 1])),
            toFull(py[centre] + by + top + peak(scores[best - wide], scores[best], scores[best + wide])),
        )
    }

    /**
     * Compares a patch with [image] at whole-pixel steps from its expected points ([px], [py]). The place of each
     * point between pixels is the same at every step, so it is worked out once. Uses every [stride]th point.
     */
    private class Probe private constructor(
        private val image: GreyImage, private val patch: FloatArray, private val at: IntArray, private val shares: FloatArray,
    ) {
        /** From -1 to 1, where 1 is the same picture, or [UNSEEN] where the image is too plain to tell. */
        fun score(ox: Int, oy: Int): Float {
            val data = image.data
            val width = image.width
            val step = oy * width + ox
            var sum = 0.0
            var squares = 0.0
            var product = 0.0
            for (i in patch.indices) {
                val k = at[i] + step
                val value = data[k] * shares[4 * i] + data[k + 1] * shares[4 * i + 1] +
                    data[k + width] * shares[4 * i + 2] + data[k + width + 1] * shares[4 * i + 3]
                sum += value
                squares += value * value
                product += value * patch[i]
            }
            val energy = squares - sum * sum / patch.size
            return if (energy < patch.size * MIN_CONTRAST * MIN_CONTRAST) UNSEEN else (product / sqrt(energy)).toFloat()
        }

        companion object {
            operator fun invoke(image: GreyImage, patch: FloatArray, px: DoubleArray, py: DoubleArray, stride: Int): Probe? {
                val side = 2 * PATCH + 1
                val used = patch.indices.filter { it % side % stride == 0 && it / side % stride == 0 }
                val values = FloatArray(used.size) { patch[used[it]] }
                if (!normalise(values)) return null
                val at = IntArray(used.size)
                val shares = FloatArray(4 * used.size)
                for ((n, i) in used.withIndex()) {
                    val x = floor(px[i]).toInt()
                    val y = floor(py[i]).toInt()
                    val fx = (px[i] - x).toFloat()
                    val fy = (py[i] - y).toFloat()
                    at[n] = y * image.width + x
                    shares[4 * n] = (1 - fx) * (1 - fy)
                    shares[4 * n + 1] = fx * (1 - fy)
                    shares[4 * n + 2] = (1 - fx) * fy
                    shares[4 * n + 3] = fx * fy
                }
                return Probe(image, values, at, shares)
            }
        }
    }

    /** Where the top of a curve through three neighbouring scores lies, between -0.5 and 0.5. */
    private fun peak(before: Float, at: Float, after: Float): Double {
        val bend = before - 2 * at + after
        return if (bend >= -1e-9f) 0.0 else ((before - after) / (2 * bend)).toDouble().coerceIn(-0.5, 0.5)
    }

    /** Keeps the largest group of matches that one turn of the camera explains, with each point at its own distance. */
    private fun keepConsistent(
        matches: List<Match>, optics: Optics, turn: Rotation, base: Vec3, tolerance: Double,
    ): List<Match> {
        if (matches.size < MIN_MATCHES) return emptyList()
        val from = matches.map { turn * camera(it.a, optics).direction(it.ax, it.ay) }
        val to = matches.map { camera(it.b, optics).direction(it.bx, it.by) }
        val random = Random(1)
        fun fits(correction: Rotation) = matches.indices.filter { Difference(correction * from[it], to[it], base).miss < tolerance }
        var best = fits(Rotation.IDENTITY)
        repeat(TRIES) { attempt ->
            val i = random.nextInt(matches.size)
            val j = random.nextInt(matches.size)
            if (from[i].angleTo(from[j]) < 0.05 || to[i].angleTo(to[j]) < 0.05) return@repeat
            // The two points may be far away, or near and about equally distant.
            val nearness = if (attempt % 2 == 0) 0.0 else random.nextDouble() * MAX_NEARNESS
            val correction = Rotation.between(
                (from[i] + base * nearness).unit(), (from[j] + base * nearness).unit(), to[i], to[j],
            )
            if (correction.toVector().length > MAX_CORRECTION) return@repeat
            val fits = fits(correction)
            if (fits.size > best.size) best = fits
        }
        return if (best.size >= MIN_MATCHES && best.size >= matches.size * 0.3) best.map(matches::get) else emptyList()
    }

    /** Moves all shots together to the position that fits every match and the motion sensor best. */
    private fun solve(start: State, matches: List<Match>): State {
        val rotations = start.rotations.toMutableList()
        val optics = Optics(start.optics.scales.copyOf(), start.optics.bends.copyOf())
        val shifts = start.shifts.toMutableList()
        val mounts = start.mounts.toMutableList()
        val state = State(rotations, optics, shifts, mounts, start.nearness)
        val firstScale = 3 * shots.size
        val firstBend = firstScale + lenses.size
        val firstMount = firstBend + lenses.size
        val firstShift = firstMount + 3 * lenses.size
        repeat(ITERATIONS) {
            val system = LeastSquares(firstShift + 3 * momentNumbers.size)
            for (m in matches) {
                val seen = compare(m, state)
                val size = seen.miss / MATCH_SIGMA
                val weight = (if (size > 2) 2 / size else 1.0) / (MATCH_SIGMA * MATCH_SIGMA)
                // Not knowing the distance of the point leaves little to learn from a shift along its line.
                val spread = seen.freedom * start.nearness
                val weightAlong = 1 / (1 / weight + spread * spread)
                val sa = lensSlopes(m.a, m.ax, m.ay, rotations, optics)
                val sb = lensSlopes(m.b, m.bx, m.by, rotations, optics)
                val la = lensOf(m.a)
                val lb = lensOf(m.b)
                val sameMoment = momentOf[m.a] == momentOf[m.b]
                fun row(axis: Vec3, error: Double, rowWeight: Double) {
                    // A small turn t moves a direction p by t cross p.
                    val swing = if (sameMoment) 0.0 else seen.nearness
                    val ta = (seen.pa + rotations[m.a] * FORWARD * swing) cross axis
                    val tb = (seen.pb + rotations[m.b] * FORWARD * swing) cross axis
                    val unknowns = intArrayOf(
                        3 * m.a, 3 * m.a + 1, 3 * m.a + 2, 3 * m.b, 3 * m.b + 1, 3 * m.b + 2,
                        firstScale + la, firstScale + lb, firstBend + la, firstBend + lb,
                    )
                    val slopes = doubleArrayOf(
                        ta.x, ta.y, ta.z, -tb.x, -tb.y, -tb.z,
                        sa.first dot axis, -(sb.first dot axis), sa.second dot axis, -(sb.second dot axis),
                    )
                    if (sameMoment) return system.add(unknowns, slopes, -error, rowWeight)
                    val a = firstShift + 3 * momentOf[m.a]
                    val b = firstShift + 3 * momentOf[m.b]
                    val k = axis * swing
                    system.add(
                        unknowns + intArrayOf(a, a + 1, a + 2, b, b + 1, b + 2),
                        slopes + doubleArrayOf(k.x, k.y, k.z, -k.x, -k.y, -k.z), -error, rowWeight,
                    )
                }
                row(seen.across, seen.errorAcross, weight)
                row(seen.along, seen.errorAlong, weightAlong)
            }
            fun hold(first: Int, value: Vec3, sigma: Double) {
                val weight = 1 / (sigma * sigma)
                system.add(intArrayOf(first), ONE, -value.x, weight)
                system.add(intArrayOf(first + 1), ONE, -value.y, weight)
                system.add(intArrayOf(first + 2), ONE, -value.z, weight)
            }
            for (i in shots.indices) hold(3 * i, (rotations[i] * sensed[i].inverse()).toVector(), SENSOR_SIGMA)
            for ((a, b) in partners) {
                val change = lensMount(b, mounts) - lensMount(a, mounts)
                val error = rotations[a] * ((rotations[a].inverse() * rotations[b]).toVector() - change)
                val weight = 1 / (MOUNT_SIGMA * MOUNT_SIGMA)
                val columns = listOf(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 1.0)).map { rotations[a] * it }
                val ma = firstMount + 3 * lensOf(a)
                val mb = firstMount + 3 * lensOf(b)
                fun row(axis: Int, pick: (Vec3) -> Double) = system.add(
                    intArrayOf(3 * a + axis, 3 * b + axis, ma, ma + 1, ma + 2, mb, mb + 1, mb + 2),
                    doubleArrayOf(
                        -1.0, 1.0, pick(columns[0]), pick(columns[1]), pick(columns[2]),
                        -pick(columns[0]), -pick(columns[1]), -pick(columns[2]),
                    ),
                    -pick(error), weight,
                )
                row(0) { it.x }
                row(1) { it.y }
                row(2) { it.z }
            }
            for (l in lenses.indices) {
                system.add(intArrayOf(firstScale + l), ONE, -ln(optics.scales[l]), 1 / (FOCAL_SIGMA * FOCAL_SIGMA))
                system.add(intArrayOf(firstBend + l), ONE, -optics.bends[l], 1 / (BEND_SIGMA * BEND_SIGMA))
                hold(firstMount + 3 * l, mounts[l], MOUNT_RANGE)
            }
            for (i in shifts.indices) hold(firstShift + 3 * i, shifts[i], SHIFT_SIGMA)
            val step = system.solve()
            fun stepAt(i: Int) = Vec3(step[i], step[i + 1], step[i + 2])
            for (i in shots.indices) rotations[i] = Rotation.around(stepAt(3 * i)) * rotations[i]
            for (l in lenses.indices) {
                optics.scales[l] *= exp(step[firstScale + l])
                optics.bends[l] = (optics.bends[l] + step[firstBend + l]).coerceIn(-MAX_BEND, MAX_BEND)
                mounts[l] = mounts[l] + stepAt(firstMount + 3 * l)
            }
            for (i in shifts.indices) shifts[i] = shifts[i] + stepAt(firstShift + 3 * i)
        }
        return state
    }

    private fun lensMount(shot: Int, mounts: List<Vec3>) = mounts[lensOf(shot)]

    /** How a point's direction moves as its lens's ln(focal length) grows, and as its bend grows. */
    private fun lensSlopes(shot: Int, x: Double, y: Double, rotations: List<Rotation>, optics: Optics): Pair<Vec3, Vec3> {
        val step = 1e-4
        val camera = camera(shot, optics)
        val now = camera.direction(x, y)
        val longer = camera.copy(focal = camera.focal * exp(step)).direction(x, y)
        val bent = camera.copy(bend = camera.bend + step).direction(x, y)
        return rotations[shot] * ((longer - now) * (1 / step)) to rotations[shot] * ((bent - now) * (1 / step))
    }

    private companion object {
        /** The typical difference from the average. */
        fun contrast(values: FloatArray): Float {
            val mean = values.average()
            return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size).toFloat()
        }

        /** Leaves only the pattern, whatever its brightness and contrast. False if there is no pattern. */
        fun normalise(values: FloatArray): Boolean {
            val mean = values.average().toFloat()
            val scale = contrast(values) * sqrt(values.size.toFloat())
            if (scale < 1e-3f) return false
            for (i in values.indices) values[i] = (values[i] - mean) / scale
            return true
        }

        val ONE = doubleArrayOf(1.0)
        val ROUNDS = listOf(
            // Twice, because the focal length can start several percent off, which hides many matches.
            Round(factor = 4, radius = 7, toleranceDegrees = 1.2),
            Round(factor = 4, radius = 5, toleranceDegrees = 0.8),
            Round(factor = 2, radius = 4, toleranceDegrees = 0.4),
            Round(factor = 2, radius = 3, toleranceDegrees = 0.25),
        )
        val ZERO = Vec3(0.0, 0.0, 0.0)
        val FORWARD = Vec3(0.0, 0.0, 1.0)
        val LEFT = Vec3(0.36, -0.48, 0.8)
        const val UNSEEN = -2f
        const val MAX_NEARNESS = 0.5
        const val MIN_NEARNESS = 0.005
        const val MAX_LINE = 160.0 // Pixels of the full small copy.
        const val REFINE = 3 // Pixels.
        val MAX_CORRECTION = radians(5.0)
        const val MAX_POINTS = 16_000
        const val MIN_SHARED = 5 // Of 49 test points.
        const val PATCH = 7
        const val ROUGH_SCORE = 0.6f
        const val MIN_SCORE = 0.8f
        const val MIN_LEAD = 0.04f
        const val MIN_CONTRAST = 1.5f
        const val MIN_MATCHES = 8
        const val TRIES = 200
        const val ITERATIONS = 8
        val MATCH_SIGMA = radians(0.3)
        val SENSOR_SIGMA = radians(1.0)
        val MOUNT_SIGMA = radians(0.2)
        val MOUNT_RANGE = radians(2.0)
        const val SHIFT_SIGMA = 0.1 // Arm's lengths.
        const val FOCAL_SIGMA = 0.1
        const val BEND_SIGMA = 0.03
        const val MAX_BEND = 0.12
    }
}
