package io.github.sagnikdas53.sideeye

import android.content.Context
import android.graphics.Bitmap
import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import io.github.sagnikdas53.sideeye.pano.PhotoSphere
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.min

/** Shows a panorama from the inside. Drag to look around, pinch to zoom, double tap to go back to the start. */
class SphereView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : GLSurfaceView(context, attrs) {
    private val renderer = SphereRenderer()
    private var start: Look? = null
    private var speedX = 0.0
    private var speedY = 0.0

    /** Called on the drawing thread whenever the picture has to be handed over again with [show]. */
    var onPictureNeeded: () -> Unit = {}

    private val touches = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            speedX = 0.0
            speedY = 0.0
            return true
        }

        override fun onScroll(first: MotionEvent?, now: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!pinches.isInProgress) change { it.dragged(-dx / halfSide(), -dy / halfSide()) }
            return true
        }

        override fun onFling(first: MotionEvent?, last: MotionEvent, vx: Float, vy: Float): Boolean {
            speedX = vx / halfSide() / FRAMES_PER_SECOND
            speedY = vy / halfSide() / FRAMES_PER_SECOND
            postOnAnimation(::glide)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            change { start ?: it }
            return true
        }
    })

    private val pinches = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            change { it.zoomed(detector.scaleFactor.toDouble()) }
            return true
        }
    })

    init {
        setEGLContextClientVersion(3)
        preserveEGLContextOnPause = true
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    /** Shows a picture and takes it over: it is recycled once the graphics chip has it. */
    fun show(bitmap: Bitmap, placement: PhotoSphere.Placement) {
        if (renderer.look == null) {
            start = Look.into(placement)
            renderer.look = start
        }
        queueEvent {
            renderer.load(bitmap, placement)
            bitmap.recycle()
        }
        requestRender()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        pinches.onTouchEvent(event)
        touches.onTouchEvent(event)
        return true
    }

    private fun halfSide() = min(width, height).coerceAtLeast(1) / 2.0

    private fun change(how: (Look) -> Look) {
        renderer.look = renderer.look?.let(how)
        requestRender()
    }

    /** Keeps the picture moving for a moment after a flick. */
    private fun glide() {
        if (abs(speedX) + abs(speedY) < 0.0005) return
        change { it.dragged(speedX, speedY) }
        speedX *= SLOWING
        speedY *= SLOWING
        postOnAnimation(::glide)
    }

    private inner class SphereRenderer : Renderer {
        @Volatile var look: Look? = null
        private var placement: PhotoSphere.Placement? = null
        private var program = 0
        private var width = 1
        private var height = 1

        override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
            placement = null
            program = GLES30.glCreateProgram()
            for ((type, source) in listOf(GLES30.GL_VERTEX_SHADER to SphereShader.VERTEX, GLES30.GL_FRAGMENT_SHADER to SphereShader.FRAGMENT)) {
                val shader = GLES30.glCreateShader(type)
                GLES30.glShaderSource(shader, source)
                GLES30.glCompileShader(shader)
                GLES30.glAttachShader(program, shader)
            }
            GLES30.glBindAttribLocation(program, 0, "corner")
            GLES30.glLinkProgram(program)
            GLES30.glUseProgram(program)
            val corners = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer()
            corners.put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)).position(0)
            GLES30.glVertexAttribPointer(0, 2, GLES30.GL_FLOAT, false, 0, corners)
            GLES30.glEnableVertexAttribArray(0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, IntArray(1).also { GLES30.glGenTextures(1, it, 0) }[0])
            onPictureNeeded()
        }

        override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
            this.width = width
            this.height = height
            GLES30.glViewport(0, 0, width, height)
        }

        fun load(bitmap: Bitmap, placement: PhotoSphere.Placement) {
            val limit = IntArray(1).also { GLES30.glGetIntegerv(GLES30.GL_MAX_TEXTURE_SIZE, it, 0) }[0]
            val longest = maxOf(bitmap.width, bitmap.height)
            val fitting = if (longest <= limit) bitmap else Bitmap.createScaledBitmap(
                bitmap, (bitmap.width.toLong() * limit / longest).toInt(), (bitmap.height.toLong() * limit / longest).toInt(), true,
            )
            GLUtils.texImage2D(GLES30.GL_TEXTURE_2D, 0, fitting, 0)
            if (fitting !== bitmap) fitting.recycle()
            GLES30.glGenerateMipmap(GLES30.GL_TEXTURE_2D)
            // A picture that goes all the way around continues on its other side.
            val round = placement.area.width >= placement.area.fullWidth - 1
            fun edge(goesAround: Boolean) = if (goesAround) GLES30.GL_REPEAT else GLES30.GL_CLAMP_TO_EDGE
            fun set(name: Int, value: Int) = GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, name, value)
            set(GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR_MIPMAP_LINEAR)
            set(GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            set(GLES30.GL_TEXTURE_WRAP_S, edge(round && !placement.vertical))
            set(GLES30.GL_TEXTURE_WRAP_T, edge(round && placement.vertical))
            this.placement = placement
        }

        override fun onDrawFrame(gl: GL10?) {
            GLES30.glClearColor(0f, 0f, 0f, 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT)
            val look = look ?: return
            val placement = placement ?: return
            fun at(name: String) = GLES30.glGetUniformLocation(program, name)
            val short = min(width, height).toFloat()
            GLES30.glUniform2f(at("size"), width / short, height / short)
            GLES30.glUniform2f(at("lens"), look.edge.toFloat(), look.roundness.toFloat())
            val axes = listOf(look.right, look.up, look.forward).flatMap { listOf(it.x.toFloat(), it.y.toFloat(), it.z.toFloat()) }
            GLES30.glUniformMatrix3fv(at("axes"), 1, false, axes.toFloatArray(), 0)
            val area = placement.area
            GLES30.glUniform4f(
                at("area"), area.left.toFloat() / area.fullWidth, area.top.toFloat() / area.fullHeight,
                area.width.toFloat() / area.fullWidth, area.height.toFloat() / area.fullHeight,
            )
            GLES30.glUniform1i(at("vertical"), if (placement.vertical) 1 else 0)
            GLES30.glDrawArrays(GLES30.GL_TRIANGLE_STRIP, 0, 4)
        }
    }

    private companion object {
        const val FRAMES_PER_SECOND = 60.0
        const val SLOWING = 0.94
    }
}

/** For every pixel of the screen, finds the direction it looks in and the place of that direction in the picture. */
object SphereShader {
    const val VERTEX = """#version 300 es
in vec2 corner;
uniform vec2 size;
out vec2 place;
void main() {
    place = corner * size;
    gl_Position = vec4(corner, 0.0, 1.0);
}
"""

    const val FRAGMENT = """#version 300 es
precision highp float;
precision highp sampler2D;
in vec2 place;
uniform vec2 lens;
uniform mat3 axes;
uniform vec4 area;
uniform bool vertical;
uniform sampler2D picture;
out vec4 colour;
const float PI = 3.14159265358979;
void main() {
    // The sphere has radius 1, and the eye sits lens.y behind its middle.
    vec2 q = place * lens.x / (1.0 + lens.y);
    float g = 1.0 + dot(q, q);
    float t = (lens.y + sqrt(lens.y * lens.y + g * (1.0 - lens.y * lens.y))) / g;
    vec3 d = axes * vec3(q * t, t - lens.y);
    if (vertical) d = vec3(d.z, d.y, -d.x);
    float x = fract(atan(d.x, d.y) / (2.0 * PI) + 0.5 - area.x) / area.z;
    float y = (0.5 - asin(clamp(d.z, -1.0, 1.0)) / PI - area.y) / area.w;
    // Where the picture closes its circle, x jumps, which would look like a sudden change of size.
    vec2 stepX = vec2(dFdx(x), dFdx(y));
    vec2 stepY = vec2(dFdy(x), dFdy(y));
    stepX.x -= round(stepX.x * area.z) / area.z;
    stepY.x -= round(stepY.x * area.z) / area.z;
    // Towards the top and bottom the picture is stretched sideways, so steps across it count for less.
    float stretch = sqrt(max(0.0, 1.0 - d.z * d.z));
    stepX.x *= stretch;
    stepY.x *= stretch;
    if (x > 1.0 || y < 0.0 || y > 1.0) {
        colour = vec4(0.07, 0.07, 0.07, 1.0);
    } else if (vertical) {
        colour = textureGrad(picture, vec2(y, 1.0 - x), vec2(stepX.y, -stepX.x), vec2(stepY.y, -stepY.x));
    } else {
        colour = textureGrad(picture, vec2(x, y), stepX, stepY);
    }
}
"""
}
