package io.github.sagnikdas53.sideeye.pano

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.hypot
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

/** What [Stitcher.align] does, in this order. */
enum class Step { READING, MATCHING, FINDING_PEOPLE, PLACING_CUTS }

/** The part of the full sphere that a panorama covers. A full sphere is [fullWidth] by half of that. */
data class PanoramaArea(val fullWidth: Int, val left: Int, val top: Int, val width: Int, val height: Int) {
    val fullHeight: Int get() = fullWidth / 2

    /** The direction of every whole pixel, worked out once for each row and column. */
    internal fun directions(): (Int) -> Vec3 {
        val across = Array(width) { direction(it.toDouble(), fullHeight / 2.0 - top - 0.5) }
        val down = Array(height) { Vec3.of(0.0, PI / 2 - (top + it + 0.5) / fullHeight * PI) }
        return { at ->
            val yaw = across[at % width]
            val pitch = down[at / width]
            Vec3(yaw.x * pitch.y, yaw.y * pitch.y, pitch.z)
        }
    }

    fun direction(x: Double, y: Double) = Vec3.of(
        (left + x + 0.5) / fullWidth * 2 * PI - PI,
        PI / 2 - (top + y + 0.5) / fullHeight * PI,
    )
}

/**
 * A vertical panorama is drawn lying on its side, as a horizontal one, because a picture of the sphere
 * stretches things that are far above or below the horizon. Straight up becomes a quarter turn to the right.
 */
val LYING: Rotation = Rotation.columns(Vec3(0.0, 0.0, -1.0), Vec3(0.0, 1.0, 0.0), Vec3(1.0, 0.0, 0.0))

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
    private val warp: Warp,
    /** For each shot, how much to brighten red, green and blue. */
    private val gains: List<FloatArray>,
    /** For each shot, how fast red, green and blue get darker towards the corners of its lens. */
    private val falloffs: List<FloatArray>,
    /** The shots in grey, sharper than [low], for placing cuts. */
    grey: List<GreyImage>,
    /** Shots that were lined up with a neighbour. The others rely on the motion sensor alone. */
    private val matched: Set<Int>,
    val matchCount: Int,
    /** The typical distance between the two sightings of one point, after alignment. */
    val errorDegrees: Double,
    onProgress: (Step, Float) -> Unit,
) {
    private val longest = cameras.maxOf { it.focal * SHARPER }
    private val inverses = rotations.map { it.inverse() }
    private val forwards = rotations.map { it * Vec3(0.0, 0.0, 1.0) }

    /** For each shot, the least that a direction it may show points forward. It rules out most shots quickly. */
    private val outermost = cameras.map {
        val corner = hypot(it.width / 2.0, it.height / 2.0) / it.focal * CORNER_ROOM
        1 / sqrt(1 + corner * corner)
    }

    private val darkest = sharp.map { it.around(::minOf) }
    private val brightest = sharp.map { it.around(::maxOf) }

    private val movement = Movement.find(
        shots.map { it.moment },
        onProgress = { onProgress(Step.FINDING_PEOPLE, it) },
        // A shot that could not be lined up shows everything slightly off, which is not movement.
        reaches = { i, d -> i in matched && edgeDistance(i, d) > 0.01 },
        looks = { i, d, out, at ->
            val v = look(i, d)
            val dark = smallColour(darkest, i, v)
            val bright = smallColour(brightest, i, v)
            for (c in 0..2) {
                out[at + c] = dark[c].roundToInt().coerceIn(0, 255).toByte()
                out[at + 3 + c] = bright[c].roundToInt().coerceIn(0, 255).toByte()
            }
        },
    )

    private val seams = Seams.find(
        shots.size,
        onProgress = { onProgress(Step.PLACING_CUTS, it) },
        price = { i, d ->
            val edge = edgeDistance(i, d)
            if (edge <= 0) -1.0 else (1 - edge) * EDGE_PRICE + (if (edge < NEAR_EDGE) BORDER_PRICE else 0.0) + (if (cameras[i].focal > longest) 0.0 else SOFT_PRICE) +
                (if (i in matched) 0.0 else UNMATCHED_PRICE) + (if (movement.covers(i, d)) MOVED_PRICE else 0.0)
        },
        looks = { i, d, out, at ->
            val v = look(i, d)
            val colour = smallColour(sharp, i, v)
            for (c in 0..2) out[at + c] = colour[c].roundToInt().coerceIn(0, 255).toByte()
            // Four points around the middle, so that thin lines between grid points still count.
            val light = gains[i][1] * exp(falloffs[i][1] * cornerLoss(v)).toFloat()
            val focal = cameras[i].reach(v) * grey[i].width / cameras[i].width
            val x = v.x / v.z * focal + (grey[i].width - 1) / 2.0
            val y = v.y / v.z * focal + (grey[i].height - 1) / 2.0
            for (k in 0..3) {
                val value = light * grey[i].sample(x + (k % 2 - 0.5) * GREY_STEP, y + (k / 2 - 0.5) * GREY_STEP)
                out[at + 3 + k] = value.roundToInt().coerceIn(0, 255).toByte()
            }
        },
        whole = { d -> movement.shifts(d) },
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
     * The largest area without any empty part, for views that do not cover the whole sphere. With [halfway],
     * it also stays within a quarter turn to each side of the middle.
     */
    fun trimmedArea(fullWidth: Int, halfway: Boolean = false): PanoramaArea {
        val whole = area(fullWidth)
        val look = PanoramaArea(LOOK, 0, 0, LOOK, LOOK / 2)
        val scale = fullWidth / LOOK.toDouble()
        val rows = LOOK / 2
        val closed = whole.width == fullWidth && !halfway
        val first = if (halfway) LOOK / 4 else (whole.left / scale).toInt()
        val columns = if (halfway) LOOK / 2 else LOOK
        val filled = Array(rows) { BooleanArray(columns) }
        parallel(rows) { y ->
            for (x in 0 until columns) {
                val d = look.direction((x + first).toDouble(), y.toDouble())
                filled[y][x] = shots.indices.any { edgeDistance(it, d) > 0.01 }
            }
        }
        val (left, top, right, bottom) = largestRectangle(filled) ?: return whole
        // One step in from every edge that is cut out of a ragged one.
        val x0 = if (closed && right - left == LOOK || halfway && left == 0) left else left + 1
        val x1 = if (closed && right - left == LOOK || halfway && right == columns) right else right - 1
        val y0 = if (top == 0) 0 else top + 1
        val y1 = if (bottom == rows) rows else bottom - 1
        if (x1 <= x0 || y1 <= y0) return whole
        return PanoramaArea(
            fullWidth, ((x0 + first) * scale).toInt() % fullWidth, (y0 * scale).toInt(),
            ((x1 - x0) * scale).toInt(), ((y1 - y0) * scale).toInt(),
        )
    }

    /**
     * Draws the panorama. Fine detail comes from the one shot chosen for each pixel, so moving things
     * do not leave ghosts. Broad colour fades from one shot to the next, so no edges show between them.
     */
    fun render(area: PanoramaArea, onProgress: (Float) -> Unit = {}, sink: PanoramaSink) {
        val lowWidth = area.width / LOW_STEP + 2
        val lowHeight = area.height / LOW_STEP + 2
        val average = Array(3) { FloatArray(lowWidth * lowHeight) }
        val owner = IntArray(lowWidth * lowHeight)
        parallel(lowHeight) { ly ->
            val sum = FloatArray(3)
            val near = DoubleArray(shots.size)
            for (lx in 0 until lowWidth) {
                val d = area.direction(lx * LOW_STEP.toDouble(), ly * LOW_STEP.toDouble())
                val at = ly * lowWidth + lx
                var total = 0f
                sum.fill(0f)
                near.fill(0.0)
                // Broad colour fades from one shot to the next across a cut, over a few degrees.
                val side = (if (abs(d.z) < 0.9) d cross Vec3(0.0, 0.0, 1.0) else d cross Vec3(1.0, 0.0, 0.0)).unit()
                val up = side cross d
                for (y in -FADE..FADE) for (x in -FADE..FADE) {
                    val weight = exp(-(x * x + y * y) / (FADE * FADE * 0.6))
                    seams.around((d + side * (x * FADE_STEP) + up * (y * FADE_STEP)).unit()) { i, share -> if (i >= 0) near[i] += share * weight }
                }
                for (i in shots.indices) {
                    if (near[i] == 0.0) continue
                    val edge = edgeDistance(i, d)
                    if (edge <= -LOW_REACH) continue
                    // Shots reach a little past their edge here, because full-size pixels look between these points.
                    val weight = near[i].toFloat() * (if (edge > 0) 1f else 1e-3f)
                    val colour = smallColour(low, i, look(i, d))
                    for (c in 0..2) sum[c] += weight * colour[c]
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
        val inverse = inverses[i]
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
                val v = warp.bend(i, inverse * d)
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

    /** Turns a panorama direction into a direction from the camera of shot [i]. */
    private fun look(i: Int, d: Vec3) = warp.bend(i, inverses[i] * d)

    /** The evened-out colour of a small copy of shot [i], in camera direction [v]. */
    private fun smallColour(from: List<Planes>, i: Int, v: Vec3): FloatArray {
        val small = from[i]
        val focal = cameras[i].reach(v) * small.width / cameras[i].width
        val x = v.x / v.z * focal + (small.width - 1) / 2.0
        val y = v.y / v.z * focal + (small.height - 1) / 2.0
        val loss = cornerLoss(v)
        return FloatArray(3) { gains[i][it] * exp(falloffs[i][it] * loss).toFloat() * small.sample(it, x, y) }
    }

    /** How far inside the shot a direction is: 1 in the centre, 0 on the edge, negative outside. */
    private fun edgeDistance(i: Int, d: Vec3): Double {
        if (forwards[i] dot d < outermost[i]) return -1.0
        val v = look(i, d)
        if (v.z < 0.05) return -1.0
        val camera = cameras[i]
        val reach = camera.reach(v)
        return 1 - maxOf(abs(v.x / v.z * reach) / (camera.width / 2.0), abs(v.y / v.z * reach) / (camera.height / 2.0))
    }

    /** The shot to draw in direction [d]: the one chosen nearby, or any other that reaches if that one does not. */
    private fun bestShot(d: Vec3, candidates: IntArray? = null): Int {
        var best = -1
        var bestScore = Double.NEGATIVE_INFINITY
        val shares = DoubleArray(shots.size)
        seams.around(d) { i, share -> if (i >= 0) shares[i] += share }
        for (n in 0 until (candidates?.size ?: shots.size)) {
            val i = candidates?.get(n) ?: n
            if (i < 0) continue
            val edge = edgeDistance(i, d)
            if (edge <= 0) continue
            val score = if (shares[i] > 0) 10 + shares[i] else edge + (if (i in matched) 2 else 0) - (if (movement.covers(i, d)) 4 else 0)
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
        const val CORNER_ROOM = 1.4 // Allows for bends, and for looking a little past the edge.
        const val SHARPER = 0.95
        const val FADE = 3 // Steps to each side.
        const val FADE_STEP = 0.02 // About 1.1 degrees.
        const val GREY_STEP = 2.0 // Pixels, half the distance between grid points of the seams.

        // What each grid point costs, compared with 1 for a step of a cut through things that do not fit together.
        const val EDGE_PRICE = 0.02
        const val NEAR_EDGE = 0.08 // Broad colour needs some room past a cut to fade.
        const val BORDER_PRICE = 0.15
        const val SOFT_PRICE = 0.05
        const val UNMATCHED_PRICE = 0.3
        const val MOVED_PRICE = 1.0
    }
}

/** The biggest all-true rectangle, as left, top, right and bottom. The last two are just outside it. */
internal fun largestRectangle(filled: Array<BooleanArray>): List<Int>? {
    val width = filled[0].size
    val heights = IntArray(width + 1) // The extra column always ends the last rectangle.
    var best: List<Int>? = null
    var bestSize = 0
    for (y in filled.indices) {
        val open = ArrayDeque<Int>()
        for (x in 0..width) {
            if (x < width) heights[x] = if (filled[y][x]) heights[x] + 1 else 0
            while (open.isNotEmpty() && heights[open.last()] >= heights[x]) {
                val height = heights[open.removeLast()]
                val left = if (open.isEmpty()) 0 else open.last() + 1
                if (height * (x - left) > bestSize) {
                    bestSize = height * (x - left)
                    best = listOf(left, y + 1 - height, x, y + 1)
                }
            }
            open.addLast(x)
        }
    }
    return best
}

/** Works out how the shots fit together. */
object Stitcher {
    private const val LOW_FOCAL = 120.0
    private const val LOW_BLUR = 2.0
    private const val SHARP_BLUR = 0.8
    private const val GAIN_SIGMA = 0.3

    fun align(shots: List<Shot>, onProgress: (Step, Float) -> Unit = { _, _ -> }): Panorama {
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
            onProgress(Step.READING, (i + 1f) / shots.size)
        }
        val alignment = Aligner(small, shots.map { it.rotation }, leaders(shots), shots.map { it.spot }, shots.map { it.moment }) {
            onProgress(Step.MATCHING, it)
        }.align()
        val cameras = shots.map {
            it.camera.copy(focal = it.camera.focal * alignment.focalScales.getValue(it.lens), bend = alignment.bends.getValue(it.lens))
        }
        // A shot from the other lens at the same moment is placed by its partner, because the lenses do not move.
        val matched = alignment.sightings.flatMap { listOf(shots[it.a].moment, shots[it.b].moment) }.toSet()
        val placed = shots.indices.filter { shots[it].moment in matched }.toSet()
        val light = evenLight(shots.map { it.lens }, low, cameras, alignment.rotations)
        val warp = Warp.find(alignment.sightings, cameras, alignment.rotations)
        return Panorama(
            shots, low, sharp, alignment.rotations, cameras, warp, light.gains, light.falloffs,
            small.map { it.grey }, placed, alignment.sightings.size, alignment.errorDegrees, onProgress,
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
