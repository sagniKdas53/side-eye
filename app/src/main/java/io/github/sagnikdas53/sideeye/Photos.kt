package io.github.sagnikdas53.sideeye

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.ExifInterface
import android.media.Image
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** One picture copied out of the camera's buffers, in NV21 layout. */
class Shot(val size: PhotoSize, val timestampNs: Long, val nv21: ByteArray) {
    companion object {
        fun copy(image: Image): Shot {
            val (y, u, v) = image.planes
            return Shot(
                PhotoSize(image.width, image.height),
                image.timestamp,
                Nv21.pack(
                    image.width, image.height,
                    Nv21.Plane(y.buffer, y.rowStride, y.pixelStride),
                    Nv21.Plane(u.buffer, u.rowStride, u.pixelStride),
                    Nv21.Plane(v.buffer, v.rowStride, v.pixelStride),
                ),
            )
        }
    }
}

object Nv21 {
    class Plane(val buffer: ByteBuffer, val rowStride: Int, val pixelStride: Int)

    fun pack(width: Int, height: Int, y: Plane, u: Plane, v: Plane): ByteArray {
        val out = ByteArray(width * height * 3 / 2)
        copyPlane(y, width, height, out, 0, 1)
        copyPlane(v, width / 2, height / 2, out, width * height, 2)
        copyPlane(u, width / 2, height / 2, out, width * height + 1, 2)
        return out
    }

    private fun copyPlane(plane: Plane, width: Int, height: Int, out: ByteArray, start: Int, step: Int) {
        val source = plane.buffer.duplicate()
        val base = source.position()
        val row = ByteArray((width - 1) * plane.pixelStride + 1) // The last row may stop right after its last pixel.
        var target = start
        for (line in 0 until height) {
            source.position(base + line * plane.rowStride)
            source.get(row)
            for (x in 0 until width) {
                out[target] = row[x * plane.pixelStride]
                target += step
            }
        }
    }
}

class PhotoStore(private val context: Context) {

    /** Saves the picture to the gallery and returns a small upright copy to show on screen. */
    fun save(shot: Shot, name: String, rotation: Int): Bitmap {
        val file = File(context.cacheDir, name)
        try {
            file.outputStream().use {
                YuvImage(shot.nv21, ImageFormat.NV21, shot.size.width, shot.size.height, null)
                    .compressToJpeg(Rect(0, 0, shot.size.width, shot.size.height), JPEG_QUALITY, it)
            }
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotation).toString())
                saveAttributes()
            }
            publish(file, name)
            return preview(file, shot.size, rotation)
        } finally {
            file.delete()
        }
    }

    private fun publish(file: File, name: String) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, FOLDER)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("The gallery refused the photo")
        try {
            val output = resolver.openOutputStream(uri) ?: throw IOException("The gallery refused the photo")
            output.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    }

    private fun preview(file: File, size: PhotoSize, rotation: Int): Bitmap {
        var sample = 1
        while (size.width / (sample * 2) >= PREVIEW_WIDTH) sample *= 2
        val small = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: throw IOException("The saved photo could not be read back")
        if (rotation == 0) return small
        val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(small, 0, 0, small.width, small.height, matrix, true)
    }

    private fun exifOrientation(rotation: Int) = when (rotation) {
        90 -> ExifInterface.ORIENTATION_ROTATE_90
        180 -> ExifInterface.ORIENTATION_ROTATE_180
        270 -> ExifInterface.ORIENTATION_ROTATE_270
        else -> ExifInterface.ORIENTATION_NORMAL
    }

    companion object {
        const val FOLDER = "Pictures/SideEye"
        private const val JPEG_QUALITY = 95
        private const val PREVIEW_WIDTH = 1000
    }
}
