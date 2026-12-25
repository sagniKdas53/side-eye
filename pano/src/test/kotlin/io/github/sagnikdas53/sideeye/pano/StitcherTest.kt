package io.github.sagnikdas53.sideeye.pano

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

class StitcherTest {
    private val wide = Camera(612, 816, 370.0)
    private val main = Camera(612, 816, 590.0)
    private val random = Random(7)

    private class Truth(val shot: Shot, val rotation: Rotation)

    /** Takes a picture of the made-up world, with the errors a phone would add. */
    private fun shoot(
        lens: String, camera: Camera, truth: Rotation, sensorErrorDegrees: Double, trueFocal: Double,
        moment: Int, spot: Int = moment, bend: Double = 0.0, person: Vec3? = null, room: Vec3? = null,
    ): Truth {
        fun error() = radians(random.nextGaussian() * sensorErrorDegrees)
        val sensed = Rotation.around(Vec3(error(), error(), error())) * truth
        val image = Scene.photograph(
            camera.copy(focal = camera.focal * trueFocal, bend = bend), truth,
            gain = 0.85 + 0.3 * random.nextDouble(), vignette = 0.15, person = person, room = room,
        )
        return Truth(Shot(lens, camera, sensed, moment, spot) { image }, truth)
    }

    /** The largest wrong turn between any two shots. A turn of the whole panorama does not count. */
    private fun worstErrorDegrees(panorama: Panorama, truths: List<Truth>): Double {
        val whole = truths.indices.map { panorama.rotations[it] * truths[it].rotation.inverse() }
        return whole.maxOf { degrees((it * whole[0].inverse()).toVector().length) }
    }

    private fun draw(panorama: Panorama, area: PanoramaArea): RgbImage {
        val image = RgbImage(area.width, area.height)
        panorama.render(area) { x, y, pixels, count -> pixels.copyInto(image.pixels, y * area.width + x, 0, count) }
        return image
    }

    /** The typical difference in brightness between the panorama and the made-up world. */
    private fun colourError(image: RgbImage, area: PanoramaArea, panorama: Panorama, shots: List<Truth>): Double {
        // Compare with the truth, after allowing for one overall turn and one overall brightness.
        val turn = shots[0].rotation * panorama.rotations[0].inverse()
        var sumXY = 0.0
        var sumXX = 0.0
        val pairs = image.pixels.indices.map { i ->
            val truth = Scene.colour(turn * area.direction((i % 1024).toDouble(), (i / 1024).toDouble()))[1]
            val drawn = (image.pixels[i] shr 8 and 255).toDouble()
            sumXY += truth * drawn
            sumXX += drawn * drawn
            truth to drawn
        }
        return sqrt(pairs.map { (t, d) -> (t - d * sumXY / sumXX).let { it * it } }.average())
    }

    /** A phone held in the hands swings around the person, so near walls look different from every side. */
    @Test fun joinsANearRoomWhenThePhoneSwingsAround() {
        val room = Vec3(4.0, 10.0, 3.5)
        val shots = ShotPlan.sphere(wide.fieldOfViewX, wide.fieldOfViewY).flatMapIndexed { moment, target ->
            val pose = Rotation.looking(target.yaw, target.pitch)
            listOf(
                shoot("wide", wide, pose, 0.7, 1.077, moment, room = room),
                shoot("main", main, pose, 0.7, 1.08, moment, room = room),
            )
        }
        val panorama = Stitcher.align(shots.map { it.shot })
        val area = panorama.area(1024)
        val error = colourError(draw(panorama, area), area, panorama, shots)
        // Turning the shots without allowing for the swing leaves more than 100 such places.
        assertTrue("Shots disagree in ${panorama.unsettled.size} places", panorama.unsettled.size < 20)
        assertTrue("Typical colour error is $error of 255", error < 10)
    }

    @Test fun rebuildsAFullSphereFromBothLenses() {
        val shots = ShotPlan.sphere(wide.fieldOfViewX, wide.fieldOfViewY).flatMapIndexed { moment, target ->
            val pose = Rotation.looking(target.yaw, target.pitch)
            listOf(shoot("wide", wide, pose, 1.0, 1.015, moment, bend = -0.04), shoot("main", main, pose, 1.0, 0.99, moment))
        }
        val panorama = Stitcher.align(shots.map { it.shot })
        val worst = worstErrorDegrees(panorama, shots)
        assertTrue("Worst rotation error is $worst degrees", worst < 0.15)
        assertEquals(wide.focal * 1.015, panorama.cameras.first().focal, wide.focal * 0.003)

        assertEquals(-0.04, panorama.cameras.first().bend, 0.005)

        val area = panorama.area(1024)
        assertEquals(PanoramaArea(1024, 0, 0, 1024, 512), area)
        val image = draw(panorama, area)
        val holes = image.pixels.indices.filter { image.pixels[it] == 0 }
        assertTrue("The sphere has ${holes.size} holes, such as ${holes.take(5).map { it % 1024 to it / 1024 }}", holes.isEmpty())

        val error = colourError(image, area, panorama, shots)
        assertTrue("Typical colour error is $error of 255", error < 9)
    }

    /** Rounds of the same three views, with someone standing at the given place in each round, or nobody. */
    private fun crowdedView(people: List<Double?>): Panorama {
        val shots = people.flatMapIndexed { round, yaw ->
            listOf(-0.7, 0.0, 0.7).mapIndexed { i, view ->
                shoot("wide", wide, Rotation.looking(view + 0.05 * round, 0.0), 0.5, 1.0, round * 3 + i, i, person = yaw?.let { Vec3.of(it, -0.1) })
            }
        }
        return Stitcher.align(shots.map { it.shot })
    }

    private fun redPixels(image: RgbImage) = image.pixels.count {
        (it shr 16 and 255) > 150 && (it shr 8 and 255) < 80 && (it and 255) < 80
    }

    private fun redLeft(people: List<Double?>) = crowdedView(people).let { redPixels(draw(it, it.area(1024))) }

    @Test fun removesSomeoneWhoKeepsMoving() {
        assertEquals("With three looks", 0, redLeft(listOf(-0.35, 0.0, 0.35)))
        assertEquals("With two looks", 0, redLeft(listOf(-0.35, 0.0)))
    }

    /** Most shots saw this person in the same place, so counting votes would keep them. */
    @Test fun removesSomeoneWhoStandsStillForMostOfTheTime() {
        assertEquals("Leaves near the end", 0, redLeft(listOf(0.0, 0.0, null)))
        assertEquals("Arrives early and stays", 0, redLeft(listOf(null, 0.0, 0.0)))
    }

    /** The second shot starts in the middle of where the person was, so only half of the scene behind them is known. */
    @Test fun keepsSomeoneWholeAndAsksForAnotherShotWhenTheSceneBehindThemIsHalfKnown() {
        val person = Vec3.of(0.0, -0.1)
        val shots = listOf(
            shoot("wide", wide, Rotation.looking(0.0, 0.0), 0.2, 1.0, 0, person = person),
            shoot("wide", wide, Rotation.looking(wide.fieldOfViewX / 2, 0.0), 0.2, 1.0, 1),
        )
        val panorama = Stitcher.align(shots.map { it.shot })
        val whole = 1024 / 360.0 * 4 * 1024 / 360.0 * 14
        val red = redPixels(draw(panorama, panorama.area(1024)))
        assertTrue("$red of $whole pixels of the person are left", red > 0.9 * whole)
        val nearest = panorama.unsettled.minOf { degrees(Vec3.of(it.yaw, it.pitch).angleTo(person)) }
        assertTrue("The nearest new dot is $nearest degrees away", nearest < 8)
    }

    @Test fun keepsSensorDirectionsWhenThereIsNothingToMatch() {
        val blank = RgbImage(wide.width, wide.height).apply { pixels.fill(0xff8090a0.toInt()) }
        val poses = listOf(Rotation.looking(0.0, 0.0), Rotation.looking(0.6, 0.0))
        val panorama = Stitcher.align(poses.mapIndexed { i, pose -> Shot("wide", wide, pose, i, i) { blank } })
        assertEquals(0, panorama.matchCount)
        for (i in poses.indices) {
            assertEquals(0.0, (panorama.rotations[i] * poses[i].inverse()).toVector().length, 1e-9)
        }
    }

    @Test fun keepsAViewAcrossTheBackInOnePiece() {
        val blank = RgbImage(wide.width, wide.height).apply { pixels.fill(0xff8090a0.toInt()) }
        val poses = listOf(Rotation.looking(PI - 0.3, 0.0), Rotation.looking(-PI + 0.3, 0.0))
        val panorama = Stitcher.align(poses.mapIndexed { i, pose -> Shot("wide", wide, pose, i, i) { blank } })
        val area = panorama.area(1024)
        val expected = (0.6 + wide.fieldOfViewX) / (2 * PI) * 1024
        assertTrue("Width is ${area.width}, expected about $expected", abs(area.width - expected) < 8)
        val image = draw(panorama, area)
        val middle = image.pixels.copyOfRange(area.height / 2 * area.width + 4, area.height / 2 * area.width + area.width - 4)
        assertTrue(middle.all { it == 0xff8090a0.toInt() })
    }
}
