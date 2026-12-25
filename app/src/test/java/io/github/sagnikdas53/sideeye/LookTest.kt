package io.github.sagnikdas53.sideeye

import io.github.sagnikdas53.sideeye.pano.PanoramaArea
import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI

class LookTest {
    private fun into(area: PanoramaArea, vertical: Boolean = false) = Look.into(PhotoSphere.Placement(area, vertical))

    @Test fun picturesFollowTheFinger() {
        val look = into(PanoramaArea(4096, 0, 0, 4096, 2048))
        val moved = look.dragged(0.1, 0.1)
        assertTrue("Dragging right shows more of the left", moved.yaw < look.yaw)
        assertTrue("Dragging down shows more of the top", moved.pitch > look.pitch)
    }

    @Test fun aSphereGoesAllTheWayAroundButNotOverTheTop() {
        var look = into(PanoramaArea(4096, 0, 0, 4096, 2048))
        repeat(200) { look = look.dragged(-0.3, 0.3) }
        assertTrue(look.yaw in -PI..PI)
        assertEquals(PI / 2, look.pitch, 1e-9)
    }

    @Test fun staysInsideAPartialView() {
        // A quarter of the way around, in the middle of the sphere.
        var look = into(PanoramaArea(4096, 1536, 768, 1024, 512))
        repeat(200) { look = look.dragged(-0.3, 0.3) }
        assertEquals(PI / 4, look.yaw, 1e-3)
        assertEquals(PI / 8, look.pitch, 1e-3)
    }

    @Test fun aVerticalViewReachesStraightUp() {
        // From straight up down to the horizon.
        var look = into(PanoramaArea(4096, 2048, 768, 1024, 512), vertical = true)
        repeat(200) { look = look.dragged(0.0, 0.3) }
        assertEquals(PI / 2, look.pitch, 1e-3)
        repeat(200) { look = look.dragged(-0.3, -0.3) }
        assertEquals(0.0, look.pitch, 1e-3)
        assertEquals(PI / 8, look.yaw, 1e-3)
    }

    @Test fun zoomingOutRoundsTheView() {
        val start = into(PanoramaArea(4096, 0, 0, 4096, 2048))
        assertEquals(0.0, start.roundness, 0.0)
        val out = start.zoomed(0.01)
        assertEquals(1.0, out.roundness, 0.0)
        assertTrue(out.edge > start.edge && out.edge.isFinite())
    }
}
