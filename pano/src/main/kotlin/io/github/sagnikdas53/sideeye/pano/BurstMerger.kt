package io.github.sagnikdas53.sideeye.pano

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Merges pictures taken in quick succession into one with less noise. Small hand movements are lined up
 * block by block. Where something moved, the first picture is used alone, so nothing smears.
 *
 * Pictures are NV21: all brightness bytes, then half-size colour in pairs.
 */
object BurstMerger {
    private const val SMALL = 4 // The small copies used to find movement are this much smaller.
    private const val TINY = 4 // And the tiny ones are smaller again by this much.
    private const val TILE = 16 // Tile size in small-copy pixels, so 64 pixels in the picture.
    private const val TINY_REACH = 6
    private const val SMALL_REACH = 3
    private const val FINE_REACH = 3
    private const val LEVELS = 16 // Noise is measured separately for this many brightness levels.

    fun merge(frames: List<ByteArray>, width: Int, height: Int): ByteArray {
        require(frames.isNotEmpty()) { "Nothing to merge" }
        require(width % 2 == 0 && height % 2 == 0 && frames.all { it.size == width * height * 3 / 2 }) { "Wrong picture size" }
        if (frames.size == 1) return frames[0]
        val reference = frames[0]
        val small = Grey.shrink(reference, width, height)
        val tiny = small.shrink()
        val others = frames.drop(1).map { frame ->
            val otherSmall = Grey.shrink(frame, width, height)
            val shifts = findShifts(reference, frame, width, height, small, otherSmall, tiny, otherSmall.shrink())
            Other(frame, shifts)
        }
        val noise = measureNoise(reference, others, width, height)

        val out = ByteArray(reference.size)
        // One strip of blocks at a time. A block is 4 by 4 pixels of brightness and 2 by 2 of colour.
        parallel(height / SMALL + if (height % SMALL == 0) 0 else 1) { by ->
            val sum = IntArray(SMALL * SMALL)
            val colour = IntArray(SMALL * SMALL / 2)
            for (bx in 0 until (width + SMALL - 1) / SMALL) {
                mergeBlock(reference, others, noise, width, height, bx * SMALL, by * SMALL, sum, colour, out)
            }
        }
        return out
    }

    private class Other(val frame: ByteArray, val shifts: Shifts)

    /** How far each tile of a later picture moved, in full-size pixels. */
    private class Shifts(val columns: Int, val rows: Int, val x: IntArray, val y: IntArray) {
        /** Blends the four nearest tiles, so the picture does not break at tile borders. */
        fun at(values: IntArray, px: Int, py: Int): Int {
            val size = TILE * SMALL
            val tx = ((px + 0.5) / size - 0.5).coerceIn(0.0, columns - 1.0)
            val ty = ((py + 0.5) / size - 0.5).coerceIn(0.0, rows - 1.0)
            val x0 = min(tx.toInt(), max(0, columns - 2))
            val y0 = min(ty.toInt(), max(0, rows - 2))
            val x1 = min(x0 + 1, columns - 1)
            val y1 = min(y0 + 1, rows - 1)
            val fx = tx - x0
            val fy = ty - y0
            val top = values[y0 * columns + x0] * (1 - fx) + values[y0 * columns + x1] * fx
            val bottom = values[y1 * columns + x0] * (1 - fx) + values[y1 * columns + x1] * fx
            return floor(top * (1 - fy) + bottom * fy + 0.5).toInt()
        }
    }

    private fun mergeBlock(
        reference: ByteArray, others: List<Other>, noise: FloatArray, width: Int, height: Int,
        left: Int, top: Int, sum: IntArray, colour: IntArray, out: ByteArray,
    ) {
        val w = min(SMALL, width - left)
        val h = min(SMALL, height - top)
        val colourStart = width * height
        var mean = 0
        for (y in 0 until h) for (x in 0 until w) {
            val value = reference[(top + y) * width + left + x].toInt() and 255
            sum[y * SMALL + x] = value * WHOLE
            mean += value
        }
        for (y in 0 until h / 2) for (x in 0 until w) {
            colour[y * SMALL + x] = (reference[colourStart + (top / 2 + y) * width + left + x].toInt() and 255) * WHOLE
        }
        val sigma = noise[mean / (w * h) * LEVELS / 256]
        // The average of a block varies much less than a pixel does, so real change stands out.
        val calm = 2.5f * sigma * sqrt(2f / (w * h)) + 1f
        var total = WHOLE
        for (other in others) {
            val sx = other.shifts.at(other.shifts.x, left, top)
            val sy = other.shifts.at(other.shifts.y, left, top)
            if (left + sx < 0 || top + sy < 0 || left + sx + w > width || top + sy + h > height) continue
            var otherMean = 0
            var difference = 0
            for (y in 0 until h) for (x in 0 until w) {
                val a = reference[(top + y) * width + left + x].toInt() and 255
                val b = other.frame[(top + sy + y) * width + left + sx + x].toInt() and 255
                otherMean += b
                difference += abs(a - b)
            }
            val shift = abs(otherMean - mean).toFloat() / (w * h)
            // Detail that is out of place changes the pixels more than their average.
            val rough = difference.toFloat() / (w * h) / (1.13f * sigma + 1f)
            val weight = (WHOLE * min(fade(shift / calm), fade(rough / 1.6f))).toInt()
            if (weight == 0) continue
            total += weight
            for (y in 0 until h) for (x in 0 until w) {
                sum[y * SMALL + x] += weight * (other.frame[(top + sy + y) * width + left + sx + x].toInt() and 255)
            }
            // Colour comes in pairs, so its place has to stay on an even column.
            val cx = left + Math.floorDiv(sx + 1, 2) * 2
            val cy = top / 2 + Math.floorDiv(sy + 1, 2)
            for (y in 0 until h / 2) for (x in 0 until w) {
                val row = (cy + y).coerceIn(0, height / 2 - 1)
                val column = if (cx < 0) x else min(cx, width - w) + x
                colour[y * SMALL + x] += weight * (other.frame[colourStart + row * width + column].toInt() and 255)
            }
        }
        for (y in 0 until h) for (x in 0 until w) {
            out[(top + y) * width + left + x] = ((sum[y * SMALL + x] + total / 2) / total).toByte()
        }
        for (y in 0 until h / 2) for (x in 0 until w) {
            out[colourStart + (top / 2 + y) * width + left + x] = ((colour[y * SMALL + x] + total / 2) / total).toByte()
        }
    }

    private const val WHOLE = 64

    /** 1 up to 1, then falling to 0 at 2. */
    private fun fade(ratio: Float) = (2f - ratio).coerceIn(0f, 1f)

    private fun findShifts(
        a: ByteArray, b: ByteArray, width: Int, height: Int, smallA: Grey, smallB: Grey, tinyA: Grey, tinyB: Grey,
    ): Shifts {
        // First the movement of the whole picture, then of each tile around that.
        val whole = search(tinyA, tinyB, 0, 0, tinyA.width, tinyA.height, 0, 0, TINY_REACH, 1)
        val columns = max(1, smallA.width / TILE)
        val rows = max(1, smallA.height / TILE)
        val shifts = Shifts(columns, rows, IntArray(columns * rows), IntArray(columns * rows))
        val fullA = Grey(width, height, a)
        val fullB = Grey(width, height, b)
        parallel(rows) { row ->
            for (column in 0 until columns) {
                val left = column * TILE
                val top = row * TILE
                val near = search(smallA, smallB, left, top, TILE, TILE, whole.first * TINY, whole.second * TINY, SMALL_REACH, 1)
                val size = TILE * SMALL
                val exact = search(fullA, fullB, left * SMALL, top * SMALL, size, size, near.first * SMALL, near.second * SMALL, FINE_REACH, 3)
                shifts.x[row * columns + column] = exact.first
                shifts.y[row * columns + column] = exact.second
            }
        }
        return shifts
    }

    /** Finds the shift at which an area of [b] looks most like [a]. A tie goes to the smaller change. */
    private fun search(
        a: Grey, b: Grey, left: Int, top: Int, w: Int, h: Int, startX: Int, startY: Int, reach: Int, step: Int,
    ): Pair<Int, Int> {
        var best = Float.MAX_VALUE
        var found = startX to startY
        for (dy in -reach..reach) for (dx in -reach..reach) {
            val sx = startX + dx
            val sy = startY + dy
            val x0 = max(left, -sx)
            val y0 = max(top, -sy)
            val x1 = minOf(left + w, a.width, b.width - sx)
            val y1 = minOf(top + h, a.height, b.height - sy)
            if ((x1 - x0) * 2 < w || (y1 - y0) * 2 < h) continue
            var sum = 0L
            var count = 0
            for (y in y0 until y1 step step) {
                val rowA = y * a.width
                val rowB = (y + sy) * b.width + sx
                for (x in x0 until x1 step step) {
                    sum += abs((a.data[rowA + x].toInt() and 255) - (b.data[rowB + x].toInt() and 255))
                    count++
                }
            }
            val score = sum.toFloat() / count + 0.01f * (abs(dx) + abs(dy))
            if (score < best) {
                best = score
                found = sx to sy
            }
        }
        return found
    }

    /** The typical size of random differences at each brightness, measured between the pictures themselves. */
    private fun measureNoise(reference: ByteArray, others: List<Other>, width: Int, height: Int): FloatArray {
        val counts = Array(LEVELS) { IntArray(256) }
        for (other in others) for (y in 2 until height step 11) for (x in 2 until width step 7) {
            val ox = x + other.shifts.at(other.shifts.x, x, y)
            val oy = y + other.shifts.at(other.shifts.y, x, y)
            if (ox !in 0 until width || oy !in 0 until height) continue
            val a = reference[y * width + x].toInt() and 255
            val b = other.frame[oy * width + ox].toInt() and 255
            counts[(a + b) / 2 * LEVELS / 256][abs(a - b)]++
        }
        fun typical(count: IntArray): Float {
            val total = count.sum()
            if (total < 200) return -1f
            var seen = 0
            val median = count.indexOfFirst { n ->
                seen += n
                seen * 2 >= total
            }
            // Whole numbers hide small differences, so assume a little noise even when the median is 0.
            return max(median.toFloat(), 0.5f) * 1.4826f / sqrt(2f)
        }
        // A brightness seen mostly on something that moves would look very noisy, so no level may stand out far.
        val overall = typical(IntArray(256) { i -> counts.sumOf { it[i] } })
        val sigma = FloatArray(LEVELS) { min(typical(counts[it]), 2 * overall) }
        // Levels that hardly occur take the value of the nearest one that does.
        return FloatArray(LEVELS) { level ->
            (0 until LEVELS).filter { sigma[it] > 0 }.minByOrNull { abs(it - level) }?.let { sigma[it] } ?: 1f
        }
    }

    private class Grey(val width: Int, val height: Int, val data: ByteArray) {
        fun shrink(): Grey = shrink(data, width, height)

        companion object {
            fun shrink(data: ByteArray, width: Int, height: Int): Grey {
                val w = width / SMALL
                val h = height / SMALL
                val out = ByteArray(w * h)
                parallel(h) { y ->
                    for (x in 0 until w) {
                        var sum = 0
                        for (dy in 0 until SMALL) for (dx in 0 until SMALL) {
                            sum += data[(y * SMALL + dy) * width + x * SMALL + dx].toInt() and 255
                        }
                        out[y * w + x] = ((sum + SMALL * SMALL / 2) / (SMALL * SMALL)).toByte()
                    }
                }
                return Grey(w, h, out)
            }
        }
    }
}
