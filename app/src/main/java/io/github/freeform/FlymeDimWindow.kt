package io.github.freeform

import android.graphics.Rect
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceControl
import android.view.View

// FlymeDimWindow and FlymeTaskDisplayArea place windowModeDim below Mini.
// Keep display coordinates from Controls, inheriting only the task's Z order.
internal class FlymeDimWindow(private val host: Windows, private val idle: () -> Unit) {
    private var layer: SurfaceControl? = null
    private var input: SurfaceControl? = null
    private var anchor: SurfaceControl? = null
    private var anchorSource: SurfaceControl? = null
    private val bounds = Rect()
    private var task: FloatingTask? = null
    private var detector: GestureDetector? = null
    private val fade = Motion()
    private var taskDim = 0f
    private var pickerDim = 0f
    private var wheelDim = 0f
    private var wheelSurface: SurfaceControl? = null
    private var appliedAlpha = 0f

    // Flyme's launcher requests the same windowModeDim as Mini. Preserve the
    // wheel's lighter standalone shade without compositing a second black layer.
    private val alpha get() = maxOf(taskDim, pickerDim, wheelDim)
    val active get() = task != null || alpha > 0f

    private fun gestures(owner: FloatingTask) =
        GestureDetector(host.app, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (!host.config.flymeDoubleTapOutside) close(e)
                return true
            }

            override fun onDoubleTapEvent(e: MotionEvent): Boolean {
                if (host.config.flymeDoubleTapOutside && e.actionMasked == MotionEvent.ACTION_DOWN)
                    close(e)
                return true
            }

            private fun close(e: MotionEvent) {
                if (task !== owner || !owner.dimsBackground) return
                val edge = host.dp(10)
                if (e.x < edge || e.y < edge || e.x >= bounds.width() - edge ||
                    e.y >= bounds.height() - edge) return
                // FlymeMiniWindowControllerImpl.handleTouchForMoveBack uses physical pixels.
                val frame = owner.visual
                frame.inset(-30f, -30f)
                if (!frame.contains(e.x, e.y)) owner.exit(true)
            }
        })

    private fun attach(): SurfaceControl? {
        val root = host.decor.rootSurfaceControl ?: return null
        val builder = SurfaceControl.Builder().setName("Freeform-FlymeDim").setHidden(true)
        builder.call("setColorLayer")
        val dim = builder.build()
        val transaction = root.buildReparentTransaction(dim)
        if (transaction == null) {
            dim.release()
            return null
        }
        transaction.use {
            it.call("setColor", dim, floatArrayOf(0f, 0f, 0f))
            it.apply()
        }
        layer = dim
        return dim
    }

    private fun attachInput(dim: SurfaceControl) {
        val token = host.decor.rootSurfaceControl?.inputTransferToken ?: return
        val builder = SurfaceControl.Builder().setName("Freeform-FlymeDimInput")
            .setParent(dim).setHidden(true)
        builder.call("setContainerLayer")
        val surface = builder.build()
        host.wm.registerUnbatchedSurfaceControlInputReceiver(token, surface, host.main.looper) { e ->
            if (e !is MotionEvent) false
            else {
                detector?.onTouchEvent(e)
                true
            }
        }
        input = surface
    }

    fun picker(fraction: Float) {
        pickerDim = fraction * .25f
        update()
    }

    fun wheel(view: View?) {
        // The wheel is a separate window. A negative layer inside Controls alone
        // cannot order the dim against a newly attached wheel.
        val surface = view?.let {
            wheelSurface?.takeIf { it.isValid }
                ?: (it.call("getViewRootImpl")?.call("getSurfaceControl") as? SurfaceControl)
                    ?.takeIf { it.isValid }
        }
        val amount = if (view == null || surface == null) 0f else view.alpha * .20f
        if (wheelDim == amount && wheelSurface === surface) return
        wheelSurface = surface
        wheelDim = amount
        update()
    }

    private fun setAnchor(source: SurfaceControl?) {
        if (anchorSource === source && (source == null || anchor?.isValid == true)) return
        anchor?.release()
        anchorSource = source
        anchor = source?.takeIf { it.isValid }?.copyForTask()
    }

    private fun topWindow() = host.tasks.values.lastOrNull { it.dimsBackground && it.leash.isValid }

    // Move the existing shade with the first closing frame. Its brightness and
    // input surface stay unchanged until the last normal window goes away.
    fun onClosing(owner: FloatingTask, frame: SurfaceControl.Transaction) {
        if (task !== owner) return
        val next = topWindow() ?: return
        task = next
        detector = gestures(next)
        setAnchor(next.leash)
        host.transforms[next.id]?.applyTo(frame)
        frame.call("setRelativeLayer", layer, anchor ?: next.leash, -1)
    }

    fun update() {
        val top = topWindow()
        if (top == null && !active && appliedAlpha == 0f && anchor == null) return
        val dim = layer ?: attach() ?: return
        val previous = task
        // Only keep the departing task's Z order during its fade. A later
        // launcher must not follow a task that's now pinned or hidden.
        val nextSource = top?.leash ?: anchorSource?.takeIf { taskDim > 0f && anchor?.isValid == true }
            ?: wheelSurface?.takeIf { it.isValid }
        val resize = bounds != host.screen
        val needsInput = top != null && input == null
        if (top === previous && anchorSource === nextSource && (nextSource == null || anchor?.isValid == true) && !resize && !needsInput) {
            applyAlpha(dim)
            return
        }
        host.recents.deferRecents = top != null && host.wideScreen
        if (needsInput) attachInput(dim)
        task = top
        detector = top?.let(::gestures)
        bounds.set(host.screen)
        setAnchor(nextSource)
        val relative = anchor
        SurfaceControl.Transaction().use { t ->
            if (relative != null) t.call("setRelativeLayer", dim, relative, -1)
            else t.setLayer(dim, -1)
            t.setCrop(dim, bounds)
            input?.let { t.setCrop(it, bounds).setVisibility(it, top != null) }
            // Never float an orphaned taskDim scrim above fullscreen apps or mini windows
            // if the departing anchor is already gone.
            appliedAlpha = if (top == null && relative == null && pickerDim == 0f && wheelDim == 0f) 0f else alpha
            t.setAlpha(dim, appliedAlpha).setVisibility(dim, appliedAlpha > 0f)
            t.apply()
        }
        if ((top == null) == (previous == null)) return
        // Flyme Dimmer.AlphaAnimationSpec runs independently of the task's 130 ms close.
        val from = alpha
        val to = if (top != null) .25f else 0f
        fade.play(200, {
            if (top == null && !active) setAnchor(null)
            if (!active) idle()
        }) { seconds, end ->
            taskDim = if (end) to else mix(from, to, seconds / .2f)
            if (end && top == null && active) update() else applyAlpha(dim)
        }
    }

    private fun applyAlpha(dim: SurfaceControl) {
        val target = if (task == null && anchor?.isValid != true && pickerDim == 0f && wheelDim == 0f) 0f else alpha
        if (target == appliedAlpha) return
        appliedAlpha = target
        SurfaceControl.Transaction().use {
            it.setAlpha(dim, appliedAlpha).setVisibility(dim, appliedAlpha > 0f)
            it.matchAnimationFrame()
            it.apply()
        }
    }

    fun release() {
        host.recents.deferRecents = false
        fade.stop()
        task = null
        detector = null
        setAnchor(null)
        bounds.setEmpty()
        taskDim = 0f
        pickerDim = 0f
        wheelDim = 0f
        wheelSurface = null
        appliedAlpha = 0f
        input?.let { host.wm.unregisterSurfaceControlInputReceiver(it) }
        layer?.let { dim ->
            SurfaceControl.Transaction().use { it.reparent(dim, null).apply() }
            dim.release()
        }
        input?.release()
        input = null
        layer = null
    }
}
