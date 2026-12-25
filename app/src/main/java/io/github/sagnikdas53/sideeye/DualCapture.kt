package io.github.sagnikdas53.sideeye

import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.media.Image
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import java.util.concurrent.CompletableFuture
import kotlin.math.abs

class ShotPair(val main: Shot, val wide: Shot, val note: String) {
    val gapMs: Double get() = abs(main.timestampNs - wide.timestampNs) / 1e6
}

/**
 * Takes a 0.6x and a 1x picture in four different ways. Each call blocks until it has both pictures
 * or throws, so call it from a worker thread. All camera callbacks run on one thread of their own.
 */
class DualCapture(private val manager: CameraManager) : AutoCloseable {
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)

    /** Both lenses in one session of the camera that combines them. Android documents this route. */
    fun combined(target: CombinedPair, mainSize: PhotoSize, wideSize: PhotoSize): ShotPair = CameraRig(manager, handler).use { rig ->
        val collector = PairCollector(rig, cameras = 1)
        val main = rig.reader(mainSize) { collector.onImage(it, isMain = true) }
        val wide = rig.reader(wideSize) { collector.onImage(it, isMain = false) }
        val device = rig.open(target.parent.id)
        val session = rig.configure(
            device,
            OutputConfiguration(main).apply { setPhysicalCameraId(target.pair.main.id) },
            OutputConfiguration(wide).apply { setPhysicalCameraId(target.pair.wide.id) },
        )
        rig.stream(session, listOf(main, wide)) { collector.onResult(0, it) }
        rig.await(collector.pair, PAIR_TIMEOUT_MS, "frames from both lenses")
    }

    /** Two cameras open at once. Every device has to be open before either session starts. */
    fun separate(pair: LensPair, mainSize: PhotoSize, wideSize: PhotoSize): ShotPair = CameraRig(manager, handler).use { rig ->
        val collector = PairCollector(rig, cameras = 2)
        val main = rig.reader(mainSize) { collector.onImage(it, isMain = true) }
        val wide = rig.reader(wideSize) { collector.onImage(it, isMain = false) }
        val mainDevice = rig.open(pair.main.id)
        val wideDevice = rig.open(pair.wide.id)
        val mainSession = rig.configure(mainDevice, OutputConfiguration(main))
        val wideSession = rig.configure(wideDevice, OutputConfiguration(wide))
        rig.stream(mainSession, listOf(main)) { collector.onResult(0, it) }
        rig.stream(wideSession, listOf(wide)) { collector.onResult(1, it) }
        rig.await(collector.pair, PAIR_TIMEOUT_MS, "frames from both cameras")
    }

    /** One camera that swaps lenses by itself when zoomed out. */
    fun zoom(lens: Lens, size: PhotoSize): ShotPair = CameraRig(manager, handler).use { rig ->
        val collector = SingleCollector(rig)
        val surface = rig.reader(size, collector::onImage)
        val session = rig.configure(rig.open(lens.id), OutputConfiguration(surface))

        val mainShot = collector.next { true }
        rig.stream(session, listOf(surface), zoom = 1f, onResult = collector::onResult)
        val main = rig.await(mainShot, SINGLE_TIMEOUT_MS, "the 1x picture")
        val mainLens = collector.shotLens

        val wideShot = collector.next { result ->
            val ratio = result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f
            ratio <= lens.minZoom * 1.02f && lensOf(result) != mainLens
        }
        rig.stream(session, listOf(surface), zoom = lens.minZoom, onResult = collector::onResult)
        val wide = rig.await(wideShot, SINGLE_TIMEOUT_MS, "the phone to switch lenses after zooming out")
        ShotPair(main, wide, "lens changed from $mainLens to ${collector.shotLens}")
    }

    /** Opens one camera, closes it, then opens the other. Works wherever both cameras can be opened at all. */
    fun reopen(pair: LensPair, mainSize: PhotoSize, wideSize: PhotoSize): ShotPair {
        val main = single(pair.main, mainSize)
        val wide = single(pair.wide, wideSize)
        return ShotPair(main, wide, "")
    }

    private fun single(lens: Lens, size: PhotoSize): Shot = CameraRig(manager, handler).use { rig ->
        val collector = SingleCollector(rig)
        val surface = rig.reader(size, collector::onImage)
        val session = rig.configure(rig.open(lens.id), OutputConfiguration(surface))
        val shot = collector.next { true }
        rig.stream(session, listOf(surface), onResult = collector::onResult)
        rig.await(shot, SINGLE_TIMEOUT_MS, "a picture from camera ${lens.id}")
    }

    override fun close() {
        thread.quitSafely()
    }

    /** Waits for the brightness of every camera to settle, then keeps two frames taken close together. */
    private class PairCollector(private val rig: CameraRig, cameras: Int) {
        val pair = CompletableFuture<ShotPair>()
        private val settle = List(cameras) { Settle() }
        private val picker = PairPicker()
        private var main: Image? = null
        private var wide: Image? = null
        private var note = ""

        fun onResult(camera: Int, result: TotalCaptureResult) {
            settle[camera].onResult(result)
            if (settle.size == 1) {
                val lenses = result.physicalCameraResults.values.mapNotNull { it.get(CaptureResult.LENS_FOCAL_LENGTH) }
                // Two streams from one lens would look like a success without being one.
                if (lenses.size == 2 && lenses[0] == lenses[1]) rig.fail("Both pictures came from the same lens")
                if (lenses.isNotEmpty()) note = "lenses in use: ${lenses.joinToString { "$it mm" }}"
            }
        }

        fun onImage(image: Image, isMain: Boolean) {
            if (pair.isDone) return image.close()
            if (isMain) {
                main?.close()
                main = image
            } else {
                wide?.close()
                wide = image
            }
            val m = main ?: return
            val w = wide ?: return
            if (settle.any { !it.done } || !picker.offer(abs(m.timestamp - w.timestamp))) return
            try {
                pair.complete(ShotPair(Shot.copy(m), Shot.copy(w), note))
            } catch (e: Exception) {
                rig.fail("Could not copy the frames: ${describe(e)}")
            } finally {
                m.close()
                w.close()
                main = null
                wide = null
            }
        }
    }

    /** Takes the first settled frame whose camera result meets a condition. */
    private class SingleCollector(private val rig: CameraRig) {
        private class Wanted(val shot: CompletableFuture<Shot>, val condition: (CaptureResult) -> Boolean) {
            val settle = Settle()
            var fromNs: Long? = null
            var lens = ""
        }

        @Volatile private var wanted: Wanted? = null

        /** The lens that took the last picture, as the phone reported it. */
        @Volatile var shotLens = ""
            private set

        fun next(condition: (CaptureResult) -> Boolean): CompletableFuture<Shot> {
            val shot = CompletableFuture<Shot>()
            wanted = Wanted(shot, condition)
            return shot
        }

        fun onResult(result: TotalCaptureResult) {
            val current = wanted ?: return
            if (current.fromNs != null || !current.condition(result)) return
            current.settle.onResult(result)
            if (current.settle.done) {
                current.lens = lensOf(result)
                current.fromNs = result.get(CaptureResult.SENSOR_TIMESTAMP)
            }
        }

        fun onImage(image: Image) = image.use {
            val current = wanted ?: return@use
            val from = current.fromNs ?: return@use
            if (it.timestamp < from) return@use
            wanted = null
            shotLens = current.lens
            try {
                current.shot.complete(Shot.copy(it))
            } catch (e: Exception) {
                rig.fail("Could not copy the frame: ${describe(e)}")
            }
        }
    }

    /** True once automatic exposure has settled, or has had long enough to. */
    private class Settle {
        private var startedMs = 0L
        private var results = 0
        var done = false
            private set

        fun onResult(result: CaptureResult) {
            if (results++ == 0) startedMs = SystemClock.elapsedRealtime()
            val exposed = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
                CaptureResult.CONTROL_AE_STATE_CONVERGED,
                CaptureResult.CONTROL_AE_STATE_LOCKED,
                CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED -> true
                else -> false
            }
            if (exposed && results >= MIN_RESULTS) done = true
            if (SystemClock.elapsedRealtime() - startedMs > SETTLE_TIMEOUT_MS) done = true
        }
    }

    companion object {
        private const val PAIR_TIMEOUT_MS = 10_000L
        private const val SINGLE_TIMEOUT_MS = 6_000L
        private const val SETTLE_TIMEOUT_MS = 2_500L
        private const val MIN_RESULTS = 5

        private fun lensOf(result: CaptureResult): String {
            val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { "$it mm" } ?: "unknown focal length"
            val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            return if (id == null) focal else "$focal (#$id)"
        }
    }
}
