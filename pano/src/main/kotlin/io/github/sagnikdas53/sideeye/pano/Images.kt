package io.github.sagnikdas53.sideeye.pano

import java.util.stream.IntStream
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

    fun grey() = GreyImage(width, height, FloatArray(width * height) {
        0.299f * channels[0][it] + 0.587f * channels[1][it] + 0.114f * channels[2][it]
    })

    companion object {
        /** Shrinks by averaging whole areas, so fine detail does not turn into false patterns. */
        fun shrink(image: RgbImage, width: Int, height: Int): Planes {
            val out = Array(3) { FloatArray(width * height) }
            parallel(height) { y ->
                val y0 = (y.toLong() * image.height / height).toInt()
                val y1 = maxOf(y0 + 1, ((y + 1L) * image.height / height).toInt())
                for (x in 0 until width) {
                    val x0 = (x.toLong() * image.width / width).toInt()
                    val x1 = maxOf(x0 + 1, ((x + 1L) * image.width / width).toInt())
                    var r = 0L
                    var g = 0L
                    var b = 0L
                    for (sy in y0 until y1) for (sx in x0 until x1) {
                        val p = image.pixels[sy * image.width + sx]
                        r += p shr 16 and 255
                        g += p shr 8 and 255
                        b += p and 255
                    }
                    val n = ((y1 - y0) * (x1 - x0)).toFloat()
                    out[0][y * width + x] = r / n
                    out[1][y * width + x] = g / n
                    out[2][y * width + x] = b / n
                }
            }
            return Planes(width, height, out)
        }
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

internal fun parallel(count: Int, action: (Int) -> Unit) = IntStream.range(0, count).parallel().forEach(action)
