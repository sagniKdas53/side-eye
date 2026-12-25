package io.github.sagnikdas53.sideeye

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import io.github.sagnikdas53.sideeye.pano.Camera
import io.github.sagnikdas53.sideeye.pano.LYING
import io.github.sagnikdas53.sideeye.pano.Panorama
import io.github.sagnikdas53.sideeye.pano.PanoramaArea
import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import io.github.sagnikdas53.sideeye.pano.RgbImage
import io.github.sagnikdas53.sideeye.pano.Rotation
import io.github.sagnikdas53.sideeye.pano.Step
import io.github.sagnikdas53.sideeye.pano.Stitcher
import io.github.sagnikdas53.sideeye.pano.Target
import io.github.sagnikdas53.sideeye.pano.Vec3
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLongArray
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.sqrt
import io.github.sagnikdas53.sideeye.pano.Shot as PanoramaShot

/** A picture on disk, with everything needed to place it in the panorama. */
class SavedShot(
    val file: File,
    val lens: String,
    val camera: Camera,
    val rotation: Rotation,
    val moment: Int,
    val spot: Int,
    /** How many pictures were merged into this one to remove noise. */
    val merged: Int = 1,
)

class FinishedPanorama(
    val uri: Uri,
    val preview: Bitmap,
    val details: String,
    val placement: PhotoSphere.Placement,
    /** Small copies of the shots and their directions, for working on the joining. Null if they could not be saved. */
    val shots: Uri?,
    /** Where one more shot would show what is behind someone, in directions of the capture. The most useful come first. */
    val unsettled: List<Target>,
)

/** What joining does, in this order. */
enum class JoinStep(val label: Int) {
    READING(R.string.step_reading),
    MATCHING(R.string.step_matching),
    PEOPLE(R.string.step_people),
    CUTS(R.string.step_cuts),
    DRAWING(R.string.step_drawing),
    SAVING(R.string.step_saving);

    companion object {
        fun of(step: Step) = when (step) {
            Step.READING -> READING
            Step.MATCHING -> MATCHING
            Step.FINDING_PEOPLE -> PEOPLE
            Step.PLACING_CUTS -> CUTS
        }
    }
}

/** Joins saved shots into one picture and puts it in the gallery. Slow, so run it on a worker thread. */
class PanoramaMaker(private val store: PhotoStore) {

    /** [showProgress] gets how much of a step is done, from 0 to 1. Calls may arrive from several threads. */
    fun make(shots: List<SavedShot>, mode: CaptureMode, showProgress: (JoinStep, Float) -> Unit): FinishedPanorama {
        val started = SystemClock.elapsedRealtime()
        val ended = AtomicLongArray(LongArray(JoinStep.entries.size) { started })
        fun onProgress(step: JoinStep, part: Float) {
            ended.set(step.ordinal, SystemClock.elapsedRealtime())
            showProgress(step, part)
        }
        val vertical = mode == CaptureMode.VERTICAL
        val panorama = Stitcher.align(
            shots.map {
                PanoramaShot(it.lens, it.camera, if (vertical) LYING * it.rotation else it.rotation, it.moment, it.spot) { load(it.file) }
            },
        ) { step, part -> onProgress(JoinStep.of(step), part) }

        val area = chooseArea(panorama, mode)
        val bitmap = Bitmap.createBitmap(
            if (vertical) area.height else area.width, if (vertical) area.width else area.height, Bitmap.Config.ARGB_8888,
        )
        bitmap.eraseColor(0xFF000000.toInt())
        panorama.render(area, { onProgress(JoinStep.DRAWING, it) }) { x, y, pixels, count ->
            if (vertical) {
                // Stand the picture up: each row from left to right becomes a column from bottom to top.
                val column = IntArray(count) { pixels[count - 1 - it] }
                synchronized(bitmap) { bitmap.setPixels(column, 0, 1, y, area.width - x - count, 1, count) }
            } else {
                synchronized(bitmap) { bitmap.setPixels(pixels, 0, count, x, y, count, 1) }
            }
        }
        onProgress(JoinStep.SAVING, 0f)
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 93, it) }.toByteArray()
        val name = "SideEye_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}_panorama.jpg"
        val uri = store.publish(name) { it.write(PhotoSphere.tag(jpeg, area, vertical)) }

        onProgress(JoinStep.SAVING, PICTURE_PART)

        val scale = minOf(1.0, PREVIEW_SIZE.toDouble() / maxOf(bitmap.width, bitmap.height))
        val preview = Bitmap.createScaledBitmap(
            bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1), (bitmap.height * scale).toInt().coerceAtLeast(1), true,
        )
        if (preview !== bitmap) bitmap.recycle()
        val details = details(shots, mode, panorama, area, started, ended)
        val zip = runCatching {
            store.publish(name.replace("panorama.jpg", "shots.zip"), zip = true) { output ->
                writeShots(shots, details, output) { onProgress(JoinStep.SAVING, PICTURE_PART + (1 - PICTURE_PART) * it) }
            }
        }.getOrNull()
        val unsettled = panorama.unsettled.map { target ->
            val d = Vec3.of(target.yaw, target.pitch).let { if (vertical) LYING.inverse() * it else it }
            Target(d.yaw, d.pitch)
        }
        return FinishedPanorama(uri, preview, details, PhotoSphere.Placement(area, vertical), zip, unsettled)
    }

    private fun writeShots(shots: List<SavedShot>, details: String, output: OutputStream, onProgress: (Float) -> Unit) = ZipOutputStream(output).use { zip ->
        val list = StringBuilder("file,lens,width,height,focal,spot,moment,merged,rotation row by row (9)\n")
        for ((i, shot) in shots.withIndex()) {
            onProgress(i.toFloat() / shots.size)
            val whole = BitmapFactory.decodeFile(shot.file.path) ?: continue
            val scale = minOf(1.0, SHARED_FOCAL / shot.camera.focal)
            val small = Bitmap.createScaledBitmap(whole, (whole.width * scale).toInt(), (whole.height * scale).toInt(), true)
            zip.putNextEntry(ZipEntry(shot.file.name))
            small.compress(Bitmap.CompressFormat.JPEG, 88, zip)
            zip.closeEntry()
            if (small !== whole) whole.recycle()
            val camera = shot.camera.scaledTo(small.width, small.height)
            small.recycle()
            list.append("${shot.file.name},${shot.lens},${camera.width},${camera.height},${camera.focal},")
                .append("${shot.spot},${shot.moment},${shot.merged},${shot.rotation.toRows().joinToString(",")}\n")
        }
        for ((name, text) in listOf("shots.csv" to list.toString(), "report.txt" to details)) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray())
            zip.closeEntry()
        }
    }

    private fun load(file: File): RgbImage {
        val bitmap = BitmapFactory.decodeFile(file.path) ?: throw IOException("A saved shot could not be read")
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return RgbImage(bitmap.width, bitmap.height, pixels).also { bitmap.recycle() }
    }

    private fun details(
        shots: List<SavedShot>, mode: CaptureMode, panorama: Panorama, area: PanoramaArea, started: Long, ended: AtomicLongArray,
    ) = buildString {
        appendLine("Side Eye ${store.appVersion} panorama report")
        appendLine("Kind: ${mode.name.lowercase()}")
        appendLine("${area.width}x${area.height}, from a ${area.fullWidth}x${area.fullHeight} sphere")
        for ((lens, same) in shots.withIndex().groupBy { it.value.lens }) {
            val expected = same.first().value.camera
            val found = panorama.cameras[same.first().index]
            appendLine(String.format(
                Locale.US, "%s: %d shots of %dx%d, each merged from %.1f, focal length %.0f px corrected by %+.2f%%, bend %+.3f",
                lens, same.size, expected.width, expected.height, same.map { it.value.merged }.average(),
                expected.focal, (found.focal / expected.focal - 1) * 100, found.bend,
            ))
        }
        appendLine(String.format(Locale.US, "Matches: %d, typical error %.3f degrees", panorama.matchCount, panorama.errorDegrees))
        appendLine("Shots placed by motion sensor only: ${shots.size - panorama.matchedShots}")
        appendLine("Places where one more shot would help: ${panorama.unsettled.size}")
        val timed = JoinStep.entries - JoinStep.SAVING
        append("Seconds: ")
        append(timed.joinToString { step ->
            val before = if (step.ordinal == 0) started else ended.get(step.ordinal - 1)
            String.format(Locale.US, "%s %.1f", step.name.lowercase(), (ended.get(step.ordinal) - before) / 1000.0)
        })
    }

    companion object {
        private const val MAX_PIXELS = 34_000_000.0 // An 8192x4096 sphere, about 135 MB while it is drawn.
        private const val PICTURE_PART = 0.3f // Of the time it takes to save everything.
        private const val PREVIEW_SIZE = 2000
        private const val SHARED_FOCAL = 700.0 // Enough detail for alignment, at a few megabytes for a sphere.

        fun chooseArea(panorama: Panorama, mode: CaptureMode): PanoramaArea {
            val natural = mode.area(panorama, panorama.naturalWidth)
            val pixels = natural.width.toDouble() * natural.height
            if (pixels <= MAX_PIXELS) return natural
            return mode.area(panorama, (panorama.naturalWidth * sqrt(MAX_PIXELS / pixels)).toInt() / 16 * 16)
        }
    }
}
