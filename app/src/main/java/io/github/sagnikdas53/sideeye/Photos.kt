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
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.IOException
import java.io.OutputStream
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

    /** A small colour copy that takes every [step]th pixel. Rough, but quick enough for a live preview. */
    fun thumbnail(width: Int, height: Int, step: Int, y: Plane, u: Plane, v: Plane): IntArray {
        val w = width / step
        val h = height / step
        val out = IntArray(w * h)
        val light = ByteArray((width - 1) * y.pixelStride + 1)
        val blue = ByteArray((width / 2 - 1) * u.pixelStride + 1)
        val red = ByteArray((width / 2 - 1) * v.pixelStride + 1)
        for (row in 0 until h) {
            readRow(y, row * step, light)
            readRow(u, row * step / 2, blue)
            readRow(v, row * step / 2, red)
            for (column in 0 until w) {
                val x = column * step
                val l = light[x * y.pixelStride].toInt() and 255
                val cb = (blue[x / 2 * u.pixelStride].toInt() and 255) - 128
                val cr = (red[x / 2 * v.pixelStride].toInt() and 255) - 128
                val r = (l + (1436 * cr shr 10)).coerceIn(0, 255)
                val g = (l - (352 * cb + 731 * cr shr 10)).coerceIn(0, 255)
                val b = (l + (1815 * cb shr 10)).coerceIn(0, 255)
                out[row * w + column] = 255 shl 24 or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private fun readRow(plane: Plane, line: Int, row: ByteArray) {
        val source = plane.buffer.duplicate()
        source.position(source.position() + line * plane.rowStride)
        source.get(row)
    }

    private fun copyPlane(plane: Plane, width: Int, height: Int, out: ByteArray, start: Int, step: Int) {
        val row = ByteArray((width - 1) * plane.pixelStride + 1) // The last row may stop right after its last pixel.
        var target = start
        for (line in 0 until height) {
            readRow(plane, line, row)
            for (x in 0 until width) {
                out[target] = row[x * plane.pixelStride]
                target += step
            }
        }
    }
}

fun Shot.writeJpeg(file: File, quality: Int) {
    file.outputStream().use {
        val whole = Rect(0, 0, size.width, size.height)
        if (!YuvImage(nv21, ImageFormat.NV21, size.width, size.height, null).compressToJpeg(whole, quality, it)) {
            throw IOException("Could not save a picture")
        }
    }
}

class PhotoStore(private val context: Context) {
    /** The version of this app, so a report says which one made it. */
    val appVersion: String = context.packageManager.getPackageInfo(context.packageName, 0).versionName ?: "unknown"


    /** Saves the picture to the gallery and returns a small upright copy to show on screen. */
    fun save(shot: Shot, name: String, rotation: Int): Bitmap {
        val file = File(context.cacheDir, name)
        try {
            shot.writeJpeg(file, JPEG_QUALITY)
            ExifInterface(file.path).apply {
                setAttribute(ExifInterface.TAG_ORIENTATION, exifOrientation(rotation).toString())
                saveAttributes()
            }
            publish(name) { out -> file.inputStream().use { it.copyTo(out) } }
            return preview(file, shot.size, rotation)
        } finally {
            file.delete()
        }
    }

    /** Adds a JPEG to the gallery, or a zip file to the downloads, and returns where it is. */
    fun publish(name: String, zip: Boolean = false, write: (OutputStream) -> Unit): Uri {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, if (zip) "application/zip" else "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, if (zip) Environment.DIRECTORY_DOWNLOADS else FOLDER)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(
            if (zip) MediaStore.Downloads.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
        )
            ?: throw IOException("The phone refused to save $name")
        try {
            val output = resolver.openOutputStream(uri) ?: throw IOException("The phone refused to save $name")
            output.use(write)
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            return uri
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
