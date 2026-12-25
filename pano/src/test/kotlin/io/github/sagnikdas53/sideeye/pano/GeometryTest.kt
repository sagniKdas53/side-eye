package io.github.sagnikdas53.sideeye.pano

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class GeometryTest {
    private fun same(a: Vec3, b: Vec3) = assertEquals(0.0, (a - b).length, 1e-9)

    @Test fun cameraLooksWhereItIsTold() {
        val pose = Rotation.looking(0.7, 0.4)
        same(Vec3.of(0.7, 0.4), pose * Vec3(0.0, 0.0, 1.0))
        assertTrue("The top of the picture should be up", (pose * Vec3(0.0, -1.0, 0.0)).z > 0)
        assertTrue("The right of the picture should be to the right", (pose * Vec3(0.1, 0.0, 1.0)).yaw > 0.7)
    }

    @Test fun bentLensSeesAndDrawsTheSamePlace() {
        val camera = Camera(3280, 2464, 1497.0, bend = -0.06)
        for ((x, y) in listOf(0.0 to 0.0, 1639.5 to 1231.5, 3000.0 to 200.0)) {
            val d = camera.direction(x, y)
            assertEquals(x, d.x / d.z * camera.reach(d) + camera.centreX, 0.01)
            assertEquals(y, d.y / d.z * camera.reach(d) + camera.centreY, 0.01)
        }
    }

    @Test fun rotationSurvivesARoundTrip() {
        val v = Vec3(0.3, -0.2, 0.5)
        same(v, Rotation.around(v).toVector())
        same(v, Rotation.around(v).inverse() * (Rotation.around(v) * v))
    }

    @Test fun findsTheTurnBetweenTwoPairs() {
        val turn = Rotation.around(Vec3(0.2, 0.9, -0.4))
        val a = Vec3.of(0.1, 0.2)
        val b = Vec3.of(1.0, -0.3)
        same(turn * Vec3.of(2.0, 1.0), Rotation.between(a, b, turn * a, turn * b) * Vec3.of(2.0, 1.0))
    }

    @Test fun solvesOverdeterminedEquations() {
        val system = LeastSquares(2)
        system.add(intArrayOf(0, 1), doubleArrayOf(1.0, 1.0), 3.0, 1.0)
        system.add(intArrayOf(0, 1), doubleArrayOf(1.0, -1.0), 1.0, 2.0)
        system.add(intArrayOf(1), doubleArrayOf(2.0), 2.0, 5.0)
        assertArrayEquals(doubleArrayOf(2.0, 1.0), system.solve(), 1e-9)
    }

    @Test fun spherePlanLeavesNoGaps() {
        for ((x, y) in listOf(79.0 to 95.0, 55.0 to 69.0)) {
            val camera = Camera(1000, (1000 * kotlin.math.tan(radians(y / 2)) / kotlin.math.tan(radians(x / 2))).toInt(),
                500 / kotlin.math.tan(radians(x / 2)))
            val poses = ShotPlan.sphere(radians(x), radians(y)).map { Rotation.looking(it.yaw, it.pitch).inverse() }
            for (row in 0 until 90) for (column in 0 until 180) {
                val d = Vec3.of(column * PI / 90, (row - 44.5) * PI / 90)
                assertTrue("Gap at $d", poses.any {
                    val v = it * d
                    v.z > 0 && abs(v.x / v.z * camera.focal) < 500 && abs(v.y / v.z * camera.focal) < camera.height / 2
                })
            }
        }
    }
}
