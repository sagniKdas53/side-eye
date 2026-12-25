package io.github.sagnikdas53.sideeye

import kotlin.math.abs
import kotlin.math.hypot

data class PhotoSize(val width: Int, val height: Int) {
    val pixels: Long get() = width.toLong() * height
    override fun toString() = "${width}x$height"
}

/** How an app gets to a camera id. */
enum class Access(val label: String) {
    LISTED("listed"),
    PHYSICAL("part of a combined camera"),
    HIDDEN("not listed, found by guessing its id"),
}

/** What Android reports about one camera id. */
data class Lens(
    val id: String,
    val access: Access,
    val isRear: Boolean,
    val takesPhotos: Boolean,
    val focalMm: Float,
    val sensorWidthMm: Float,
    val sensorHeightMm: Float,
    val yuvSizes: List<PhotoSize>,
    val physicalIds: Set<String> = emptySet(),
    val minZoom: Float = 1f,
    val sensorOrientation: Int = 90,
    val sharedClock: Boolean = true,
    /** What the camera offers for doing our own processing. */
    val processing: Processing? = null,
) {
    /** Focal length on a 35 mm frame, which makes lenses on different sensors comparable. */
    val equivalentMm: Float get() = focalMm * 43.27f / hypot(sensorWidthMm, sensorHeightMm)
    val sensorArea: Float get() = sensorWidthMm * sensorHeightMm

    /** Focal length in pixels at a given photo size. A size of another shape is cropped from the sensor's centre. */
    fun focalPixels(size: PhotoSize): Double =
        focalMm.toDouble() * maxOf(size.width / sensorWidthMm, size.height / sensorHeightMm)

    val largest: PhotoSize? get() = yuvSizes.maxByOrNull { it.pixels }
}

data class Processing(
    /** Size of unprocessed sensor pictures, or null if the phone keeps them from apps. */
    val raw: PhotoSize?,
    val largestJpeg: PhotoSize?,
    val manualExposure: Boolean,
    val noiseReductionCanBeOff: Boolean,
    val correctsDistortion: Boolean,
    val describesDistortion: Boolean,
) {
    fun describe(): String {
        fun yes(value: Boolean) = if (value) "yes" else "no"
        return "raw photos ${raw ?: "no"}, largest JPEG ${largestJpeg ?: "none"}, " +
            "manual exposure ${yes(manualExposure)}, noise reduction can be off ${yes(noiseReductionCanBeOff)}, " +
            "corrects distortion ${yes(correctsDistortion)}, describes distortion ${yes(describesDistortion)}"
    }
}

data class LensPair(val main: Lens, val wide: Lens)

/** One combined camera whose parts include both lenses. */
data class CombinedPair(val parent: Lens, val pair: LensPair)

/** Every way worth trying to reach the two lenses on this phone. */
data class Plan(
    val pair: LensPair?,
    val combined: List<CombinedPair>,
    val separate: List<LensPair>,
    val zoom: Lens?,
)

object LensPlanner {
    private const val MIN_PIXELS = 4_000_000L // Leaves out 2 MP macro and depth cameras.
    private const val MAX_SEPARATE_PAIRS = 4

    fun plan(lenses: List<Lens>): Plan {
        val usable = lenses.filter { it.isRear && it.takesPhotos && (it.largest?.pixels ?: 0) >= MIN_PIXELS }
        val byId = usable.associateBy { it.id }
        val pair = pick(usable)

        val combined = usable
            .filter { it.access != Access.PHYSICAL && it.physicalIds.size >= 2 }
            .mapNotNull { parent ->
                pick(parent.physicalIds.mapNotNull(byId::get))?.let { CombinedPair(parent, it) }
            }

        val separate = if (pair == null) emptyList() else {
            val mains = usable.filter { sameView(it, pair.main) }.sortedBy { it.access }
            val wides = usable.filter { sameView(it, pair.wide) }.sortedBy { it.access }
            mains.flatMap { main -> wides.map { LensPair(main, it) } }.take(MAX_SEPARATE_PAIRS)
        }

        val zoom = usable.filter { it.access == Access.LISTED && it.minZoom < 0.95f }.minByOrNull { it.minZoom }
        return Plan(pair, combined, separate, zoom)
    }

    /** The main lens has the biggest sensor. The wide lens is the widest one that is clearly wider than it. */
    fun pick(lenses: List<Lens>): LensPair? {
        val main = lenses.maxByOrNull { it.sensorArea } ?: return null
        val wide = lenses.minByOrNull { it.equivalentMm } ?: return null
        return if (wide.equivalentMm < main.equivalentMm * 0.8f) LensPair(main, wide) else null
    }

    private fun sameView(a: Lens, b: Lens) = abs(a.equivalentMm - b.equivalentMm) < b.equivalentMm * 0.05f
}

object PhotoSizes {
    /** The largest size up to 1920x1440, which Android's rules for using two cameras together favour. */
    private const val SMALL_PIXELS = 1920L * 1440

    /** Full size first, then a small size that puts less load on the camera. */
    fun choices(main: Lens, wide: Lens, mustMatch: Boolean): List<Pair<PhotoSize, PhotoSize>> {
        val mains = if (mustMatch) main.yuvSizes.filter { it in wide.yuvSizes } else main.yuvSizes
        val wides = if (mustMatch) mains else wide.yuvSizes
        val full = largest(mains, Long.MAX_VALUE) to largest(wides, Long.MAX_VALUE)
        val small = largest(mains, SMALL_PIXELS) to largest(wides, SMALL_PIXELS)
        return listOf(full, small).mapNotNull { (m, w) -> if (m != null && w != null) m to w else null }.distinct()
    }

    /** The sensors are 4:3, so a 4:3 size keeps the whole view. */
    fun largest(sizes: List<PhotoSize>, maxPixels: Long): PhotoSize? {
        val fitting = sizes.filter { it.pixels <= maxPixels }
        val fullView = fitting.filter { abs(it.width * 3 - it.height * 4) <= it.height / 20 }
        return fullView.ifEmpty { fitting }.maxByOrNull { it.pixels }
    }
}

/**
 * Decides which pair of frames to keep from two running cameras. It watches how close together the
 * frames arrive, then takes the first pair that is about as close as the best one seen.
 */
class PairPicker(
    private val watch: Int = 15,
    private val giveUp: Int = 60,
    private val slackNs: Long = 1_000_000,
) {
    private var offers = 0
    private var best = Long.MAX_VALUE

    fun offer(gapNs: Long): Boolean {
        offers++
        val accept = offers > watch && (gapNs <= best + slackNs || offers >= giveUp)
        best = minOf(best, gapNs)
        return accept
    }
}
