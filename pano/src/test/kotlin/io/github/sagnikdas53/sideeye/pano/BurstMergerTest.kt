package io.github.sagnikdas53.sideeye.pano

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sqrt

class BurstMergerTest {
    private val width = 640
    private val height = 480
    private val camera = Camera(width, height, 500.0)

    /** The made-up world as the camera would deliver it, moved by whole pixels and with noise added. */
    private fun frame(dx: Int, dy: Int, sigma: Double, seed: Long, block: Int? = null): ByteArray {
        val random = Random(seed)
        val out = ByteArray(width * height * 3 / 2)
        for (y in 0 until height) for (x in 0 until width) {
            val inBlock = block != null && x in block until block + 60 && y in 200 until 300
            val rgb = Scene.colour(camera.direction((x - dx).toDouble(), (y - dy).toDouble()))
            val light = if (inBlock) 240.0 else rgb[1] * 0.8
            out[y * width + x] = (light + random.nextGaussian() * sigma).roundToInt().coerceIn(0, 255).toByte()
        }
        for (i in width * height until out.size) out[i] = (128 + random.nextGaussian() * sigma).roundToInt().toByte()
        return out
    }

    private fun error(a: ByteArray, b: ByteArray, range: IntRange) =
        sqrt(range.sumOf { i -> ((a[i].toInt() and 255) - (b[i].toInt() and 255)).let { (it * it).toDouble() } } / range.count())

    @Test fun halvesTheNoiseDespiteHandMovement() {
        val clean = frame(0, 0, 0.0, 0)
        val moves = listOf(0 to 0, 5 to -3, -9 to 4, 14 to 11, 2 to 22, -30 to -6)
        val frames = moves.mapIndexed { i, (dx, dy) -> frame(dx, dy, 12.0, i + 1L) }
        val merged = BurstMerger.merge(frames, width, height)
        val light = 0 until width * height
        val colour = width * height until clean.size
        val before = error(frames[0], clean, light)
        val after = error(merged, clean, light)
        assertTrue("Brightness noise went from $before to $after", after < before * 0.55)
        val colourAfter = error(merged, clean, colour)
        assertTrue("Colour noise went from ${error(frames[0], clean, colour)} to $colourAfter", colourAfter < before * 0.55)
    }

    @Test fun doesNotSmearSomethingThatMoves() {
        val expected = frame(0, 0, 0.0, 0, block = 100)
        val frames = listOf(100, 180, 260, 340).mapIndexed { i, block -> frame(i, 0, 6.0, i + 1L, block) }
        val merged = BurstMerger.merge(frames, width, height)
        val wrong = (0 until width * height).count { abs((merged[it].toInt() and 255) - (expected[it].toInt() and 255)) > 40 }
        assertTrue("$wrong pixels show the block in the wrong place", wrong < 60)
    }

    @Test fun leavesASinglePictureAlone() {
        val one = frame(0, 0, 5.0, 1)
        assertArrayEquals(one, BurstMerger.merge(listOf(one), width, height))
    }
}
