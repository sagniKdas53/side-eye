package io.github.sagnikdas53.sideeye

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Surface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.math.abs

class CaptureException(message: String) : Exception(message)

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
    private val executor = Executor { handler.post(it) }

    /** Both lenses in one session of the camera that combines them. Android documents this route. */
    fun combined(target: CombinedPair, mainSize: PhotoSize, wideSize: PhotoSize): ShotPair = Rig().use { rig ->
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
    fun separate(pair: LensPair, mainSize: PhotoSize, wideSize: PhotoSize): ShotPair = Rig().use { rig ->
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
    fun zoom(lens: Lens, size: PhotoSize): ShotPair = Rig().use { rig ->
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

    private fun single(lens: Lens, size: PhotoSize): Shot = Rig().use { rig ->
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

    /** Owns the cameras and buffers of one attempt, and lets a camera error end any wait. */
    private inner class Rig : AutoCloseable {
        private val failure = CompletableFuture<Nothing>()
        private val devices = mutableListOf<Pair<CameraDevice, CompletableFuture<Unit>>>()
        private val readers = mutableListOf<ImageReader>()

        /** Set and read on the camera thread only. */
        var closing = false
            private set

        fun fail(message: String) {
            failure.completeExceptionally(CaptureException(message))
        }

        fun reader(size: PhotoSize, onImage: (Image) -> Unit): Surface {
            // One frame may be held while acquireLatestImage() needs room for two more.
            val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.YUV_420_888, 3)
            reader.setOnImageAvailableListener({
                if (!closing) {
                    try {
                        it.acquireLatestImage()?.let(onImage)
                    } catch (e: Exception) {
                        fail("Could not read a frame: ${describe(e)}")
                    }
                }
            }, handler)
            readers += reader
            return reader.surface
        }

        @SuppressLint("MissingPermission") // MainActivity asks for the permission before it starts a test.
        fun open(id: String): CameraDevice {
            val opened = CompletableFuture<CameraDevice>()
            val closed = CompletableFuture<Unit>()
            manager.openCamera(id, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    // If the wait below has given up, nobody else will close this camera.
                    if (!opened.complete(device)) device.close()
                }

                override fun onDisconnected(device: CameraDevice) = lost(device, "Camera $id was taken away")

                override fun onError(device: CameraDevice, error: Int) =
                    lost(device, "Camera $id failed: ${errorName(error)}")

                override fun onClosed(device: CameraDevice) {
                    closed.complete(Unit)
                }

                private fun lost(device: CameraDevice, message: String) {
                    fail(message)
                    device.close()
                }
            })
            try {
                return await(opened, OPEN_TIMEOUT_MS, "camera $id to open").also { devices += it to closed }
            } catch (e: Exception) {
                if (!opened.completeExceptionally(e) && !opened.isCompletedExceptionally) opened.get().close()
                throw e
            }
        }

        fun configure(device: CameraDevice, vararg outputs: OutputConfiguration): CameraCaptureSession {
            val configured = CompletableFuture<CameraCaptureSession>()
            val callback = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    configured.complete(session)
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    configured.completeExceptionally(
                        CaptureException("Camera ${device.id} refused this combination of pictures"),
                    )
                }
            }
            device.createCaptureSession(
                SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outputs.toList(), executor, callback),
            )
            return await(configured, OPEN_TIMEOUT_MS, "camera ${device.id} to get ready")
        }

        fun stream(
            session: CameraCaptureSession,
            targets: List<Surface>,
            zoom: Float? = null,
            onResult: (TotalCaptureResult) -> Unit,
        ) {
            val request = session.device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                targets.forEach(::addTarget)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                zoom?.let { set(CaptureRequest.CONTROL_ZOOM_RATIO, it) }
            }.build()
            session.setSingleRepeatingRequest(request, executor, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult,
                ) {
                    if (!closing) onResult(result)
                }
            })
        }

        fun <T> await(future: CompletableFuture<T>, timeoutMs: Long, what: String): T {
            try {
                CompletableFuture.anyOf(future, failure).get(timeoutMs, TimeUnit.MILLISECONDS)
                return future.get()
            } catch (e: TimeoutException) {
                throw CaptureException("Gave up waiting for $what")
            } catch (e: ExecutionException) {
                throw e.cause as? CaptureException ?: CaptureException(describe(e.cause ?: e))
            }
        }

        override fun close() {
            // Stop using images first, because closing a reader invalidates the ones still held.
            val stopped = CompletableFuture<Unit>()
            handler.post {
                closing = true
                stopped.complete(Unit)
            }
            runCatching { stopped.get(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS) }
            devices.forEach { (device, _) -> runCatching { device.close() } }
            // The next attempt may need the same camera, so wait until this one has let go.
            devices.forEach { (_, closed) -> runCatching { closed.get(CLOSE_TIMEOUT_MS, TimeUnit.MILLISECONDS) } }
            readers.forEach { it.close() }
        }
    }

    /** Waits for the brightness of every camera to settle, then keeps two frames taken close together. */
    private class PairCollector(private val rig: Rig, cameras: Int) {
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
    private class SingleCollector(private val rig: Rig) {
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
        private const val OPEN_TIMEOUT_MS = 5_000L
        private const val PAIR_TIMEOUT_MS = 10_000L
        private const val SINGLE_TIMEOUT_MS = 6_000L
        private const val CLOSE_TIMEOUT_MS = 2_000L
        private const val SETTLE_TIMEOUT_MS = 2_500L
        private const val MIN_RESULTS = 5

        fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

        private fun lensOf(result: CaptureResult): String {
            val focal = result.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { "$it mm" } ?: "unknown focal length"
            val id = result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            return if (id == null) focal else "$focal (#$id)"
        }

        private fun errorName(error: Int) = when (error) {
            CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "already in use"
            CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
            CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "disabled by the phone"
            CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device error"
            CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "camera service error"
            else -> "error $error"
        }
    }
}
