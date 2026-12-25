package io.github.sagnikdas53.sideeye.pano

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class GuideTest {
    private fun same(a: Vec3, b: Vec3) = assertEquals(0.0, (a - b).length, 1e-9)

    @Test fun picturesFromAnUprightPhoneAreTheRightWayUp() {
        // The usual rear camera is mounted sideways: the picture's left edge is at the top of the phone.
        val axes = PhoneAxes.rearCamera(90)
        same(Vec3(0.0, 1.0, 0.0), axes * Vec3(-1.0, 0.0, 0.0))
        same(Vec3(1.0, 0.0, 0.0), axes * Vec3(0.0, -1.0, 0.0))
        same(Vec3(0.0, 0.0, -1.0), axes * Vec3(0.0, 0.0, 1.0))
        same(Vec3(0.0, 1.0, 0.0), PhoneAxes.rearCamera(0) * Vec3(0.0, -1.0, 0.0))
    }

    @Test fun startingDirectionBecomesZero() {
        assertEquals(0.0, (PhoneAxes.levelTurn(1.2) * Vec3.of(1.2, 0.3)).yaw, 1e-9)
        assertEquals(0.5, (PhoneAxes.levelTurn(1.2) * Vec3.of(1.7, 0.3)).yaw, 1e-9)
    }

    @Test fun historyFillsInBetweenReadings() {
        val history = PoseHistory()
        for (i in 0..20) history.add(i * 20_000_000L, Rotation.around(Vec3(0.0, 0.0, i * 0.01)))
        assertEquals(0.095, history.at(190_000_000L)!!.toVector().z, 1e-9)
        assertEquals(degrees(0.5), history.speedAt(300_000_000L), 1e-6)
        assertNull(history.at(900_000_000L))
    }

    @Test fun shootsOnlyWhenSteadyAndOnTarget() {
        val guide = CaptureGuide(listOf(Target(0.0, 0.0), Target(1.0, 0.0)))
        assertNull("Still moving", guide.spotToShoot(Vec3.of(0.0, 0.0), 20.0))
        assertNull("Not there yet", guide.spotToShoot(Vec3.of(0.3, 0.0), 0.0))
        assertEquals(0, guide.spotToShoot(Vec3.of(0.02, 0.02), 1.0))
        guide.took(0)
        assertNull("Already have this one", guide.spotToShoot(Vec3.of(0.0, 0.0), 0.0))
        assertEquals(1, guide.nearest(Vec3.of(0.0, 0.0)))
        guide.took(1)
        assertTrue(guide.finished)
        assertNull(guide.nearest(Vec3.of(0.0, 0.0)))
    }

    @Test fun looksAgainBetweenTheFirstDotsAtTheHeightOfPeople() {
        val sphere = ShotPlan.sphere(radians(76.0), radians(96.0))
        val row = sphere.filter { it.pitch == 0.0 }
        val again = ShotPlan.secondLook(sphere)
        assertEquals(row.size, again.size)
        for (target in again) {
            assertEquals(0.0, target.pitch, 0.0)
            val nearest = row.minOf { Vec3.of(it.yaw, 0.0).angleTo(Vec3.of(target.yaw, 0.0)) }
            assertEquals(PI / row.size, nearest, 1e-9)
        }
        val column = ShotPlan.secondLook(ShotPlan.vertical(radians(96.0)))
        assertEquals(2, column.size)
        assertTrue(column.all { it.yaw == 0.0 })
    }

    @Test fun tagsAJpegWithoutChangingThePicture() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3)
        val tagged = PhotoSphere.tag(jpeg, PanoramaArea(4096, 4000, 512, 1000, 800))
        val length = (tagged[4].toInt() and 255 shl 8) or (tagged[5].toInt() and 255)
        assertEquals(listOf<Byte>(1, 2, 3), tagged.drop(4 + length))
        val text = String(tagged, Charsets.ISO_8859_1)
        assertTrue(text.contains("CroppedAreaLeftPixels=\"1548\""))
        assertTrue(text.contains("FullPanoHeightPixels=\"2048\""))
    }

    @Test fun rowsAndColumnsOverlapAndReachTheirEnds() {
        val row = ShotPlan.horizontal(radians(80.0))
        assertTrue(row.all { it.pitch == 0.0 })
        assertTrue("Dots are ${row.size}", 360.0 / row.size <= 80 * 0.6)
        val column = ShotPlan.vertical(radians(96.0))
        assertTrue(column.all { it.yaw == 0.0 })
        assertEquals(PI / 2, column.maxOf { it.pitch }, 1e-9)
        assertTrue("The lowest dot looks at the ground", column.minOf { it.pitch } < radians(-40.0))
    }

    @Test fun findsWhereATaggedPictureLies() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte())
        val area = PanoramaArea(4096, 300, 512, 1000, 800)
        for (vertical in listOf(false, true)) {
            assertEquals(PhotoSphere.Placement(area, vertical), PhotoSphere.read(PhotoSphere.tag(jpeg, area, vertical), 1000, 800))
        }
        assertEquals(PanoramaArea(4120, 0, 0, 4120, 2060), PhotoSphere.read(jpeg, 4120, 2060)?.area)
        assertEquals(null, PhotoSphere.read(jpeg, 4000, 3000))
    }

    @Test fun findsTheLargestFilledRectangle() {
        val rows = listOf("..###..", ".######", "#######", "...#...").map { row -> BooleanArray(row.length) { row[it] == '#' } }
        assertEquals(listOf(1, 1, 7, 3), largestRectangle(rows.toTypedArray()))
        assertEquals(null, largestRectangle(arrayOf(BooleanArray(5))))
    }
}
