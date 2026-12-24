package io.github.sagnikdas53.sideeye

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraManager
import android.net.Uri
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import io.github.sagnikdas53.sideeye.pano.BurstMerger
import io.github.sagnikdas53.sideeye.pano.Camera
import io.github.sagnikdas53.sideeye.pano.CaptureGuide
import io.github.sagnikdas53.sideeye.pano.PhoneAxes
import io.github.sagnikdas53.sideeye.pano.PoseHistory
import io.github.sagnikdas53.sideeye.pano.Rotation
import io.github.sagnikdas53.sideeye.pano.Vec3
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Guides the user from dot to dot, takes both pictures at each one, and joins them. */
class CaptureActivity : Activity(), SensorEventListener {
    private lateinit var view: CaptureView
    private lateinit var status: TextView
    private lateinit var mainButton: Button
    private lateinit var shareButton: Button
    private lateinit var detailsButton: Button
    private lateinit var shotsButton: Button
    private lateinit var testButton: Button
    private lateinit var crowd: CheckBox
    private lateinit var result: ImageView
    private lateinit var modes: RadioGroup
    private lateinit var lookButton: Button
    private lateinit var openButton: Button
    private lateinit var progress: JoinProgressView
    private lateinit var sensors: SensorManager

    private val poses = PoseHistory()
    private val writer = Executors.newSingleThreadExecutor()
    private val waitingToSave = AtomicInteger()

    private var cameras: LiveCameras? = null // Set once both cameras deliver pictures.
    private var opening: Thread? = null
    private var pair: LensPair? = null

    /** One capture, from the first dot until its shots are joined. Used on the main thread only. */
    private class Capture(val mode: CaptureMode, val guide: CaptureGuide, val level: Rotation, val folder: File) {
        val shots = mutableListOf<SavedShot>()
        var moments = 0
        var grabbing = false
        var running = true
    }

    private var capture: Capture? = null
    private var joining = false
    private var finished: FinishedPanorama? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_capture)
        view = findViewById(R.id.view)
        status = findViewById(R.id.status)
        mainButton = findViewById(R.id.mainButton)
        shareButton = findViewById(R.id.share)
        detailsButton = findViewById(R.id.details)
        shotsButton = findViewById(R.id.shots)
        testButton = findViewById(R.id.cameraTest)
        crowd = findViewById(R.id.crowd)
        result = findViewById(R.id.result)
        modes = findViewById(R.id.modes)
        lookButton = findViewById(R.id.look)
        openButton = findViewById(R.id.open)
        progress = findViewById(R.id.progress)
        sensors = getSystemService(SensorManager::class.java)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        mainButton.setOnClickListener { onMainButton() }
        shareButton.setOnClickListener { finished?.let { shareFile(it.uri, "image/jpeg", R.string.share_picture) } }
        detailsButton.setOnClickListener { finished?.let { shareText(it.details + "\n\n" + lensReport()) } }
        shotsButton.setOnClickListener {
            finished?.shots?.let { shareFile(it, "application/zip", R.string.share_shots) }
        }
        lookButton.setOnClickListener { finished?.let { view(it.uri) } }
        result.setOnClickListener { finished?.let { view(it.uri) } }
        openButton.setOnClickListener {
            val pick = Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE)
            startActivityForResult(Intent.createChooser(pick, getString(R.string.open_panorama)), OPEN_REQUEST)
        }
        val remembered = getPreferences(MODE_PRIVATE)
        val last = remembered.getString(MODE_KEY, null)
        modes.check((CaptureMode.entries.find { it.name == last } ?: CaptureMode.SPHERE).button)
        modes.setOnCheckedChangeListener { _, _ ->
            remembered.edit().putString(MODE_KEY, mode().name).apply()
            showState()
        }
        testButton.setOnClickListener { startActivity(Intent(this, CameraTestActivity::class.java)) }
        // Shots left over from a capture that was never finished.
        if (savedInstanceState == null) shotsFolder().deleteRecursively()
        showState()
    }

    private fun mode() = CaptureMode.entries.first { it.button == modes.checkedRadioButtonId }

    private fun view(uri: Uri) = startActivity(
        Intent(this, ViewerActivity::class.java).setData(uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
    )

    @Deprecated("The replacement needs a library that this app does not use")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == OPEN_REQUEST && resultCode == RESULT_OK) data?.data?.let(::view)
    }

    override fun onStart() {
        super.onStart()
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
        if (sensor == null) {
            status.setText(R.string.no_motion_sensor)
            return
        }
        sensors.registerListener(this, sensor, SENSOR_PERIOD_US)
        if (hasCameraPermission()) openCameras() else requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_REQUEST)
    }

    override fun onStop() {
        super.onStop()
        sensors.unregisterListener(this)
        // The motion sensor may start again from another direction, so this capture cannot go on.
        capture?.running = false
        closeCameras()
        showState()
    }

    override fun onDestroy() {
        super.onDestroy()
        writer.shutdown()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        if (requestCode == CAMERA_REQUEST && !hasCameraPermission()) status.setText(R.string.permission_needed)
        // When access is given, onStart() may have run already, before the answer.
        if (requestCode == CAMERA_REQUEST && hasCameraPermission()) openCameras()
    }

    private fun hasCameraPermission() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun openCameras() {
        if (cameras != null || opening != null || joining) return
        status.setText(R.string.opening)
        val manager = getSystemService(CameraManager::class.java)
        opening = thread(name = "open-cameras") {
            val self = Thread.currentThread()
            var opened: LiveCameras? = null
            try {
                val plan = LensPlanner.plan(CameraCatalog(manager).lenses())
                val lenses = plan.separate.firstOrNull() ?: throw CaptureException(getString(R.string.no_wide_camera))
                val live = LiveCameras(
                    manager, lenses,
                    onPreview = { frame -> runOnUiThread { if (opening === self || cameras != null) onFrame(frame) } },
                    onFailure = { message -> runOnUiThread { onCameraLost(message) } },
                )
                opened = live
                live.open()
                runOnUiThread {
                    if (opening !== self) {
                        thread { live.close() }
                        return@runOnUiThread
                    }
                    opening = null
                    cameras = live
                    pair = lenses
                    val wide = camera(lenses.wide, live.wideSize)
                    view.setLens(lenses.wide.sensorOrientation, acrossUprightPhone(wide, lenses.wide) / 2)
                    showState()
                }
            } catch (e: Exception) {
                opened?.close()
                runOnUiThread {
                    if (opening !== self) return@runOnUiThread
                    opening = null
                    status.text = getString(R.string.cameras_failed, describe(e))
                }
            }
        }
    }

    private fun closeCameras() {
        opening?.interrupt()
        opening = null
        val live = cameras ?: return
        cameras = null
        thread(name = "close-cameras") { live.close() }
    }

    private fun onCameraLost(message: String) {
        if (cameras == null) return
        capture?.running = false
        closeCameras()
        showState()
        status.text = getString(R.string.cameras_failed, message)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val matrix = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(matrix, event.values)
        poses.add(event.timestamp, PhoneAxes.fromMatrix(matrix))
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit

    private fun onMainButton() {
        val current = capture
        when {
            joining -> Unit
            finished != null -> {
                finished = null
                capture = null
                openCameras()
                showState()
            }
            current == null -> startCapture()
            current.shots.size < MIN_SHOTS -> {
                discard(current)
                openCameras()
                showState()
            }
            else -> join(current)
        }
    }

    private fun startCapture() {
        val lenses = pair ?: return
        val live = cameras ?: return
        val phone = poses.latest() ?: return
        val wide = camera(lenses.wide, live.wideSize)
        val across = acrossUprightPhone(wide, lenses.wide)
        val mode = mode()
        val targets = mode.targets(across, wide.fieldOfViewX + wide.fieldOfViewY - across)
        val folder = File(shotsFolder(), System.currentTimeMillis().toString()).apply { mkdirs() }
        capture = Capture(
            mode, CaptureGuide(targets, if (crowd.isChecked) CROWD_SHOTS else 1, CROWD_PAUSE_NS),
            PhoneAxes.levelTurn((phone * FORWARD).yaw), folder,
        )
        showState()
    }

    private fun onFrame(frame: PreviewFrame) {
        view.showFrame(frame)
        val current = capture
        val time = poses.timeFor(frame.timestampNs)
        val phone = time?.let(poses::at)
        if (current == null || !current.running || phone == null) {
            view.showGuide(null, null)
            return
        }
        val pointing = current.level * phone
        view.showGuide(current.guide, pointing)
        // A burst in the dark is about 140 MB, so let the phone save one before taking the next.
        if (current.grabbing || waitingToSave.get() > 0) return
        val spot = current.guide.spotToShoot(frame.timestampNs, pointing * FORWARD, poses.speedAt(time)) ?: return
        takeShots(current, spot, frame.timestampNs)
    }

    private fun takeShots(current: Capture, spot: Int, fromNs: Long) {
        val live = cameras ?: return
        val lenses = pair ?: return
        current.grabbing = true
        // Later shots of a spot only serve to tell who moved, which the 0.6x lens does alone.
        val wantMain = current.guide.shotsAt(spot) == 0
        live.grab(fromNs, wantMain) { wide, main ->
            waitingToSave.incrementAndGet()
            runOnUiThread {
                current.grabbing = false
                if (capture !== current || !current.running) {
                    waitingToSave.decrementAndGet()
                    return@runOnUiThread
                }
                val moment = current.moments++
                val placed = listOfNotNull(
                    place(current, lenses.wide, WIDE, wide, moment, spot),
                    if (wantMain) place(current, lenses.main, MAIN, main, moment, spot) else null,
                )
                // The hand moved while the pictures were taken, so stay on this dot and try again.
                if (placed.size < (if (wantMain) 2 else 1)) {
                    waitingToSave.decrementAndGet()
                    return@runOnUiThread
                }
                current.guide.took(spot, wide.last().timestampNs)
                getSystemService(Vibrator::class.java).vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK))
                save(current, placed)
                showState()
                if (current.guide.finished) join(current)
            }
        }
    }

    /** Drops blurred pictures from a burst. The first sharp one decides the direction. Null if none is sharp. */
    private fun place(current: Capture, lens: Lens, name: String, burst: List<Shot>, moment: Int, spot: Int): Pair<SavedShot, List<Shot>>? {
        val steady = burst.filter { shot -> poses.timeFor(shot.timestampNs)?.let { poses.speedAt(it) < MAX_BLUR_SPEED } == true }
        val first = steady.firstOrNull() ?: return null
        val phone = poses.timeFor(first.timestampNs)?.let(poses::at) ?: return null
        val rotation = current.level * phone * PhoneAxes.rearCamera(lens.sensorOrientation)
        val file = File(current.folder, "${moment}_$name.jpg")
        return SavedShot(file, name, camera(lens, first.size), rotation, moment, spot, steady.size) to steady
    }

    private fun save(current: Capture, placed: List<Pair<SavedShot, List<Shot>>>) {
        current.shots += placed.map { it.first }
        writer.execute {
            try {
                for ((saved, burst) in placed) {
                    val first = burst.first()
                    val merged = BurstMerger.merge(burst.map { it.nv21 }, first.size.width, first.size.height)
                    Shot(first.size, first.timestampNs, merged).writeJpeg(saved.file, SHOT_QUALITY)
                }
            } catch (e: Exception) {
                placed.forEach { it.first.file.delete() }
                runOnUiThread { status.text = getString(R.string.save_failed, describe(e)) }
            } finally {
                waitingToSave.decrementAndGet()
            }
        }
    }

    private fun join(current: Capture) {
        current.running = false
        joining = true
        closeCameras() // Frees memory for the panorama, and keeps the phone cooler.
        showState()
        val store = PhotoStore(applicationContext)
        progress.start()
        // The writer runs one job at a time, so every shot is on disk before this starts.
        writer.execute {
            val done = try {
                val saved = current.shots.filter { it.file.length() > 0 }
                val made = PanoramaMaker(store).make(saved, current.mode, progress::report)
                Result.success(made)
            } catch (e: Exception) {
                Result.failure(e)
            } catch (e: OutOfMemoryError) {
                Result.failure(e)
            }
            runOnUiThread { onJoined(current, done) }
        }
    }

    private fun onJoined(current: Capture, done: Result<FinishedPanorama>) {
        joining = false
        progress.stop()
        done.onSuccess {
            finished = it
            result.setImageBitmap(it.preview)
            discard(current)
            showState()
        }.onFailure {
            showState()
            status.text = getString(R.string.join_failed, describe(it))
        }
    }

    private fun discard(current: Capture) {
        current.running = false
        capture = null
        current.folder.deleteRecursively()
    }

    private fun showState() {
        val current = capture
        val done = finished
        result.visibility = if (done != null) View.VISIBLE else View.GONE
        shareButton.visibility = result.visibility
        detailsButton.visibility = result.visibility
        shotsButton.visibility = if (done?.shots != null) View.VISIBLE else View.GONE
        val idle = current == null && done == null && !joining
        crowd.visibility = if (idle) View.VISIBLE else View.GONE
        testButton.visibility = crowd.visibility
        modes.visibility = crowd.visibility
        openButton.visibility = crowd.visibility
        lookButton.visibility = result.visibility
        progress.visibility = if (joining) View.VISIBLE else View.GONE
        mainButton.isEnabled = !joining && (cameras != null || current != null || done != null)
        when {
            joining -> {
                mainButton.setText(R.string.joining)
                status.setText(R.string.joining)
            }
            done != null -> {
                mainButton.setText(R.string.new_panorama)
                status.text = getString(R.string.saved_to, PhotoStore.FOLDER)
            }
            current != null -> {
                val enough = current.shots.size >= MIN_SHOTS
                mainButton.setText(if (enough) R.string.finish else R.string.cancel)
                status.text = if (current.running) {
                    getString(R.string.follow_dots, current.guide.spotsDone, current.guide.targets.size)
                } else getString(R.string.capture_stopped)
            }
            else -> {
                mainButton.setText(R.string.start)
                if (cameras != null) status.setText(mode().hint)
            }
        }
    }

    private fun shotsFolder() = File(cacheDir, "shots")

    private fun camera(lens: Lens, size: PhotoSize) = Camera(size.width, size.height, lens.focalPixels(size))

    /** The view angle from left to right when the phone is upright. */
    private fun acrossUprightPhone(camera: Camera, lens: Lens) =
        if (lens.sensorOrientation % 180 == 0) camera.fieldOfViewX else camera.fieldOfViewY

    private fun shareFile(uri: Uri, type: String, title: Int) {
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, getString(title)))
    }

    private fun lensReport() = pair?.let { lenses ->
        listOf(WIDE to lenses.wide, MAIN to lenses.main).joinToString("\n") { (name, lens) ->
            "$name camera #${lens.id}: ${lens.processing?.describe()}"
        }
    }.orEmpty()

    private fun shareText(text: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
        startActivity(Intent.createChooser(send, getString(R.string.share)))
    }

    private companion object {
        const val CAMERA_REQUEST = 1
        const val OPEN_REQUEST = 2
        const val MODE_KEY = "mode"
        const val WIDE = "0.6x"
        const val MAIN = "1x"
        const val MIN_SHOTS = 4 // Two dots, so there is something to join.
        const val CROWD_SHOTS = 3
        const val CROWD_PAUSE_NS = 1_500_000_000L
        const val MAX_BLUR_SPEED = 8.0
        const val SENSOR_PERIOD_US = 10_000
        const val SHOT_QUALITY = 95
        val FORWARD = Vec3(0.0, 0.0, -1.0)
    }
}
