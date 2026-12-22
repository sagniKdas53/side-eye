package io.github.sagnikdas53.sideeye.pano

import java.util.Random
import java.util.stream.Collectors
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** A small copy of a shot. All small copies share one scale, so patches from different lenses compare directly. */
internal class SmallShot(val lens: String, val grey: GreyImage, val camera: Camera) {
    val coarse = grey.shrink(COARSE)
    val coarseCamera = camera.scaledTo(coarse.width, coarse.height)
    val features = findFeatures(grey)

    companion object {
        const val COARSE = 4
        const val FOCAL = 320.0
        private const val CELL = 32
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
    val matches: List<Match>,
    val errorDegrees: Double,
)

/**
 * Corrects the phone's motion sensor readings, which can be a few degrees off, by lining up the
 * detail that neighbouring shots share. Also corrects each lens's focal length.
 */
internal class Aligner(
    private val shots: List<SmallShot>,
    private val sensed: List<Rotation>,
    /** Leaders are lined up with each other. Any other shot is lined up with the leaders of its own spot. */
    private val leaders: List<Boolean>,
    private val spots: List<Int>,
) {
    private val lenses = shots.map { it.lens }.distinct()

    private class Round(val coarse: Boolean, val radius: Int, val toleranceDegrees: Double)

    fun align(): Alignment {
        var rotations = sensed
        var scales = DoubleArray(lenses.size) { 1.0 }
        var matches = emptyList<Match>()
        for (round in ROUNDS) {
            val pairs = overlappingPairs(rotations)
            // An even spread of points is enough, and keeps the time in check when there are many pairs.
            val points = (MAX_POINTS / max(1, pairs.size)).coerceIn(80, 1000)
            matches = IntStream.range(0, pairs.size).parallel()
                .mapToObj { matchPair(pairs[it].first, pairs[it].second, rotations, scales, round, points) }
                .collect(Collectors.toList()).flatten()
            val solved = solve(rotations, scales, matches)
            rotations = solved.first
            scales = solved.second
        }
        val errors = matches.map { degrees(ray(it.a, it.ax, it.ay, rotations, scales).angleTo(ray(it.b, it.bx, it.by, rotations, scales))) }
        return Alignment(
            rotations, lenses.indices.associate { lenses[it] to scales[it] }, matches,
            if (errors.isEmpty()) 0.0 else errors.sorted()[errors.size / 2],
        )
    }

    private fun lensOf(shot: Int) = lenses.indexOf(shots[shot].lens)

    private fun camera(shot: Int, scales: DoubleArray, coarse: Boolean = false): Camera {
        val base = if (coarse) shots[shot].coarseCamera else shots[shot].camera
        return base.copy(focal = base.focal * scales[lensOf(shot)])
    }

    private fun ray(shot: Int, x: Double, y: Double, rotations: List<Rotation>, scales: DoubleArray) =
        rotations[shot] * camera(shot, scales).direction(x, y)

    private fun overlappingPairs(rotations: List<Rotation>): List<Pair<Int, Int>> {
        val steps = 7
        fun shared(a: Int, b: Int): Int {
            val ca = shots[a].camera
            val cb = shots[b].camera
            val turn = rotations[b].inverse() * rotations[a]
            var inside = 0
            for (iy in 0 until steps) for (ix in 0 until steps) {
                val d = turn * ca.direction((ix + 0.5) / steps * ca.width, (iy + 0.5) / steps * ca.height)
                if (d.z > 0.05 && abs(d.x / d.z * cb.focal) < cb.width / 2.0 && abs(d.y / d.z * cb.focal) < cb.height / 2.0) inside++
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

    private fun matchPair(
        a: Int, b: Int, rotations: List<Rotation>, scales: DoubleArray, round: Round, points: Int,
    ): List<Match> {
        val imageA = if (round.coarse) shots[a].coarse else shots[a].grey
        val imageB = if (round.coarse) shots[b].coarse else shots[b].grey
        val cameraA = camera(a, scales, round.coarse)
        val cameraB = camera(b, scales, round.coarse)
        val turn = rotations[b].inverse() * rotations[a]
        val factor = if (round.coarse) SmallShot.COARSE else 1
        fun toLevel(v: Double) = (v + 0.5) / factor - 0.5
        fun toFull(v: Double) = (v + 0.5) * factor - 0.5

        val shared = shots[a].features.filter { (x, y) ->
            val d = turn * camera(a, scales).direction(x, y)
            val full = camera(b, scales)
            d.z > 0.1 && abs(d.x / d.z * full.focal) < full.width / 2.0 && abs(d.y / d.z * full.focal) < full.height / 2.0
        }
        val step = max(1, shared.size / points)
        val found = shared.filterIndexed { i, _ -> i % step == 0 }.mapNotNull { (x, y) ->
            search(imageA, cameraA, imageB, cameraB, turn, toLevel(x), toLevel(y), round.radius)
                ?.let { (bx, by) -> Match(a, b, x, y, toFull(bx), toFull(by)) }
        }
        return keepConsistent(found, scales, radians(round.toleranceDegrees))
    }

    /** Looks for the patch around one point of A near where the current rotations expect it in B. */
    private fun search(
        a: GreyImage, ca: Camera, b: GreyImage, cb: Camera, turn: Rotation, x: Double, y: Double, radius: Int,
    ): Pair<Double, Double>? {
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
            px[n] = d.x / d.z * cb.focal + cb.centreX
            py[n] = d.y / d.z * cb.focal + cb.centreY
            n++
        }
        if (!normalise(patch)) return null

        val side = 2 * radius + 1
        val scores = FloatArray(side * side) { -1f }
        val other = FloatArray(count)
        var best = -1
        for (oy in -radius..radius) for (ox in -radius..radius) {
            var inside = true
            for (i in 0 until count) {
                val qx = px[i] + ox
                val qy = py[i] + oy
                if (qx < 0 || qy < 0 || qx > b.width - 1 || qy > b.height - 1) {
                    inside = false
                    break
                }
                other[i] = b.sample(qx, qy)
            }
            if (!inside || !normalise(other)) continue
            var score = 0f
            for (i in 0 until count) score += patch[i] * other[i]
            val at = (oy + radius) * side + ox + radius
            scores[at] = score
            if (best < 0 || score > scores[best]) best = at
        }
        if (best < 0 || scores[best] < MIN_SCORE) return null
        val bx = best % side
        val by = best / side
        // A best score on the border means the true position is probably outside the search area.
        if (bx == 0 || by == 0 || bx == side - 1 || by == side - 1) return null
        // Repeating detail such as fence bars has several equally good positions, which says nothing.
        for (i in scores.indices) {
            if (max(abs(i % side - bx), abs(i / side - by)) > 2 && scores[i] > scores[best] - MIN_LEAD) return null
        }
        val centre = count / 2
        return Pair(
            px[centre] + bx - radius + peak(scores[best - 1], scores[best], scores[best + 1]),
            py[centre] + by - radius + peak(scores[best - side], scores[best], scores[best + side]),
        )
    }

    /** Where the top of a curve through three neighbouring scores lies, between -0.5 and 0.5. */
    private fun peak(before: Float, at: Float, after: Float): Double {
        val bend = before - 2 * at + after
        return if (bend >= -1e-9f) 0.0 else ((before - after) / (2 * bend)).toDouble().coerceIn(-0.5, 0.5)
    }

    private fun normalise(values: FloatArray): Boolean {
        val mean = values.average().toFloat()
        var energy = 0f
        for (i in values.indices) {
            values[i] -= mean
            energy += values[i] * values[i]
        }
        if (energy < values.size * MIN_CONTRAST * MIN_CONTRAST) return false
        val scale = 1 / sqrt(energy)
        for (i in values.indices) values[i] *= scale
        return true
    }

    /** Keeps the largest group of matches that one single turn of the camera explains. */
    private fun keepConsistent(matches: List<Match>, scales: DoubleArray, tolerance: Double): List<Match> {
        if (matches.size < MIN_MATCHES) return emptyList()
        val from = matches.map { camera(it.a, scales).direction(it.ax, it.ay) }
        val to = matches.map { camera(it.b, scales).direction(it.bx, it.by) }
        val random = Random(1)
        var best = emptyList<Int>()
        repeat(TRIES) {
            val i = random.nextInt(matches.size)
            val j = random.nextInt(matches.size)
            if (from[i].angleTo(from[j]) < 0.05 || to[i].angleTo(to[j]) < 0.05) return@repeat
            val turn = Rotation.between(from[i], from[j], to[i], to[j])
            val fits = matches.indices.filter { (turn * from[it]).angleTo(to[it]) < tolerance }
            if (fits.size > best.size) best = fits
        }
        return if (best.size >= MIN_MATCHES && best.size >= matches.size * 0.3) best.map(matches::get) else emptyList()
    }

    /** Moves all shots together to the position that fits every match and the motion sensor best. */
    private fun solve(
        start: List<Rotation>, startScales: DoubleArray, matches: List<Match>,
    ): Pair<List<Rotation>, DoubleArray> {
        val rotations = start.toMutableList()
        val scales = startScales.copyOf()
        val firstScale = 3 * shots.size
        repeat(ITERATIONS) {
            val system = LeastSquares(firstScale + lenses.size)
            for (m in matches) {
                val pa = ray(m.a, m.ax, m.ay, rotations, scales)
                val pb = ray(m.b, m.bx, m.by, rotations, scales)
                val error = pa - pb
                val size = error.length / MATCH_SIGMA
                val weight = (if (size > 2) 2 / size else 1.0) / (MATCH_SIGMA * MATCH_SIGMA)
                val la = lensOf(m.a)
                val lb = lensOf(m.b)
                val ga = focalSlope(m.a, m.ax, m.ay, rotations, scales)
                val gb = focalSlope(m.b, m.bx, m.by, rotations, scales)
                val a = 3 * m.a
                val b = 3 * m.b
                // A small turn t moves a direction p by t cross p.
                fun row(unknowns: IntArray, va: DoubleArray, vb: DoubleArray, fa: Double, fb: Double, e: Double) =
                    system.add(
                        unknowns + intArrayOf(firstScale + la, firstScale + lb),
                        doubleArrayOf(va[0], va[1], -vb[0], -vb[1], fa, -fb), -e, weight,
                    )
                row(intArrayOf(a + 1, a + 2, b + 1, b + 2), doubleArrayOf(pa.z, -pa.y), doubleArrayOf(pb.z, -pb.y), ga.x, gb.x, error.x)
                row(intArrayOf(a, a + 2, b, b + 2), doubleArrayOf(-pa.z, pa.x), doubleArrayOf(-pb.z, pb.x), ga.y, gb.y, error.y)
                row(intArrayOf(a, a + 1, b, b + 1), doubleArrayOf(pa.y, -pa.x), doubleArrayOf(pb.y, -pb.x), ga.z, gb.z, error.z)
            }
            for (i in shots.indices) {
                val drift = (rotations[i] * sensed[i].inverse()).toVector()
                val weight = 1 / (SENSOR_SIGMA * SENSOR_SIGMA)
                system.add(intArrayOf(3 * i), ONE, -drift.x, weight)
                system.add(intArrayOf(3 * i + 1), ONE, -drift.y, weight)
                system.add(intArrayOf(3 * i + 2), ONE, -drift.z, weight)
            }
            for (l in lenses.indices) {
                system.add(intArrayOf(firstScale + l), ONE, -ln(scales[l]), 1 / (FOCAL_SIGMA * FOCAL_SIGMA))
            }
            val step = system.solve()
            for (i in shots.indices) {
                rotations[i] = Rotation.around(Vec3(step[3 * i], step[3 * i + 1], step[3 * i + 2])) * rotations[i]
            }
            for (l in lenses.indices) scales[l] *= exp(step[firstScale + l])
        }
        return rotations to scales
    }

    /** How a point's direction moves as its lens's focal length grows, per unit of ln(focal). */
    private fun focalSlope(shot: Int, x: Double, y: Double, rotations: List<Rotation>, scales: DoubleArray): Vec3 {
        val step = 1e-4
        val camera = camera(shot, scales)
        val longer = camera.copy(focal = camera.focal * exp(step)).direction(x, y)
        return rotations[shot] * ((longer - camera.direction(x, y)) * (1 / step))
    }

    private companion object {
        val ONE = doubleArrayOf(1.0)
        val ROUNDS = listOf(
            Round(coarse = true, radius = 7, toleranceDegrees = 1.2),
            Round(coarse = false, radius = 5, toleranceDegrees = 0.4),
            Round(coarse = false, radius = 3, toleranceDegrees = 0.2),
        )
        const val MAX_POINTS = 20_000
        const val MIN_SHARED = 5 // Of 49 test points.
        const val PATCH = 7
        const val MIN_SCORE = 0.8f
        const val MIN_LEAD = 0.04f
        const val MIN_CONTRAST = 1.5f
        const val MIN_MATCHES = 8
        const val TRIES = 200
        const val ITERATIONS = 8
        val MATCH_SIGMA = radians(0.1)
        val SENSOR_SIGMA = radians(2.0)
        const val FOCAL_SIGMA = 0.03
    }
}
