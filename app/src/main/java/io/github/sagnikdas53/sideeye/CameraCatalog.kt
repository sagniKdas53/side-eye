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
            processing = processing(c, capabilities),
        )
    }.getOrNull()

    private fun processing(c: CC, capabilities: IntArray): Processing {
        val sizes = c.get(CC.SCALER_STREAM_CONFIGURATION_MAP)
        fun largest(format: Int) = sizes?.getOutputSizes(format).orEmpty()
            .map { PhotoSize(it.width, it.height) }.maxByOrNull { it.pixels }
        return Processing(
            raw = if (CC.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities) largest(ImageFormat.RAW_SENSOR) else null,
            largestJpeg = largest(ImageFormat.JPEG),
            manualExposure = CC.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities,
            noiseReductionCanBeOff = c.get(CC.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.contains(CC.NOISE_REDUCTION_MODE_OFF) == true,
            correctsDistortion = c.get(CC.DISTORTION_CORRECTION_AVAILABLE_MODES)
                ?.any { it != CC.DISTORTION_CORRECTION_MODE_OFF } == true,
            describesDistortion = c.get(CC.LENS_DISTORTION)?.any { it != 0f } == true,
        )
    }

    private companion object {
        const val MAX_GUESSED_ID = 63
    }
}
