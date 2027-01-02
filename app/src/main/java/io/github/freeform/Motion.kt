package io.github.freeform

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.RectF
import android.view.Choreographer
import android.view.animation.LinearInterpolator
import kotlin.math.*

fun mix(a: Float, b: Float, f: Float) = a + (b - a) * f

fun sine(t: Float) = sin(t.coerceIn(0f, 1f) * PI * .5).toFloat()

fun friction(d: Float, m: Float): Float {
    val u = min(abs(d) / m, 1f)
    return sign(d) * m * u * (1 - u + u * u / 3)
}

// Unit step response, in seconds. Position and size can settle at different rates.
fun spring(seconds: Float, damping: Float, response: Float): Float {
    val x = seconds * 2 * PI / response
    val b = sqrt(1.0 - damping * damping)
    val tail = if (b == 0.0) 1 + x else cos(x * b) + damping * sin(x * b) / b
    return (1 - exp(-damping * x) * tail).toFloat()
}

fun RectF.interpolate(a: RectF, b: RectF, position: Float, size: Float = position) {
    val cx = mix(a.centerX(), b.centerX(), position)
    val y = mix(a.top, b.top, position)
    val half = mix(a.width(), b.width(), size) * .5f
    set(cx - half, y, cx + half, y + mix(a.height(), b.height(), size))
}

class Motion {
    private var animator: ValueAnimator? = null

    fun stop() {
        animator?.removeAllListeners()
        animator?.cancel()
        animator = null
    }

    fun play(ms: Long, done: () -> Unit = {}, frame: (Float, Boolean) -> Unit) {
        stop()
        animator =
            ValueAnimator.ofFloat(0f, ms / 1000f).apply {
                duration = ms
                interpolator = LinearInterpolator()
                addUpdateListener { frame(it.animatedValue as Float, it.animatedFraction >= 1f) }
                addListener(
                    object : AnimatorListenerAdapter() {
                        override fun onAnimationEnd(animation: Animator) {
                            animator = null
                            done()
                        }
                    }
                )
            }
        animator!!.start()
    }
}

// A changing drag target does not restart the spring at zero velocity on every MOVE.
class Follow(
    private val box: RectF,
    private val baseResponse: Float = .15f,
    private val speedProvider: () -> Float = { 1f },
    private val render: () -> Unit,
) :
    Choreographer.FrameCallback {
    val goal = RectF()
    private val v = FloatArray(4)
    private var last = 0L
    private val choreographer = Choreographer.getInstance()

    fun move(r: RectF) {
        goal.set(r)
        if (last == 0L) {
            last = System.nanoTime()
            choreographer.postFrameCallback(this)
        }
    }

    fun stop() {
        choreographer.removeFrameCallback(this)
        last = 0L
        v.fill(0f)
    }

    override fun doFrame(frameTimeNanos: Long) {
        val response = (baseResponse / speedProvider().coerceIn(0.5f, 2f)).coerceAtLeast(0.05f)
        val frequency = (2 * PI / response).toFloat()
        val stiffness = frequency * frequency
        val damping = 2 * .86f * frequency
        var dt = ((frameTimeNanos - last) * 1e-9f).coerceIn(0f, .064f)
        last = frameTimeNanos
        while (dt > 0) {
            val h = min(dt, .004f)
            fun step(i: Int, p: Float, q: Float): Float {
                v[i] += h * (stiffness * (q - p) - damping * v[i])
                return p + h * v[i]
            }
            box.set(
                step(0, box.left, goal.left),
                step(1, box.top, goal.top),
                step(2, box.right, goal.right),
                step(3, box.bottom, goal.bottom),
            )
            dt -= h
        }
        if (
            v.all { abs(it) < 1 } &&
                abs(goal.width() - box.width()) +
                    abs(goal.top - box.top) +
                    abs(goal.left - box.left) +
                    abs(goal.bottom - box.bottom) < .5f
        ) {
            box.set(goal)
            stop()
        } else choreographer.postFrameCallback(this)
        render()
    }
}
