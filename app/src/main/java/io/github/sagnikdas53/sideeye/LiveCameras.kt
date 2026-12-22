package io.github.sagnikdas53.sideeye

import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.media.Image
import android.os.Handler
import android.os.HandlerThread
import java.util.concurrent.CompletableFuture

/** Small, sideways copy of the 0.6x picture for the screen, in the same pixel layout as a bitmap. */
class PreviewFrame(val width: Int, val height: Int, val pixels: IntArray, val timestampNs: Long)

/**
 * Keeps the 0.6x and 1x cameras running together. The preview is made from the same pictures that are
 * saved, because the phone is known to allow one stream for each camera and may not allow more.
 */
class LiveCameras(
    private val manager: CameraManager,
    private val pair: LensPair,
    private val onPreview: (PreviewFrame) -> Unit,
    private val onFailure: (String) -> Unit,
) : AutoCloseable {
    private class Grab(val fromNs: Long, val wides: Int, val mains: Int, val done: (List<Shot>, List<Shot>) -> Unit) {
        val wide = mutableListOf<Shot>()
        val main = mutableListOf<Shot>()
    }

    private val thread = HandlerThread("live-cameras").apply { start() }
    private val handler = Handler(thread.looper)
    private var rig: CameraRig? = null
    private var grab: Grab? = null // Camera thread only.
    private var lastPreviewNs = 0L

    /** How far each camera is amplifying its picture. Higher means darker surroundings and more noise. */
    @Volatile private var mainIso = 0
    @Volatile private var wideIso = 0

    lateinit var mainSize: PhotoSize
        private set
    lateinit var wideSize: PhotoSize
        private set

    /** Opens both cameras and waits for pictures from each. Blocks, so call it from a worker thread. */
    fun open() {
        val sizes = sizeChoices(pair)
        for ((i, choice) in sizes.withIndex()) {
            try {
                return open(choice.first, choice.second)
            } catch (e: CaptureException) {
                if (i == sizes.lastIndex) throw e
            }
        }
        throw CaptureException("These cameras offer no usable picture size")
    }

    private fun open(main: PhotoSize, wide: PhotoSize) {
        var started = false
        val rig = CameraRig(manager, handler) { if (started) onFailure(it) }
        try {
            val firstMain = CompletableFuture<Unit>()
            val firstWide = CompletableFuture<Unit>()
            val mainSurface = rig.reader(main) { image ->
                image.use { onImage(it, isMain = true) }
                firstMain.complete(Unit)
            }
            val wideSurface = rig.reader(wide) { image ->
                image.use { onImage(it, isMain = false) }
                firstWide.complete(Unit)
            }
            // Android asks for every camera to be open before any of them starts.
            val mainDevice = rig.open(pair.main.id)
            val wideDevice = rig.open(pair.wide.id)
            val mainSession = rig.configure(mainDevice, OutputConfiguration(mainSurface))
            val wideSession = rig.configure(wideDevice, OutputConfiguration(wideSurface))
            rig.stream(mainSession, listOf(mainSurface)) { mainIso = it.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0 }
            rig.stream(wideSession, listOf(wideSurface)) { wideIso = it.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0 }
            rig.await(firstMain, FIRST_FRAME_MS, "the 1x camera at $main")
            rig.await(firstWide, FIRST_FRAME_MS, "the 0.6x camera at $wide")
            mainSize = main
            wideSize = wide
            started = true
            this.rig = rig
        } catch (e: Exception) {
            rig.close()
            throw e
        }
    }

    /**
     * Hands over a quick burst from each lens, starting at a given time. The darker it is, the more pictures
     * it takes, because merging them is what removes the noise. Calls back on the camera thread.
     */
    fun grab(fromNs: Long, wantMain: Boolean, done: (wide: List<Shot>, main: List<Shot>) -> Unit) {
        val wides = if (wideIso > 800) 7 else if (wideIso > 200) 5 else 3
        val mains = if (!wantMain) 0 else if (mainIso > 800) 3 else 1
        handler.post { grab = Grab(fromNs, wides, mains, done) }
    }

    private fun onImage(image: Image, isMain: Boolean) {
        if (!isMain && image.timestamp - lastPreviewNs > PREVIEW_GAP_NS) {
            lastPreviewNs = image.timestamp
            onPreview(preview(image))
        }
        val current = grab ?: return
        if (image.timestamp < current.fromNs) return
        if (isMain && current.main.size < current.mains) current.main += Shot.copy(image)
        if (!isMain && current.wide.size < current.wides) current.wide += Shot.copy(image)
        if (current.wide.size < current.wides || current.main.size < current.mains) return
        grab = null
        current.done(current.wide, current.main)
    }

    private fun preview(image: Image): PreviewFrame {
        val step = (image.width / PREVIEW_WIDTH).coerceAtLeast(1)
        val (y, u, v) = image.planes
        return PreviewFrame(
            image.width / step, image.height / step,
            Nv21.thumbnail(
                image.width, image.height, step,
                Nv21.Plane(y.buffer, y.rowStride, y.pixelStride),
                Nv21.Plane(u.buffer, u.rowStride, u.pixelStride),
                Nv21.Plane(v.buffer, v.rowStride, v.pixelStride),
            ),
            image.timestamp,
        )
    }

    override fun close() {
        rig?.close()
        rig = null
        thread.quitSafely()
    }

    companion object {
        private const val FIRST_FRAME_MS = 4_000L
        private const val PREVIEW_WIDTH = 540
        private const val PREVIEW_GAP_NS = 60_000_000L

        /**
         * Starts with the most detailed 1x picture, even if it is square, because the 0.6x picture fills in
         * around it. Falls back to the 4:3 sizes that the camera test uses.
         */
        fun sizeChoices(pair: LensPair): List<Pair<PhotoSize, PhotoSize>> {
            val tested = PhotoSizes.choices(pair.main, pair.wide, mustMatch = false)
            val wide = tested.firstOrNull()?.second ?: return emptyList()
            val detailed = pair.main.yuvSizes.filter { it.pixels <= MAX_MAIN_PIXELS }.maxByOrNull { it.pixels }
            return (listOfNotNull(detailed?.let { it to wide }) + tested).distinct()
        }

        private const val MAX_MAIN_PIXELS = 13_000_000L
    }
}
