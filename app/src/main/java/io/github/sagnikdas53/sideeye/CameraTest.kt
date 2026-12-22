package io.github.sagnikdas53.sideeye

import android.content.Context
import android.graphics.Bitmap
import android.hardware.camera2.CameraManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class TestOutcome(val report: Report, val mainPhoto: Bitmap?, val widePhoto: Bitmap?)

/** Runs every way of taking the two pictures and keeps the photos from the best one. */
class CameraTest(context: Context) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val store = PhotoStore(context)

    private class Result(val attempt: Attempt, val pair: ShotPair, val lenses: LensPair)

    /** [deviceRotation] is how far the phone is turned clockwise from upright: 0, 90, 180 or 270. */
    fun run(deviceRotation: () -> Int, onProgress: (String) -> Unit): TestOutcome {
        val catalog = CameraCatalog(manager)
        val lenses = catalog.lenses()
        val plan = LensPlanner.plan(lenses)
        val attempts = mutableListOf<Attempt>()
        var best: Result? = null
        var rotation = 0

        fun attempt(method: Method, cameras: String, shown: LensPair, size: String, take: () -> ShotPair): Boolean {
            if (Thread.interrupted()) throw InterruptedException()
            onProgress(method.label)
            val turned = deviceRotation()
            try {
                val pair = take()
                val sameClock = method != Method.SEPARATE || (shown.main.sharedClock && shown.wide.sharedClock)
                val detail = listOf("$size", pair.note, if (sameClock) "" else "timing is approximate")
                    .filter { it.isNotEmpty() }.joinToString()
                val done = Attempt(method, cameras, worked = true, detail, pair.gapMs)
                attempts += done
                val previous = best
                if (previous == null || Report.PREFERENCE.compare(done, previous.attempt) < 0) {
                    best = Result(done, pair, shown)
                    rotation = turned
                }
                return true
            } catch (e: InterruptedException) {
                throw e
            } catch (e: Exception) {
                attempts += Attempt(method, cameras, worked = false, "$size: ${DualCapture.describe(e)}")
                return false
            }
        }

        DualCapture(manager).use { capture ->
            for (target in plan.combined) {
                val (main, wide) = target.pair
                PhotoSizes.choices(main, wide, mustMatch = true).any { (m, w) ->
                    attempt(Method.COMBINED, "#${target.parent.id}: ${main.id}+${wide.id}", target.pair, "$m + $w") {
                        capture.combined(target, m, w)
                    }
                }
            }
            plan.separate.any { pair ->
                PhotoSizes.choices(pair.main, pair.wide, mustMatch = false).any { (m, w) ->
                    attempt(Method.SEPARATE, "#${pair.main.id} and #${pair.wide.id}", pair, "$m + $w") {
                        capture.separate(pair, m, w)
                    }
                }
            }
            plan.zoom?.let { lens ->
                PhotoSizes.largest(lens.yuvSizes, Long.MAX_VALUE)?.let { size ->
                    attempt(Method.ZOOM, "#${lens.id}", LensPair(lens, lens), "$size") { capture.zoom(lens, size) }
                }
            }
            plan.separate.any { pair ->
                val (m, w) = PhotoSizes.choices(pair.main, pair.wide, mustMatch = false).first()
                attempt(Method.REOPEN, "#${pair.main.id} then #${pair.wide.id}", pair, "$m + $w") {
                    capture.reopen(pair, m, w)
                }
            }
        }

        val device = "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (${Build.DISPLAY})"
        val report = Report(device, lenses, catalog.concurrentIds(), attempts)
        val winner = best ?: return TestOutcome(report, null, null)

        onProgress("Saving the photos")
        return try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val main = store.save(
                winner.pair.main, "SideEye_${stamp}_1x.jpg", (winner.lenses.main.sensorOrientation + rotation) % 360,
            )
            val wide = store.save(
                winner.pair.wide, "SideEye_${stamp}_0.6x.jpg", (winner.lenses.wide.sensorOrientation + rotation) % 360,
            )
            TestOutcome(report.copy(savedTo = PhotoStore.FOLDER), main, wide)
        } catch (e: Exception) {
            TestOutcome(report.copy(savedTo = "nowhere: ${DualCapture.describe(e)}"), null, null)
        }
    }
}
