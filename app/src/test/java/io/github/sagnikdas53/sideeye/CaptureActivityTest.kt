package io.github.sagnikdas53.sideeye

import android.Manifest
import android.app.Application
import android.hardware.Sensor
import android.hardware.SensorManager
import android.widget.Button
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
}
