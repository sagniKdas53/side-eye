package io.github.sagnikdas53.sideeye

import android.annotation.SuppressLint
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.view.Surface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

class CaptureException(message: String) : Exception(message)

/** Owns a set of open cameras and their buffers, and lets a camera error end any wait. */
internal class CameraRig(
    private val manager: CameraManager,
    private val handler: Handler,
    onFailure: (String) -> Unit = {},
) : AutoCloseable {
    private val executor = Executor { handler.post(it) }
    private val failure = CompletableFuture<Nothing>()
    private val devices = mutableListOf<Pair<CameraDevice, CompletableFuture<Unit>>>()
    private val readers = mutableListOf<ImageReader>()

    init {
        failure.whenComplete { _, error -> onFailure(describe(error)) }
    }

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

    @SuppressLint("MissingPermission") // CameraTestActivity asks for the permission before they get here.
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

    private companion object {
        const val OPEN_TIMEOUT_MS = 5_000L
        const val CLOSE_TIMEOUT_MS = 2_000L
    }
}

internal fun describe(e: Throwable): String = e.message ?: e.javaClass.simpleName

private fun errorName(error: Int) = when (error) {
    CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "already in use"
    CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "too many cameras open"
    CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "disabled by the phone"
    CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "device error"
    CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "camera service error"
    else -> "error $error"
}
