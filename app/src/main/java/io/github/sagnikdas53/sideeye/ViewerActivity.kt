package io.github.sagnikdas53.sideeye

import android.app.Activity
import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.TextView
import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import java.io.IOException
import java.io.InputStream
import kotlin.concurrent.thread

/** Shows a saved panorama as a sphere to look around in. */
class ViewerActivity : Activity() {
    private lateinit var sphere: SphereView
    private lateinit var message: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_viewer)
        sphere = findViewById(R.id.sphere)
        message = findViewById(R.id.message)
        findViewById<View>(R.id.close).setOnClickListener { finish() }
        val uri = intent.data ?: return finish()
        sphere.onPictureNeeded = { thread(name = "load-panorama") { load(uri) } }
        window.decorView.post { window.insetsController?.hide(WindowInsets.Type.systemBars()) }
    }

    private fun load(uri: Uri) {
        val text = try {
            val picture = PanoramaFile.open(contentResolver, uri)
            if (picture == null) getString(R.string.not_a_panorama) else {
                sphere.show(picture.bitmap, picture.placement)
                getString(R.string.look_around_hint)
            }
        } catch (e: Exception) {
            getString(R.string.cannot_open, describe(e))
        }
        runOnUiThread {
            message.text = text
            if (text == getString(R.string.look_around_hint)) message.postDelayed({ message.visibility = View.GONE }, HINT_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        sphere.onResume()
    }

    override fun onPause() {
        super.onPause()
        sphere.onPause()
    }

    private companion object {
        const val HINT_MS = 5000L
    }
}

/** A picture file, with its place on the sphere. */
class PanoramaFile(val bitmap: Bitmap, val placement: PhotoSphere.Placement) {
    companion object {
        /** Null if the picture is not a panorama. */
        fun open(resolver: ContentResolver, uri: Uri): PanoramaFile? {
            fun <T> read(use: (InputStream) -> T) =
                (resolver.openInputStream(uri) ?: throw IOException("The file could not be opened")).use(use)
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            read { BitmapFactory.decodeStream(it, null, size) }
            val placement = PhotoSphere.read(read(::head), size.outWidth, size.outHeight) ?: return null
            // A full sphere takes about 135 MB. If the phone cannot spare that, half the size still looks good.
            for (shrink in listOf(1, 2, 4)) {
                try {
                    val options = BitmapFactory.Options().apply { inSampleSize = shrink }
                    val bitmap = read { BitmapFactory.decodeStream(it, null, options) } ?: throw IOException("The picture could not be read")
                    return PanoramaFile(bitmap, placement)
                } catch (e: OutOfMemoryError) {
                    continue
                }
            }
            throw IOException("The phone has too little free memory")
        }

        private fun head(input: InputStream): ByteArray {
            val bytes = ByteArray(PhotoSphere.HEAD_BYTES)
            var size = 0
            while (size < bytes.size) {
                val more = input.read(bytes, size, bytes.size - size)
                if (more < 0) break
                size += more
            }
            return bytes.copyOf(size)
        }
    }
}
