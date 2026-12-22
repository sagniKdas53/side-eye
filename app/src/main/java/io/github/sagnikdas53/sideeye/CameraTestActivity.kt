package io.github.sagnikdas53.sideeye

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.OrientationEventListener
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import kotlin.concurrent.thread

class CameraTestActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var runButton: Button
    private lateinit var shareButton: Button
    private lateinit var photos: View
    private lateinit var reportText: TextView
    private lateinit var orientation: OrientationEventListener

    @Volatile private var deviceRotation = 0
    private var worker: Thread? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_camera_test)
        status = findViewById(R.id.status)
        runButton = findViewById(R.id.run)
        shareButton = findViewById(R.id.share)
        photos = findViewById(R.id.photos)
        reportText = findViewById(R.id.report)
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees != ORIENTATION_UNKNOWN) deviceRotation = (degrees + 45) / 90 * 90 % 360
            }
        }
        runButton.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) startTest()
            else requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
        }
        shareButton.setOnClickListener { share() }
    }

    override fun onResume() {
        super.onResume()
        orientation.enable()
    }

    override fun onStop() {
        super.onStop()
        orientation.disable()
        // Android takes the camera away in the background, so the results would mean nothing.
        worker?.let {
            it.interrupt()
            worker = null
            finishTest(getString(R.string.interrupted))
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        if (requestCode != CAMERA_REQUEST || grantResults.isEmpty()) return
        if (grantResults[0] == PackageManager.PERMISSION_GRANTED) startTest()
        else status.setText(R.string.permission_needed)
    }

    private fun startTest() {
        if (worker != null) return
        runButton.isEnabled = false
        status.setText(R.string.running)
        shareButton.visibility = View.GONE
        photos.visibility = View.GONE
        reportText.text = ""
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val test = CameraTest(applicationContext)
        worker = thread(name = "camera-test") {
            val self = Thread.currentThread()
            // Ignores anything that arrives after the user has left or started another run.
            fun show(action: () -> Unit) = runOnUiThread { if (worker === self) action() }
            try {
                val outcome = test.run({ deviceRotation }) { step ->
                    show { status.text = "${getString(R.string.running)} $step" }
                }
                show { showOutcome(outcome) }
            } catch (e: InterruptedException) {
                // onStop() has already told the user.
            } catch (e: Exception) {
                show { finishTest("The test failed: ${describe(e)}") }
            }
        }
    }

    private fun showOutcome(outcome: TestOutcome) {
        finishTest(outcome.report.verdict)
        reportText.text = outcome.report.text()
        shareButton.visibility = View.VISIBLE
        if (outcome.mainPhoto != null && outcome.widePhoto != null) {
            findViewById<ImageView>(R.id.mainPhoto).setImageBitmap(outcome.mainPhoto)
            findViewById<ImageView>(R.id.widePhoto).setImageBitmap(outcome.widePhoto)
            photos.visibility = View.VISIBLE
        }
    }

    private fun finishTest(message: String) {
        worker = null
        status.text = message
        runButton.isEnabled = true
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    private fun share() {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, reportText.text.toString())
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private companion object {
        const val CAMERA_REQUEST = 1
    }
}
