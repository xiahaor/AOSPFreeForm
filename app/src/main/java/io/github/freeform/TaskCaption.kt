package io.github.freeform

import android.graphics.Rect
import android.view.CompositionSamplingListener
import android.view.SurfaceControl
import android.view.SurfaceControl.Transaction
import android.view.WindowInsetsController
import kotlin.math.roundToInt

// The marks sit above the client's own system-bar area.
class TaskCaption(private val task: FloatingTask) {
    private var parent = task.leash

    private fun mark(name: String): SurfaceControl {
        val builder =
            SurfaceControl.Builder()
                .setName("Freeform-${task.id}-$name")
                .setParent(parent)
                .setHidden(true)
        builder.call("setColorLayer")
        return builder.build()
    }

    private val dots = Array(3) { mark("Dot$it") }
    private val bar = mark("Bar")
    private val roots = dots.toList() + bar
    @Volatile private var backdrop: SurfaceControl? = null
    private val reveal = Motion()
    var backdropAlpha = 0f
        private set

    // Finish Shell's reparent immediately. Only the task-local color layer
    // fades, so the new page always draws with the task's final transform.
    fun coverShare(t: Transaction) {
        task.host.transforms[task.id]?.applyTo(t)
        backdrop?.let { layer ->
            val crop = last?.crop ?: Rect(0, 0, task.logical.width(), task.logical.height())
            t.setCrop(layer, crop).setAlpha(layer, backdropAlpha).setLayer(layer, 999_999)
        }
    }

    fun revealShare() {
        if (backdrop == null) return
        reveal.play(200, ::clearShareBackground) { seconds, end ->
            val p = ((seconds - .05f) / .15f).coerceIn(0f, 1f)
            backdropAlpha = if (end) 0f else 1 - p * p * (3 - 2 * p)
            task.render()
        }
    }

    private fun clearShareBackground() {
        val layer = backdrop ?: return
        backdrop = null
        Transaction().use { it.reparent(layer, null).apply() }
        layer.release()
    }

    // Keep the app's progress dialog live, with a stable surface underneath it.
    fun shareBackground() {
        val layer = mark("ShareBackground")
        backdropAlpha = 1f
        backdrop = layer
        val night = task.host.app.resources.configuration.isNightModeActive
        val color = if (night) .15f else .96f
        val crop = last?.crop ?: Rect(0, 0, task.logical.width(), task.logical.height())
        Transaction().use {
            it.call("setColor", layer, floatArrayOf(color, color, color))
            it.setCrop(layer, crop)
                .setAlpha(layer, backdropAlpha)
                .setLayer(layer, -1)
                .setVisibility(layer, true)
                .apply()
        }
    }

    private val fade = Motion()
    private var focused = task.info.focused && task.info.isVisible
    private var level = if (focused) 1f else 0f
    private var dotScale = 1f
    private var dotAlpha = 1f
    private var appearance = -1
    private var last: Transform? = null
    private var barArea: Rect? = null
    private var sampler: CompositionSamplingListener? = null
    private var darkBar: Boolean? = null

    // The app's navigation appearance can differ from the actual background.
    // Sample just the area underneath the handle, excluding the handle itself.
    private fun sampleBar(area: Rect?) {
        if (area == barArea) return
        sampler?.destroy()
        sampler = null
        barArea = area
        if (area == null) return
        val listener = object : CompositionSamplingListener(task.host.app.mainExecutor) {
            override fun onSampleCollected(medianLuma: Float) {
                val dark = medianLuma > .5f
                if (sampler !== this || darkBar == dark) return
                darkBar = dark
                redraw()
            }
        }
        sampler = listener
        CompositionSamplingListener.register(listener, 0, bar, area)
    }

    fun focus(value: Boolean) {
        if (focused == value) return
        if (task.host.config.flyme) {
            focused = value
            level = if (value) 1f else 0f
            return
        }
        focused = value
        val start = level
        fade.play(200) { s, end ->
            level = mix(start, if (value) 1f else 0f, if (end) 1f else sine(s / .2f))
            redraw()
        }
    }

    fun menu(scale: Float, alpha: Float) {
        dotScale = scale
        dotAlpha = alpha
        redraw()
    }

    private fun redraw() {
        val frame = last ?: return
        Transaction().use {
            apply(it, frame)
            it.apply()
        }
    }

    fun hide(t: Transaction) {
        sampleBar(null)
        for (layer in roots) if (layer.isValid) t.setVisibility(layer, false)
    }

    fun apply(t: Transaction, frame: Transform) {
        if (parent !== task.leash) {
            parent = task.leash
            for (layer in roots) t.reparent(layer, parent)
            backdrop?.let { t.reparent(it, parent) }
        }
        backdrop?.let { t.setCrop(it, frame.crop).setAlpha(it, backdropAlpha) }
        if (task.host.config.flyme) {
            if (last != null) hide(t)
            last = null
            return
        }
        if (task.decorAlpha <= 0f || task.expanding || task.mode == Mode.PINNED) {
            if (last != null) hide(t)
            last = null
            return
        }
        var flags = task.info.taskDescription?.call("getSystemBarsAppearance") as? Int ?: 0
        val sampled = darkBar
        if (sampled != null || task.info.baseIntent.identifier == CONVERSATION_ID) {
            val light = WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
            val dark = sampled ?: !task.host.app.resources.configuration.isNightModeActive
            flags = if (dark) flags or light else flags and light.inv()
        }
        if (flags != appearance) {
            appearance = flags
            for (layer in roots) {
                val light =
                    if (layer === bar) WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
                    else WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                val v = if (flags and light != 0) 0f else 1f
                t.call("setColor", layer, floatArrayOf(v, v, v))
            }
        }
        val w = frame.crop.width()
        val h = frame.crop.height()
        val space = frame.crop.captionHeight(task.host.density)
        val top = space * 26 / 42
        val d = task.dp(4)
        if (last == null) {
            for (layer in roots) {
                t.setLayer(layer, 1_000_000).setVisibility(layer, true)
                t.call("setCornerRadius", layer, d / 2f)
            }
            for (dot in dots) t.setCrop(dot, Rect(0, 0, d, d))
        }
        val size = d * dotScale
        for (i in dots.indices) {
            val dot = dots[i]
            t.setPosition(
                    dot,
                    w / 2f + ((i - 1) * 2 - .5f) * size / frame.sx,
                    (top - size / frame.sy) / 2,
                )
                .setScale(dot, dotScale / frame.sx, dotScale / frame.sy)
                .setAlpha(dot, task.decorAlpha * dotAlpha * mix(77f, 166f, level) / 255)
        }
        val bw = (w * frame.sx * task.barFraction).roundToInt()
        val opacity =
            if (task.host.typing && task.info.focused) 0f
            else task.decorAlpha * mix(31f, 102f, level) / 255
        val x = (w - bw / frame.sx) / 2
        val y = h - (space - top + d / frame.sy) / 2
        t.setPosition(bar, x, y)
            .setScale(bar, 1 / frame.sx, 1 / frame.sy)
            .setCrop(bar, Rect(0, 0, bw, d))
            .setAlpha(bar, opacity)
        last = frame
        if (frame.visible && opacity > 0f && !task.inMotion) {
            val left = (frame.x + x * frame.sx).roundToInt()
            val upper = (frame.y + y * frame.sy).roundToInt()
            sampleBar(Rect(left, upper, left + bw, upper + d).takeIf { it.intersect(task.host.screen) })
        } else sampleBar(null)
    }

    fun release() {
        sampleBar(null)
        reveal.stop()
        fade.stop()
        last = null
        Transaction().use {
            for (layer in roots) it.reparent(layer, null)
            it.apply()
        }
        clearShareBackground()
        for (layer in roots) layer.release()
    }
}
