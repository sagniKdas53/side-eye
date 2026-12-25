package io.github.sagnikdas53.sideeye.pano

import java.util.concurrent.atomic.AtomicInteger
import java.util.stream.IntStream
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.roundToInt

/** A picture with one 0xAARRGGBB number per pixel, the same layout as an Android bitmap. */
class RgbImage(val width: Int, val height: Int, val pixels: IntArray = IntArray(width * height)) {
    init {
        require(pixels.size == width * height) { "Expected ${width * height} pixels, got ${pixels.size}" }
    }
}

/** Colour channels as separate numbers, for calculations that need fractions. */
internal class Planes(val width: Int, val height: Int, val channels: Array<FloatArray>) {
    fun sample(channel: Int, x: Double, y: Double): Float = sample(channels[channel], width, height, x, y)

    fun blurred(sigma: Double) = Planes(width, height, Array(3) { blur(channels[it], width, height, sigma) })

    /** For every pixel, what [pick] chooses between it and the four next to it, such as the darkest. */
    fun around(pick: (Float, Float) -> Float) = Planes(width, height, Array(3) { c ->
        val from = channels[c]
        FloatArray(from.size) { i ->
            val x = i % width
            var value = from[i]
            if (x > 0) value = pick(value, from[i - 1])
            if (x < width - 1) value = pick(value, from[i + 1])
            if (i >= width) value = pick(value, from[i - width])
            if (i < from.size - width) value = pick(value, from[i + width])
            value
        }
    })

    fun grey() = GreyImage(width, height, FloatArray(width * height) {
        0.299f * channels[0][it] + 0.587f * channels[1][it] + 0.114f * channels[2][it]
    })

    companion object {
        /**
         * Shrinks by averaging areas, so fine detail does not turn into false patterns. Pixels on the border
         * of two areas count partly for each. Rounding them to one side would shift the picture slightly,
         * which is enough to spoil the alignment.
         */
        fun shrink(image: RgbImage, width: Int, height: Int): Planes {
            val across = Areas(image.width, width)
            val down = Areas(image.height, height)
            val out = Array(3) { FloatArray(width * height) }
            parallel(height) { y ->
                val row = FloatArray(image.width * 3)
                for (sy in down.first[y]..down.last[y]) {
                    val weight = down.weight(y, sy)
                    for (x in 0 until image.width) {
                        val p = image.pixels[sy * image.width + x]
                        row[3 * x] += weight * (p shr 16 and 255)
                        row[3 * x + 1] += weight * (p shr 8 and 255)
                        row[3 * x + 2] += weight * (p and 255)
                    }
                }
                for (x in 0 until width) for (sx in across.first[x]..across.last[x]) {
                    val weight = across.weight(x, sx)
                    for (c in 0..2) out[c][y * width + x] += weight * row[3 * sx + c]
                }
            }
            return Planes(width, height, out)
        }
    }

    /** Which source pixels each new pixel covers along one side. */
    private class Areas(from: Int, to: Int) {
        private val size = from.toDouble() / to
        val first = IntArray(to) { (it * size).toInt() }
        val last = IntArray(to) { (ceil((it + 1) * size - 1e-6).toInt() - 1).coerceIn(first[it], from - 1) }

        /** The share of new pixel [at] that comes from source pixel [source]. */
        fun weight(at: Int, source: Int) =
            ((minOf(source + 1.0, (at + 1) * size) - maxOf(source.toDouble(), at * size)) / size).toFloat()
    }
}

internal class GreyImage(val width: Int, val height: Int, val data: FloatArray) {
    fun sample(x: Double, y: Double): Float = sample(data, width, height, x, y)

    fun blurred(sigma: Double) = GreyImage(width, height, blur(data, width, height, sigma))

    fun shrink(factor: Int): GreyImage {
        val w = width / factor
        val h = height / factor
        return GreyImage(w, h, FloatArray(w * h) { i ->
            var sum = 0f
            for (dy in 0 until factor) for (dx in 0 until factor) {
                sum += data[(i / w * factor + dy) * width + i % w * factor + dx]
            }
            sum / (factor * factor)
        })
    }
}

/** Smooth lookup between pixels. Positions outside the picture take the nearest edge. */
private fun sample(data: FloatArray, width: Int, height: Int, x: Double, y: Double): Float {
    val cx = x.coerceIn(0.0, width - 1.0)
    val cy = y.coerceIn(0.0, height - 1.0)
    val x0 = minOf(cx.toInt(), width - 2)
    val y0 = minOf(cy.toInt(), height - 2)
    val fx = (cx - x0).toFloat()
    val fy = (cy - y0).toFloat()
    val i = y0 * width + x0
    val top = data[i] + (data[i + 1] - data[i]) * fx
    val bottom = data[i + width] + (data[i + width + 1] - data[i + width]) * fx
    return top + (bottom - top) * fy
}

internal fun blur(data: FloatArray, width: Int, height: Int, sigma: Double): FloatArray {
    val radius = (sigma * 3).roundToInt().coerceAtLeast(1)
    val kernel = FloatArray(2 * radius + 1) { exp(-(it - radius) * (it - radius) / (2 * sigma * sigma)).toFloat() }
    val total = kernel.sum()
    for (i in kernel.indices) kernel[i] /= total
    val across = FloatArray(data.size)
    parallel(height) { y ->
        for (x in 0 until width) {
            var sum = 0f
            for (k in -radius..radius) sum += kernel[k + radius] * data[y * width + (x + k).coerceIn(0, width - 1)]
            across[y * width + x] = sum
        }
    }
    val out = FloatArray(data.size)
    parallel(height) { y ->
        for (k in -radius..radius) {
            val row = (y + k).coerceIn(0, height - 1) * width
            for (x in 0 until width) out[y * width + x] += kernel[k + radius] * across[row + x]
        }
    }
    return out
}

/** Reports progress from work that runs on several threads. */
internal class Counter(private val total: Int, private val report: (Float) -> Unit) {
    private val done = AtomicInteger()
    fun tick() = report(done.incrementAndGet().toFloat() / total)
}

internal fun parallel(count: Int, action: (Int) -> Unit) = IntStream.range(0, count).parallel().forEach(action)
