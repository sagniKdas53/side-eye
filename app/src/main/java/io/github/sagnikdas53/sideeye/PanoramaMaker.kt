package io.github.sagnikdas53.sideeye

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.SystemClock
import io.github.sagnikdas53.sideeye.pano.Camera
import io.github.sagnikdas53.sideeye.pano.Panorama
import io.github.sagnikdas53.sideeye.pano.PanoramaArea
import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import io.github.sagnikdas53.sideeye.pano.RgbImage
import io.github.sagnikdas53.sideeye.pano.Rotation
import io.github.sagnikdas53.sideeye.pano.Stitcher
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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

class FinishedPanorama(val uri: Uri, val preview: Bitmap, val details: String)

/** Joins saved shots into one picture and puts it in the gallery. Slow, so run it on a worker thread. */
class PanoramaMaker(private val store: PhotoStore) {

    fun make(shots: List<SavedShot>, onProgress: (String, Float) -> Unit): FinishedPanorama {
        val started = SystemClock.elapsedRealtime()
        val panorama = Stitcher.align(
            shots.map { PanoramaShot(it.lens, it.camera, it.rotation, it.moment, it.spot) { load(it.file) } },
        ) { onProgress("Lining up the shots", it) }
        val aligned = SystemClock.elapsedRealtime()

        val area = chooseArea(panorama)
        val bitmap = Bitmap.createBitmap(area.width, area.height, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xFF000000.toInt())
        panorama.render(area, { onProgress("Drawing the panorama", it) }) { x, y, pixels, count ->
            synchronized(bitmap) { bitmap.setPixels(pixels, 0, count, x, y, count, 1) }
        }
        onProgress("Saving", 1f)
        val jpeg = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 93, it) }.toByteArray()
        val name = "SideEye_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())}_panorama.jpg"
        val uri = store.publish(name) { it.write(PhotoSphere.tag(jpeg, area)) }

        val scale = minOf(1.0, PREVIEW_SIZE.toDouble() / maxOf(area.width, area.height))
        val preview = Bitmap.createScaledBitmap(
            bitmap, (area.width * scale).toInt().coerceAtLeast(1), (area.height * scale).toInt().coerceAtLeast(1), true,
        )
        if (preview !== bitmap) bitmap.recycle()
        return FinishedPanorama(uri, preview, details(shots, panorama, area, aligned - started, SystemClock.elapsedRealtime() - aligned))
    }

    private fun load(file: File): RgbImage {
        val bitmap = BitmapFactory.decodeFile(file.path) ?: throw IOException("A saved shot could not be read")
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return RgbImage(bitmap.width, bitmap.height, pixels).also { bitmap.recycle() }
    }

    private fun details(shots: List<SavedShot>, panorama: Panorama, area: PanoramaArea, alignMs: Long, drawMs: Long) = buildString {
        appendLine("Side Eye panorama report")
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
        appendLine("Areas where someone moved and stayed in: ${panorama.unsettled.size}")
        append(String.format(Locale.US, "Lining up took %.1f s, drawing %.1f s", alignMs / 1000.0, drawMs / 1000.0))
    }

    companion object {
        private const val MAX_PIXELS = 34_000_000.0 // An 8192x4096 sphere, about 135 MB while it is drawn.
        private const val PREVIEW_SIZE = 2000

        fun chooseArea(panorama: Panorama): PanoramaArea {
            val natural = panorama.area(panorama.naturalWidth)
            val pixels = natural.width.toDouble() * natural.height
            if (pixels <= MAX_PIXELS) return natural
            return panorama.area((panorama.naturalWidth * sqrt(MAX_PIXELS / pixels)).toInt() / 16 * 16)
        }
    }
}
