package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * One picture for the panorama. [load] is called twice, and only one picture is held at a time,
 * because a phone cannot keep a whole sphere of full-size pictures in memory.
 */
class Shot(
    /** Shots with the same name share one focal length correction. */
    val lens: String,
    val camera: Camera,
    /** Where the motion sensor says the camera pointed. */
    val rotation: Rotation,
    /** Shots taken at the same time share a number. It tells apart people who moved from two lenses agreeing. */
    val moment: Int,
    /** Shots taken while pointing at the same target share a number. */
    val spot: Int,
    val load: () -> RgbImage,
)

/** The part of the full sphere that a panorama covers. A full sphere is [fullWidth] by half of that. */
data class PanoramaArea(val fullWidth: Int, val left: Int, val top: Int, val width: Int, val height: Int) {
    val fullHeight: Int get() = fullWidth / 2

    fun direction(x: Double, y: Double) = Vec3.of(
        (left + x + 0.5) / fullWidth * 2 * PI - PI,
        PI / 2 - (top + y + 0.5) / fullHeight * PI,
    )
}

/** Receives finished pixels. Calls arrive from several threads, but never for the same pixel twice. */
fun interface PanoramaSink {
    fun write(x: Int, y: Int, pixels: IntArray, count: Int)
}

/** The worked-out position of every shot, ready to be drawn at any size. */
class Panorama internal constructor(
    private val shots: List<Shot>,
    private val low: List<Planes>,
    /** The same small pictures as [low], but sharp enough to show a person. */
    sharp: List<Planes>,
    val rotations: List<Rotation>,
    val cameras: List<Camera>,
    /** For each shot, how much to brighten red, green and blue. */
    private val gains: List<FloatArray>,
    /** For each shot, how fast red, green and blue get darker towards the corners of its lens. */
    private val falloffs: List<FloatArray>,
    /** Shots that were lined up with a neighbour. The others rely on the motion sensor alone. */
    private val matched: Set<Int>,
    val matchCount: Int,
    /** The typical distance between the two sightings of one point, after alignment. */
    val errorDegrees: Double,
) {
    private val movement = Movement.find(
        shots.map { it.moment },
        // A shot that could not be lined up shows everything slightly off, which is not movement.
        edge = { i, d -> if (i in matched) edgeDistance(i, d) else -1.0 },
        colour = { i, d -> FloatArray(3) { smallColour(sharp, i, it, d) } },
    )

    /**
     * Directions where the shots disagree and no majority settles it, usually because someone moved.
     * Another shot in each of these directions can settle it.
     */
    val unsettled: List<Target> get() = movement.unsettled

    /** How many shots were lined up with a neighbour. */
    val matchedShots: Int get() = matched.size

    /** The widest size at which the sharpest lens still adds detail. */
    val naturalWidth: Int get() = (2 * PI * cameras.maxOf { it.focal }).roundToInt() / 16 * 16

    /** The smallest area that holds every shot, on a sphere of the given width. */
    fun area(fullWidth: Int): PanoramaArea {
        require(fullWidth >= 256 && fullWidth % 16 == 0) { "Width must be a multiple of 16, and at least 256" }
        val columns = BooleanArray(LOOK)
        var top = LOOK / 2
        var bottom = -1
        for (row in 0 until LOOK / 2) for (column in 0 until LOOK) {
            val d = PanoramaArea(LOOK, 0, 0, LOOK, LOOK / 2).direction(column.toDouble(), row.toDouble())
            if (shots.indices.any { edgeDistance(it, d) > 0 }) {
                columns[column] = true
                top = minOf(top, row)
                bottom = maxOf(bottom, row)
            }
        }
        check(bottom >= 0) { "No shot covers any part of the sphere" }
        // Start after the widest gap, so a view that crosses the back of the sphere stays in one piece.
        var gapStart = 0
        var gapLength = 0
        var run = 0
        for (i in 0 until 2 * LOOK) {
            run = if (columns[i % LOOK]) 0 else run + 1
            if (run > gapLength) {
                gapLength = run
                gapStart = i - run + 1
            }
        }
        val scale = fullWidth.toDouble() / LOOK
        val first = if (gapLength == 0) 0 else (gapStart + gapLength) % LOOK
        val left = floor(first * scale).toInt()
        val y0 = floor(top * scale).toInt()
        return PanoramaArea(
            fullWidth, left, y0,
            width = ceil((LOOK - gapLength) * scale).toInt().coerceAtMost(fullWidth),
            height = ceil((bottom + 1) * scale).toInt().coerceAtMost(fullWidth / 2) - y0,
        )
    }

    /**
     * Draws the panorama. Fine detail comes from the one best shot for each pixel, so moving things
     * do not leave ghosts. Broad colour is averaged over all shots, so no edges show between them.
     */
    fun render(area: PanoramaArea, onProgress: (Float) -> Unit = {}, sink: PanoramaSink) {
        val lowWidth = area.width / LOW_STEP + 2
        val lowHeight = area.height / LOW_STEP + 2
        val average = Array(3) { FloatArray(lowWidth * lowHeight) }
        val owner = IntArray(lowWidth * lowHeight)
        parallel(lowHeight) { ly ->
            val sum = FloatArray(3)
            for (lx in 0 until lowWidth) {
                val d = area.direction(lx * LOW_STEP.toDouble(), ly * LOW_STEP.toDouble())
                val at = ly * lowWidth + lx
                var total = 0f
                sum.fill(0f)
                for (i in shots.indices) {
                    val edge = edgeDistance(i, d)
                    if (edge <= -LOW_REACH) continue
                    // Shots reach a little past their edge here, because full-size pixels look between these points.
                    val weight = (if (edge > 0) (edge * edge).toFloat() + 1e-4f else 1e-6f) *
                        (if (movement.covers(i, d)) 1e-4f else 1f)
                    for (c in 0..2) sum[c] += weight * smallColour(low, i, c, d)
                    total += weight
                }
                if (total > 0) for (c in 0..2) average[c][at] = sum[c] / total
                owner[at] = bestShot(d)
            }
        }

        val cells = cellOwners(area, owner, lowWidth)
        val owners = cells.flatMapTo(HashSet()) { row -> row.flatMapTo(HashSet()) { it.asIterable() } }.filter { it >= 0 }
        for ((done, i) in owners.withIndex()) {
            val image = shots[i].load()
            check(image.width == shots[i].camera.width && image.height == shots[i].camera.height) {
                "Shot $i changed size since it was aligned"
            }
            parallel(area.height) { y -> renderRow(i, image, area, y, cells[y / LOW_STEP], average, lowWidth, sink) }
            onProgress((done + 1f) / owners.size)
        }
    }

    private fun renderRow(
        i: Int, image: RgbImage, area: PanoramaArea, y: Int, cells: Array<IntArray>,
        average: Array<FloatArray>, lowWidth: Int, sink: PanoramaSink,
    ) {
        val pitch = PI / 2 - (area.top + y + 0.5) / area.fullHeight * PI
        val cosPitch = cos(pitch)
        val sinPitch = sin(pitch)
        val inverse = rotations[i].inverse()
        val camera = cameras[i]
        val ly = y / LOW_STEP
        val fy = (y % LOW_STEP) / LOW_STEP.toFloat()
        val run = IntArray(area.width)
        var length = 0
        var end = 0 // Where the current run stops.
        for (lx in cells.indices) {
            val candidates = cells[lx]
            if (i !in candidates) continue
            for (x in lx * LOW_STEP until minOf((lx + 1) * LOW_STEP, area.width)) {
                val yaw = (area.left + x + 0.5) / area.fullWidth * 2 * PI - PI
                val d = Vec3(cosPitch * sin(yaw), cosPitch * cos(yaw), sinPitch)
                // A cell inside one shot at every corner may bulge out of it by a hair, which the edge pixels cover.
                if (candidates.size > 1 && bestShot(d, candidates) != i) continue
                if (x != end && length > 0) {
                    sink.write(end - length, y, run, length)
                    length = 0
                }
                val v = inverse * d
                val reach = camera.reach(v)
                val px = v.x / v.z * reach + camera.centreX
                val py = v.y / v.z * reach + camera.centreY
                run[length++] = colour(i, image, px, py, v, average, lowWidth, lx, ly, (x % LOW_STEP) / LOW_STEP.toFloat(), fy)
                end = x + 1
            }
        }
        if (length > 0) sink.write(end - length, y, run, length)
    }

    private fun colour(
        i: Int, image: RgbImage, px: Double, py: Double, v: Vec3,
        average: Array<FloatArray>, lowWidth: Int, lx: Int, ly: Int, fx: Float, fy: Float,
    ): Int {
        val cx = px.coerceIn(0.0, image.width - 1.0)
        val cy = py.coerceIn(0.0, image.height - 1.0)
        val x0 = minOf(cx.toInt(), image.width - 2)
        val y0 = minOf(cy.toInt(), image.height - 2)
        val gx = (cx - x0).toFloat()
        val gy = (cy - y0).toFloat()
        val at = y0 * image.width + x0
        val p00 = image.pixels[at]
        val p10 = image.pixels[at + 1]
        val p01 = image.pixels[at + image.width]
        val p11 = image.pixels[at + image.width + 1]
        val lowCamera = low[i]
        val lowFocal = cameras[i].reach(v) * lowCamera.width / cameras[i].width
        val sx = v.x / v.z * lowFocal + (lowCamera.width - 1) / 2.0
        val sy = v.y / v.z * lowFocal + (lowCamera.height - 1) / 2.0
        val corner = ly * lowWidth + lx
        var out = 255
        for (c in 0..2) {
            val shift = 16 - 8 * c
            val top = (p00 shr shift and 255) * (1 - gx) + (p10 shr shift and 255) * gx
            val bottom = (p01 shr shift and 255) * (1 - gx) + (p11 shr shift and 255) * gx
            val detail = top * (1 - gy) + bottom * gy - lowCamera.sample(c, sx, sy)
            val a = average[c]
            val broad = (a[corner] * (1 - fx) + a[corner + 1] * fx) * (1 - fy) +
                (a[corner + lowWidth] * (1 - fx) + a[corner + lowWidth + 1] * fx) * fy
            out = out shl 8 or (broad + detail * gains[i][c]).roundToInt().coerceIn(0, 255)
        }
        return out
    }

    private fun smallColour(from: List<Planes>, i: Int, channel: Int, d: Vec3): Float {
        val v = rotations[i].inverse() * d
        val small = from[i]
        val focal = cameras[i].reach(v) * small.width / cameras[i].width
        val light = gains[i][channel] * exp(falloffs[i][channel] * cornerLoss(v)).toFloat()
        return light * small.sample(
            channel, v.x / v.z * focal + (small.width - 1) / 2.0, v.y / v.z * focal + (small.height - 1) / 2.0,
        )
    }

    /** How far inside the shot a direction is: 1 in the centre, 0 on the edge, negative outside. */
    private fun edgeDistance(i: Int, d: Vec3): Double {
        val v = rotations[i].inverse() * d
        if (v.z < 0.05) return -1.0
        val camera = cameras[i]
        val reach = camera.reach(v)
        return 1 - maxOf(abs(v.x / v.z * reach) / (camera.width / 2.0), abs(v.y / v.z * reach) / (camera.height / 2.0))
    }

    private fun bestShot(d: Vec3, candidates: IntArray? = null): Int {
        var best = -1
        var bestScore = Double.NEGATIVE_INFINITY
        val longest = cameras.maxOf { it.focal * SHARPER }
        for (n in 0 until (candidates?.size ?: shots.size)) {
            val i = candidates?.get(n) ?: n
            if (i < 0) continue
            val edge = edgeDistance(i, d)
            if (edge <= 0) continue
            // The 1x lens has more detail, so it wins wherever it reaches.
            // A shot that could not be lined up is used only where no other shot reaches.
            val score = edge + (if (cameras[i].focal > longest && edge > 0.02) 1 else 0) + (if (i in matched) 2 else 0) -
                (if (movement.covers(i, d)) 4 else 0)
            if (score > bestScore) {
                bestScore = score
                best = i
            }
        }
        return best
    }

    /**
     * Which shots may own pixels in each cell: those that own its corners, and any that own a sliver
     * between the corners where none of the corner shots reach.
     */
    private fun cellOwners(area: PanoramaArea, owner: IntArray, lowWidth: Int): Array<Array<IntArray>> {
        val single = Array(shots.size + 1) { intArrayOf(it - 1) }
        val rows = Array((area.height + LOW_STEP - 1) / LOW_STEP) { emptyArray<IntArray>() }
        parallel(rows.size) { ly ->
            rows[ly] = Array((area.width + LOW_STEP - 1) / LOW_STEP) { lx ->
                val corners = cornerOwners(owner, lowWidth, lx, ly)
                if (corners.size == 1) return@Array single[corners[0] + 1]
                val extra = mutableSetOf<Int>()
                for (y in ly * LOW_STEP until minOf((ly + 1) * LOW_STEP, area.height)) {
                    for (x in lx * LOW_STEP until minOf((lx + 1) * LOW_STEP, area.width)) {
                        val d = area.direction(x.toDouble(), y.toDouble())
                        if (corners.none { it >= 0 && edgeDistance(it, d) > 0 }) extra += bestShot(d)
                    }
                }
                corners + extra.filter { it >= 0 && it !in corners }
            }
        }
        return rows
    }

    private fun cornerOwners(owner: IntArray, lowWidth: Int, lx: Int, ly: Int): IntArray {
        val at = ly * lowWidth + lx
        val a = owner[at]
        val b = owner[at + 1]
        val c = owner[at + lowWidth]
        val d = owner[at + lowWidth + 1]
        return if (a == b && b == c && c == d) intArrayOf(a) else intArrayOf(a, b, c, d).distinct().toIntArray()
    }

    private companion object {
        const val LOOK = 720
        const val LOW_STEP = 8
        const val LOW_REACH = 0.1
        const val SHARPER = 0.95
    }
}

/** Works out how the shots fit together. */
object Stitcher {
    private const val LOW_FOCAL = 120.0
    private const val LOW_BLUR = 2.0
    private const val SHARP_BLUR = 0.8
    private const val GAIN_SIGMA = 0.3

    fun align(shots: List<Shot>, onProgress: (Float) -> Unit = {}): Panorama {
        require(shots.isNotEmpty()) { "A panorama needs at least one shot" }
        val small = ArrayList<SmallShot>(shots.size)
        val low = ArrayList<Planes>(shots.size)
        val sharp = ArrayList<Planes>(shots.size)
        for ((i, shot) in shots.withIndex()) {
            val image = shot.load()
            check(image.width == shot.camera.width && image.height == shot.camera.height) {
                "Shot $i is ${image.width}x${image.height}, but its camera says ${shot.camera.width}x${shot.camera.height}"
            }
            small += SmallShot(shot.lens, shrink(image, shot.camera, SmallShot.FOCAL).grey(), smallCamera(shot.camera, SmallShot.FOCAL))
            val soft = shrink(image, shot.camera, LOW_FOCAL)
            low += soft.blurred(LOW_BLUR)
            sharp += soft.blurred(SHARP_BLUR)
            onProgress((i + 1f) / shots.size)
        }
        val alignment = Aligner(small, shots.map { it.rotation }, leaders(shots), shots.map { it.spot }).align()
        val cameras = shots.map {
            it.camera.copy(focal = it.camera.focal * alignment.focalScales.getValue(it.lens), bend = alignment.bends.getValue(it.lens))
        }
        val light = evenLight(shots.map { it.lens }, low, cameras, alignment.rotations)
        return Panorama(
            shots, low, sharp, alignment.rotations, cameras, light.gains, light.falloffs,
            alignment.matches.flatMap { listOf(it.a, it.b) }.toSet(), alignment.matches.size, alignment.errorDegrees,
        )
    }

    /** The first moment of every spot. Later moments only need lining up with their own first one. */
    private fun leaders(shots: List<Shot>): List<Boolean> {
        val first = shots.groupBy { it.spot }.mapValues { (_, same) -> same.minOf { it.moment } }
        return shots.map { it.moment == first[it.spot] }
    }

    private fun smallCamera(camera: Camera, focal: Double): Camera {
        val scale = minOf(1.0, focal / camera.focal)
        return camera.scaledTo((camera.width * scale).roundToInt(), (camera.height * scale).roundToInt())
    }

    private fun shrink(image: RgbImage, camera: Camera, focal: Double): Planes {
        val target = smallCamera(camera, focal)
        return Planes.shrink(image, target.width, target.height)
    }

    /**
     * Evens out brightness and colour, which the phone sets separately for every shot. It compares
     * broad colour wherever shots overlap, so it also works for clear sky, where nothing can be matched.
     * It also corrects lenses that are darker in the corners, which would otherwise look like movement.
     */
    private fun evenLight(
        lensOf: List<String>, low: List<Planes>, cameras: List<Camera>, rotations: List<Rotation>,
    ): Light {
        val lenses = lensOf.distinct()
        val falloffAt = lensOf.map { low.size + lenses.indexOf(it) }
        val systems = List(3) { LeastSquares(low.size + lenses.size) }
        val inverses = rotations.map { it.inverse() }
        for (n in 0 until GAIN_POINTS) {
            // A spiral from pole to pole spreads the points evenly over the sphere.
            val d = Vec3.of(n * GOLDEN_ANGLE % (2 * PI), asin(1 - (2 * n + 1.0) / GAIN_POINTS))
            val seen = low.indices.mapNotNull { i ->
                val v = inverses[i] * d
                if (v.z < 0.05) return@mapNotNull null
                val focal = cameras[i].reach(v) * low[i].width / cameras[i].width
                val x = v.x / v.z * focal
                val y = v.y / v.z * focal
                if (abs(x) > low[i].width * 0.47 || abs(y) > low[i].height * 0.47) null
                else Seen(i, cornerLoss(v), FloatArray(3) { c ->
                    low[i].sample(c, x + (low[i].width - 1) / 2.0, y + (low[i].height - 1) / 2.0)
                })
            }
            for (p in seen.indices) for (q in 0 until p) for (c in 0..2) {
                val a = seen[p].colour[c]
                val b = seen[q].colour[c]
                // Pixels near black or white have lost their true brightness.
                if (a !in 10f..240f || b !in 10f..240f) continue
                val target = ln(b / a).toDouble()
                if (abs(target) > MAX_GAIN_STEP) continue
                systems[c].add(
                    intArrayOf(seen[p].shot, seen[q].shot, falloffAt[seen[p].shot], falloffAt[seen[q].shot]),
                    doubleArrayOf(1.0, -1.0, seen[p].corner, -seen[q].corner), target, 100.0,
                )
            }
        }
        val solved = systems.map { system ->
            for (i in 0 until low.size + lenses.size) {
                system.add(intArrayOf(i), doubleArrayOf(1.0), 0.0, 1 / (GAIN_SIGMA * GAIN_SIGMA))
            }
            system.solve()
        }
        return Light(
            low.indices.map { i -> FloatArray(3) { c -> exp(solved[c][i]).toFloat() } },
            low.indices.map { i -> FloatArray(3) { c -> solved[c][falloffAt[i]].toFloat() } },
        )
    }

    private class Light(val gains: List<FloatArray>, val falloffs: List<FloatArray>)

    private class Seen(val shot: Int, val corner: Double, val colour: FloatArray)

    private const val GAIN_POINTS = 6000
    private const val MAX_GAIN_STEP = 0.8
    private val GOLDEN_ANGLE = PI * (3 - sqrt(5.0))
}

/** The usual pattern of light lost towards the corners of a lens: 0 in the centre, growing towards 1. */
private fun cornerLoss(v: Vec3): Double {
    val cosineSquared = v.z * v.z / (v dot v)
    return 1 - cosineSquared * cosineSquared
}
