package io.github.sagnikdas53.sideeye

import android.graphics.Bitmap
import android.graphics.Color
import io.github.sagnikdas53.sideeye.pano.Camera
import io.github.sagnikdas53.sideeye.pano.PhoneAxes
import io.github.sagnikdas53.sideeye.pano.Rotation
import io.github.sagnikdas53.sideeye.pano.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.Collections
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/** Follows pictures from a simulated phone, through files on disk, to the finished panorama. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanoramaMakerTest {
    @get:Rule val folder = TemporaryFolder()

    /** Blue above the horizon and brown below, with blocks of different brightness to match. */
    private fun scene(d: Vec3): Int {
        val block = (floor(d.x * 25).toInt() * 73856093) xor (floor(d.y * 25).toInt() * 19349663) xor (floor(d.z * 25).toInt() * 83492791)
        val light = 0.6 + 0.4 * ((block xor (block ushr 15)) and 255) / 255.0
        return if (d.z > 0) Color.rgb((60 * light).toInt(), (110 * light).toInt(), (230 * light).toInt())
        else Color.rgb((210 * light).toInt(), (140 * light).toInt(), (60 * light).toInt())
    }

    /** An upright phone facing a yaw: its right side is to the right, and its screen faces back. */
    private fun uprightPhone(yaw: Double) = Rotation.columns(Vec3.of(yaw + Math.PI / 2, 0.0), Vec3(0.0, 0.0, 1.0), Vec3.of(yaw, 0.0) * -1.0)

    private fun shoot(yaw: Double, index: Int, pitch: Double = 0.0): SavedShot {
        val camera = Camera(816, 612, 380.0) // Sideways, as the sensor in a phone is.
        val tilt = Rotation.around(Vec3.of(yaw + Math.PI / 2, 0.0) * pitch)
        val rotation = tilt * uprightPhone(yaw) * PhoneAxes.rearCamera(90)
        val pixels = IntArray(camera.width * camera.height) {
            scene(rotation * camera.direction((it % camera.width).toDouble(), (it / camera.width).toDouble()))
        }
        val file = File(folder.root, "$index.jpg")
        file.outputStream().use {
            Bitmap.createBitmap(pixels, camera.width, camera.height, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.JPEG, 95, it)
        }
        return SavedShot(file, "0.6x", camera, rotation, index, index)
    }

    @Test fun joinsUprightShotsTheRightWayUp() {
        val shots = listOf(-0.6, 0.0, 0.6).mapIndexed { i, yaw -> shoot(yaw, i) }
        val steps = Collections.synchronizedList(mutableListOf<JoinStep>())
        val made = PanoramaMaker(PhotoStore(RuntimeEnvironment.getApplication())).make(shots, CaptureMode.HORIZONTAL) { step, _ -> steps += step }
        assertEquals("Every step reports in", JoinStep.entries.toSet(), steps.toSet())
        val picture = made.preview
        assertNoGaps(picture)
        assertTrue("The view should be wider than tall: ${picture.width}x${picture.height}", picture.width > picture.height * 1.2)
        val sky = picture.getPixel(picture.width / 2, picture.height / 5)
        val ground = picture.getPixel(picture.width / 2, picture.height * 4 / 5)
        assertTrue("Sky should be on top", Color.blue(sky) > Color.red(sky))
        assertTrue("Ground should be below", Color.red(ground) > Color.blue(ground))
        assertTrue(made.details, made.details.contains("motion sensor only: 0"))
        assertNotNull("The shots should be saved for sharing", made.shots)
        assertEquals(1, Regex("0.6x: 3 shots of 816x612").findAll(made.details).count())
    }

    private fun assertNoGaps(picture: Bitmap) {
        for (x in 0 until picture.width) assertTrue("Gap at the edge", picture.getPixel(x, 0) != Color.BLACK && picture.getPixel(x, picture.height - 1) != Color.BLACK)
        for (y in 0 until picture.height) assertTrue("Gap at the edge", picture.getPixel(0, y) != Color.BLACK && picture.getPixel(picture.width - 1, y) != Color.BLACK)
    }

    @Test fun joinsAColumnOfShotsIntoATallPicture() {
        val shots = listOf(-0.7, 0.0, 0.7, Math.PI / 2).mapIndexed { i, pitch -> shoot(0.0, i, pitch) }
        val made = PanoramaMaker(PhotoStore(RuntimeEnvironment.getApplication())).make(shots, CaptureMode.VERTICAL) { _, _ -> }
        val picture = made.preview
        assertTrue("The view should be tall: ${picture.width}x${picture.height}", picture.height > picture.width * 1.5)
        assertNoGaps(picture)
        // The picture starts straight up and keeps the same scale all the way down.
        val step = Math.PI / 2 / 1000
        val perRadian = picture.height / made.placement.area.let { it.width * 2 * Math.PI / it.fullWidth }
        var difference = 0
        for (n in 0 until 1000 step 10) for (side in listOf(-0.3, 0.3)) {
            val up = Math.PI / 2 - n * step
            val expected = scene(Vec3(sin(side), cos(side) * cos(up), cos(side) * sin(up)))
            val drawn = picture.getPixel((picture.width / 2 + side * perRadian).toInt(), ((n * step) * perRadian).toInt())
            difference += maxOf(Math.abs(Color.red(expected) - Color.red(drawn)), Math.abs(Color.blue(expected) - Color.blue(drawn)))
        }
        assertTrue("Typical difference is ${difference / 200} of 255", difference / 200 < 25)
    }
}
