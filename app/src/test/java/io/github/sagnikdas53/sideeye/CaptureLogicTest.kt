package io.github.sagnikdas53.sideeye

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class CaptureLogicTest {
    @Test fun pairPickerWaitsForACloseMatch() {
        val picker = PairPicker(watch = 4, giveUp = 100, slackNs = 1)
        listOf(20L, 5, 20, 5).forEach { assertFalse(picker.offer(it)) }
        assertFalse(picker.offer(20))
        assertTrue(picker.offer(6))
    }

    @Test fun pairPickerGivesUpInTheEnd() {
        val picker = PairPicker(watch = 1, giveUp = 3, slackNs = 0)
        assertFalse(picker.offer(1))
        assertFalse(picker.offer(9))
        assertTrue(picker.offer(9))
    }

    @Test fun nv21HandlesPaddingAndInterleavedColour() {
        // A 4x2 picture with 6-byte rows, whose last row has no padding.
        val y = ByteBuffer.wrap(byteArrayOf(1, 2, 3, 4, 0, 0, 5, 6, 7, 8))
        val u = ByteBuffer.wrap(byteArrayOf(11, 0, 12))
        val v = ByteBuffer.wrap(byteArrayOf(21, 0, 22))
        assertArrayEquals(
            byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 21, 11, 22, 12),
            Nv21.pack(4, 2, Nv21.Plane(y, 6, 1), Nv21.Plane(u, 6, 2), Nv21.Plane(v, 6, 2)),
        )
    }

    @Test fun reportPrefersTogetherOverAFasterFallback() {
        val report = Report(
            "phone", emptyList(), emptySet(),
            listOf(
                Attempt(Method.SEPARATE, "a", worked = true, "", 12.0),
                Attempt(Method.ZOOM, "b", worked = true, "", 3.0),
            ),
        )
        assertEquals(Method.SEPARATE, report.best?.method)
        assertTrue(report.verdict.startsWith("Yes"))
    }

    @Test fun reportSaysWhenOnlyTheFallbackWorked() {
        val report = Report(
            "phone", emptyList(), emptySet(),
            listOf(
                Attempt(Method.SEPARATE, "a", worked = false, "refused"),
                Attempt(Method.REOPEN, "a", worked = true, "", 1500.0),
            ),
        )
        assertTrue(report.verdict.startsWith("Not at the same time"))
        assertTrue(report.verdict.contains("1.5 s"))
    }

    @Test fun reportSaysWhetherRawPhotosAreAvailable() {
        val none = Processing(null, PhotoSize(3280, 2464), true, false, true, false)
        assertTrue(none.describe().contains("raw photos no"))
        assertTrue(none.copy(raw = PhotoSize(3280, 2464)).describe().contains("raw photos 3280x2464"))
    }
}
