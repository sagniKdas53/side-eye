package io.github.sagnikdas53.sideeye

import android.Manifest
import android.app.Application
import android.content.Context
import android.hardware.camera2.CameraManager
import android.view.View
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowCameraCharacteristics

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CameraTestActivityTest {
    private val app: Application = RuntimeEnvironment.getApplication()

    @Test fun asksForTheCameraFirst() {
        val activity = Robolectric.buildActivity(CameraTestActivity::class.java).setup().get()
        activity.findViewById<Button>(R.id.run).performClick()
        val asked = shadowOf(activity).lastRequestedPermission
        assertEquals(listOf(Manifest.permission.CAMERA), asked.requestedPermissions.toList())
    }

    @Test fun reportsAPhoneThatHidesItsWideLens() {
        shadowOf(app).grantPermissions(Manifest.permission.CAMERA)
        val manager = app.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        shadowOf(manager).addCamera("0", ShadowCameraCharacteristics.newCameraCharacteristics())

        val activity = Robolectric.buildActivity(CameraTestActivity::class.java).setup().get()
        val run = activity.findViewById<Button>(R.id.run)
        run.performClick()
        val deadline = System.currentTimeMillis() + 10_000
        while (!run.isEnabled && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
            shadowOf(activity.mainLooper).idle()
        }

        assertTrue(activity.findViewById<TextView>(R.id.status).text.startsWith("This app could not"))
        assertTrue(activity.findViewById<TextView>(R.id.report).text.contains("no 0.6x camera is visible"))
        assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.share).visibility)
    }
}
