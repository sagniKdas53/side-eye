package io.github.sagnikdas53.sideeye

import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics as CC
import android.hardware.camera2.CameraManager

/** Finds every camera this app can see, including ids that the phone leaves out of its list. */
class CameraCatalog(private val manager: CameraManager) {

    fun lenses(): List<Lens> {
        val listed = manager.cameraIdList.toList()
        val physical = listed.flatMap { id ->
            runCatching { manager.getCameraCharacteristics(id).physicalCameraIds }.getOrDefault(emptySet())
        }.distinct() - listed.toSet()
        // Some phones, Xiaomi's among them, hide the extra lenses from the list but still answer for their ids.
        val guesses = (0..MAX_GUESSED_ID).map(Int::toString) - listed.toSet() - physical.toSet()

        return listed.mapNotNull { read(it, Access.LISTED) } +
            physical.mapNotNull { read(it, Access.PHYSICAL) } +
            guesses.mapNotNull { read(it, Access.HIDDEN) }
    }

    fun concurrentIds(): Set<Set<String>> = runCatching { manager.concurrentCameraIds }.getOrDefault(emptySet())

    private fun read(id: String, access: Access): Lens? = runCatching {
        val c = manager.getCameraCharacteristics(id)
        val sensor = c.get(CC.SENSOR_INFO_PHYSICAL_SIZE)
        val capabilities = c.get(CC.REQUEST_AVAILABLE_CAPABILITIES) ?: intArrayOf()
        Lens(
            id = id,
            access = access,
            isRear = c.get(CC.LENS_FACING) == CC.LENS_FACING_BACK,
            takesPhotos = CC.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE in capabilities,
            focalMm = c.get(CC.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.minOrNull() ?: 0f,
            sensorWidthMm = sensor?.width ?: 0f,
            sensorHeightMm = sensor?.height ?: 0f,
            yuvSizes = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
                .map { PhotoSize(it.width, it.height) },
            physicalIds = c.physicalCameraIds,
            minZoom = c.get(CC.CONTROL_ZOOM_RATIO_RANGE)?.lower ?: 1f,
            sensorOrientation = c.get(CC.SENSOR_ORIENTATION) ?: 90,
            sharedClock = c.get(CC.SENSOR_INFO_TIMESTAMP_SOURCE) == CC.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME,
        )
    }.getOrNull()

    private companion object {
        const val MAX_GUESSED_ID = 63
    }
}
