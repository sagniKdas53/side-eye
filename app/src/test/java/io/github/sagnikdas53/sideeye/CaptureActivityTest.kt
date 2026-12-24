package io.github.sagnikdas53.sideeye

import android.Manifest
import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorManager
import android.widget.Button
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowSensor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CaptureActivityTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    @Before fun addMotionSensor() {
        val sensors = app.getSystemService(SensorManager::class.java)
        shadowOf(sensors).addSensor(ShadowSensor.newInstance(Sensor.TYPE_GAME_ROTATION_VECTOR))
    }

    @Test fun asksForTheCameraWhenItOpens() {
        val activity = Robolectric.buildActivity(CaptureActivity::class.java).setup().get()
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), asked.requestedPermissions.toList())
        assertFalse(activity.findViewById<Button>(R.id.mainButton).isEnabled)
    }

    @Test fun explainsWhenThePhoneHasNoUsablePair() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val activity = Robolectric.buildActivity(CaptureActivity::class.java).setup().get()
        val status = activity.findViewById<TextView>(R.id.status)
        val deadline = System.currentTimeMillis() + 10_000
        while (!status.text.contains("does not let the app") && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(activity.mainLooper).idle()
        }
        assertTrue("Status is: ${status.text}", status.text.contains("does not let the app"))
    }

    @Test fun remembersTheKindOfPanorama() {
        val first = Robolectric.buildActivity(CaptureActivity::class.java).setup().get()
        assertEquals(R.id.sphere, first.findViewById<RadioGroup>(R.id.modes).checkedRadioButtonId)
        first.findViewById<RadioButton>(R.id.vertical).performClick()
        val second = Robolectric.buildActivity(CaptureActivity::class.java).setup().get()
        assertEquals(R.id.vertical, second.findViewById<RadioGroup>(R.id.modes).checkedRadioButtonId)
    }

    @Test fun progressListsTheStepsAndNeverGoesBack() {
        val activity = Robolectric.buildActivity(CaptureActivity::class.java).setup().get()
        val view = activity.findViewById<JoinProgressView>(R.id.progress)
        view.start()
        view.report(JoinStep.MATCHING, 0.4f)
        view.report(JoinStep.READING, 0.9f)
        shadowOf(activity.mainLooper).idle()
        val steps = view.findViewById<TextView>(R.id.steps).text.lines()
        view.stop()
        assertEquals(JoinStep.entries.size, steps.size)
        assertTrue(steps[0], steps[0].startsWith("\u2713"))
        assertTrue(steps[1], steps[1].startsWith("\u25B6") && steps[1].endsWith("39%"))
    }
}
