package io.github.sagnikdas53.sideeye

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import io.github.sagnikdas53.sideeye.pano.CaptureGuide
import io.github.sagnikdas53.sideeye.pano.Rotation
import io.github.sagnikdas53.sideeye.pano.Vec3
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.tan

/** The live 0.6x picture, with a dot in every direction that still needs a shot. */
class CaptureView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {
    private val density = resources.displayMetrics.density
    private val picturePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3 * density
    }
    private var bitmap: Bitmap? = null
    private var sensorOrientation = 90

    /** Half the view angle across the upright phone. */
    private var halfAngleX = 0.68
    private var guide: CaptureGuide? = null
    private var phone: Rotation? = null

    fun setLens(sensorOrientation: Int, halfAngleX: Double) {
        this.sensorOrientation = sensorOrientation
        this.halfAngleX = halfAngleX
    }

    fun showFrame(frame: PreviewFrame) {
        val current = bitmap?.takeIf { it.width == frame.width && it.height == frame.height }
            ?: Bitmap.createBitmap(frame.width, frame.height, Bitmap.Config.ARGB_8888).also { bitmap = it }
        current.setPixels(frame.pixels, 0, frame.width, 0, 0, frame.width, frame.height)
        invalidate()
    }

    /** [phone] turns phone directions into directions of the panorama. */
    fun showGuide(guide: CaptureGuide?, phone: Rotation?) {
        this.guide = guide
        this.phone = phone
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)
        val picture = bitmap ?: return
        val sideways = sensorOrientation % 180 != 0
        val across = (if (sideways) picture.height else picture.width).toFloat()
        val down = (if (sideways) picture.width else picture.height).toFloat()
        val scale = min(width / across, height / down)
        val matrix = Matrix().apply {
            postTranslate(-picture.width / 2f, -picture.height / 2f)
            postRotate(sensorOrientation.toFloat())
            postScale(scale, scale)
            postTranslate(width / 2f, height / 2f)
        }
        canvas.drawBitmap(picture, matrix, picturePaint)
        val guide = guide ?: return
        val phone = phone ?: return
        drawTargets(canvas, guide, phone, across * scale / 2 / tan(halfAngleX).toFloat(), across * scale / 2, down * scale / 2)
    }

    private fun drawTargets(canvas: Canvas, guide: CaptureGuide, phone: Rotation, focal: Float, halfWidth: Float, halfHeight: Float) {
        val cx = width / 2f
        val cy = height / 2f
        val toPhone = phone.inverse()
        val forward = phone * Vec3(0.0, 0.0, -1.0)
        val next = guide.nearest(forward)
        for ((i, target) in guide.targets.withIndex()) {
            val v = toPhone * Vec3.of(target.yaw, target.pitch)
            val visible = v.z < -0.1
            val x = (v.x / -v.z * focal).toFloat()
            val y = (-v.y / -v.z * focal).toFloat()
            if (visible && x in -halfWidth..halfWidth && y in -halfHeight..halfHeight) {
                fill.color = when {
                    guide.isDone(i) -> DONE
                    i == next -> NEXT
                    else -> WAITING
                }
                canvas.drawCircle(cx + x, cy + y, (if (i == next) 14 else 9) * density, fill)
            } else if (i == next) {
                drawArrow(canvas, cx, cy, atan2(-v.y, v.x).toFloat())
            }
        }
        line.color = if (next == null) DONE else Color.WHITE
        canvas.drawCircle(cx, cy, 26 * density, line)
    }

    /** Points from the centre ring towards a dot that is out of view. */
    private fun drawArrow(canvas: Canvas, cx: Float, cy: Float, angle: Float) {
        line.color = NEXT
        val from = 38 * density
        val to = 92 * density
        val tipX = cx + cos(angle) * to
        val tipY = cy + sin(angle) * to
        canvas.drawLine(cx + cos(angle) * from, cy + sin(angle) * from, tipX, tipY, line)
        for (side in listOf(2.5f, -2.5f)) {
            val barb = 16 * density
            canvas.drawLine(tipX, tipY, tipX + cos(angle + side) * barb, tipY + sin(angle + side) * barb, line)
        }
    }

    private companion object {
        val DONE = Color.rgb(76, 175, 80)
        val NEXT = Color.rgb(255, 152, 0)
        val WAITING = Color.argb(200, 255, 255, 255)
    }
}
