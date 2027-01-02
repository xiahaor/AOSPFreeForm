package io.github.freeform

import android.graphics.*
import android.view.*
import kotlin.math.*

/** Flyme hit regions and gestures are independent of the original window controls. */
class FlymeControls(private val host: Windows) {
    private enum class Part { BAR, PIN, HANDLER, RESIZE }
    private enum class BarState { NORMAL, MINI, FULLSCREEN }
    private data class Target(val task: FloatingTask, val part: Part, val region: Region)
    private val targets = mutableListOf<Target>()
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val outline = Path()
    private fun outline(task: FloatingTask, bounds: RectF): Path {
        outline.rewind()
        outline.addRoundRect(bounds, task.radius, task.radius, Path.Direction.CW)
        return outline
    }
    private var target: Target? = null
        set(value) {
            field = value
            host.decor.handles.pressed = value?.takeIf { it.part == Part.HANDLER }?.task
        }
    private var velocity: VelocityTracker? = null
    private val origin = RectF()
    private val goal = RectF()
    private var x = 0f
    private var y = 0f
    private var dragging = false
    private var minimizing = false
    private var interruptedPin: FlymePinSnap? = null
    private var barState = BarState.NORMAL
    private var barPointer = 0
    private var barStartX = 0f
    private var barStartY = 0f
    private var barLast = 0f
    private var barThreshold = 0
    private var resizeSize = 0
    private var pinchSpan = 0f
    private var pinching = false
    private var pending: FloatingTask? = null
    private val tap = Runnable { pending?.restore(); pending = null }
    private fun dp(n: Int) = host.dp(n).toFloat()
    // MoveHandlerWindow reads dimensions with getDimensionPixelOffset.
    private fun barPx(n: Int) = (n * host.density).toInt()

    fun forget(task: FloatingTask) {
        if (target?.task === task) { target = null; dragging = false; velocity?.recycle(); velocity = null }
        if (pending === task) { host.main.removeCallbacks(tap); pending = null }
    }

    private fun cancelDrag(hit: Target) {
        val snap = interruptedPin
        when {
            hit.part == Part.BAR -> hit.task.returnFlymeBar()
            hit.task.pullingMini -> hit.task.settleMiniPin()
            snap != null && hit.task.mode == Mode.MINI -> hit.task.flingMini(snap, 0f, 0f)
            dragging -> hit.task.rollback(origin)
        }
    }

    fun cancel() {
        target?.let {
            if (it.part == Part.HANDLER && it.task.from == Mode.MINI)
                it.task.pressMiniHandle(false, android.os.SystemClock.uptimeMillis())
            cancelDrag(it)
        }
        target = null
        velocity?.recycle()
        velocity = null
        dragging = false
        pinching = false
        pinchSpan = 0f
        host.main.removeCallbacks(tap)
        pending = null
    }

    // The control faces the screen centre. Use the task side, not the animated
    // frame centre, so it cannot flip during a fullscreen transition.
    private fun FloatingTask.controlX(b: RectF, offset: Float) =
        if (flymeWideRight) b.left - offset else b.right + offset

    private fun FloatingTask.bar(b: RectF): RectF {
        val half = barPx(180) / 2f
        val depth = barPx(46)
        if (!host.wideScreen) return RectF(b.centerX() - half, b.bottom, b.centerX() + half, b.bottom + depth)
        val left = if (flymeWideRight) b.left - depth else b.right
        return RectF(left, b.centerY() - half, left + depth, b.centerY() + half)
    }

    fun hasTargets(task: FloatingTask) = targets.any { it.task === task }

    fun regions(out: Region) {
        targets.clear()
        val occupied = Region()
        val exclusions = mutableListOf<Rect>()
        val handles = mutableListOf<FloatingTask>()
        fun add(t: FloatingTask, part: Part, box: RectF) {
            val bounds = Rect().also { box.roundOut(it) }
            val r = Region(bounds)
            r.op(occupied, Region.Op.DIFFERENCE)
            if (host.ime > 0) r.op(0, host.ime, host.screen.width(), host.screen.height(), Region.Op.DIFFERENCE)
            out.op(r, Region.Op.UNION)
            targets += Target(t, part, r)
            exclusions += bounds
            if (part == Part.PIN || part == Part.HANDLER) occupied.op(bounds, Region.Op.UNION)
        }
        // The moving Pin and its incoming handler can both be on screen.
        // Every visible Pin is above the shared handler layer, regardless of task order.
        var normal: FloatingTask? = null
        for (t in host.tasks.values.toList().asReversed()) {
            if (t.exiting || t.closing) continue
            when (t.mode) {
                Mode.NORMAL -> if (t.visible) {
                    normal = t
                    break
                }
                Mode.MINI -> {
                    if (t.visible) add(t, Part.PIN, t.visual)
                    if (t.enteringHandle != null) handles += t
                }
                Mode.PINNED -> handles += t
            }
        }
        for (t in handles) add(t, Part.HANDLER, t.enteringHandle ?: t.box)
        normal?.let { t ->
            val b = t.visual
            // Corners win where the 180dp handler overlaps them on small windows.
            if (host.wideScreen) for (cy in listOf(b.top, b.bottom)) {
                val cx = t.controlX(b, dp(14))
                add(t, Part.RESIZE, RectF(cx - dp(14), cy - dp(24), cx + dp(14), cy + dp(24)))
            } else for (cx in listOf(b.left, b.right)) {
                add(t, Part.RESIZE, RectF(cx - dp(32), b.bottom - dp(12), cx + dp(32), b.bottom + dp(38)))
            }
            add(t, Part.BAR, t.bar(b))
        }
        host.decor.systemGestureExclusionRects = exclusions
    }

    fun draw(c: Canvas) {
        val ordered = host.tasks.values.toList().asReversed()
        for (t in ordered) {
            if (t.closing || (!t.visible && !t.exiting)) continue
            val b = t.visual
            c.save()
            for (other in ordered) {
                if (other === t) break
                if (other.visible) c.clipOutRect(other.visual)
            }
            t.snapshot?.let { bitmap ->
                c.save()
                c.clipPath(outline(t, b))
                pen.alpha = (255 * t.snapshotAlpha).toInt()
                c.drawBitmap(bitmap, null, b, pen)
                c.restore()
            }
            if (t.notificationOpening && t.cover > .01f) {
                drawNotificationCard(c, b, t.radius, t.notificationIcon ?: t.icon,
                    t.cover, pen, host)
            }
            val barFrame = t.flymeExitBar ?: b
            if ((t.flymeExitBar != null || t.mode == Mode.NORMAL && !t.expanding) &&
                t.decorAlpha > 0 && (host.ime == 0 || barFrame.bottom < host.ime)) {
                val a = (255 * t.decorAlpha * t.alpha).toInt().coerceIn(0, 255)
                pen.color = Color.WHITE
                pen.alpha = a
                pen.setShadowLayer(dp(2), 0f, dp(1), 0x55000000)
                val scale = if (t.flymeBarActive || t.flymeExitBar != null) barFrame.width() / t.normal.width() else 1f
                val half = (barPx(96) * scale).roundToInt() * .5f * t.flymeBarScale
                val radius = (barPx(3) * scale).roundToInt() * .5f
                val thick = radius * t.flymeBarScale
                val offset = ((barPx(10) * scale).roundToInt() + radius) * (2 - t.flymeBarScale)
                val x = if (host.wideScreen) t.controlX(barFrame, offset) else barFrame.centerX()
                val y = if (host.wideScreen) barFrame.centerY() else barFrame.bottom + offset
                val rx = if (host.wideScreen) thick else half
                val ry = if (host.wideScreen) half else thick
                c.drawRoundRect(x - rx, y - ry, x + rx, y + ry, thick, thick, pen)
                if (!host.wideScreen && t.flymeExitBar == null && t.mode == Mode.NORMAL && !t.expanding) {
                    val pad = dp(5)
                    val cr = (t.radius.coerceAtLeast(dp(12)) + pad).coerceAtMost(barFrame.width() * .25f)
                    pen.style = Paint.Style.STROKE
                    pen.strokeWidth = host.density * 2.5f
                    pen.strokeCap = Paint.Cap.ROUND
                    pen.alpha = (a * .75f).toInt()
                    val rightArc = RectF(barFrame.right + pad - cr * 2, barFrame.bottom + pad - cr * 2,
                        barFrame.right + pad, barFrame.bottom + pad)
                    val leftArc = RectF(barFrame.left - pad, barFrame.bottom + pad - cr * 2,
                        barFrame.left - pad + cr * 2, barFrame.bottom + pad)
                    c.drawArc(rightArc, 15f, 60f, false, pen)
                    c.drawArc(leftArc, 105f, 60f, false, pen)
                    pen.style = Paint.Style.FILL
                    pen.alpha = a
                }
                if (target?.part == Part.RESIZE && target?.task === t && dragging) {
                    pen.alpha = 255
                    pen.textAlign = Paint.Align.CENTER
                    pen.textSize = dp(14)
                    if (host.wideScreen) c.drawText("$resizeSize%", t.controlX(b, dp(40)), b.centerY(), pen)
                    else c.drawText("$resizeSize%", b.centerX(), b.bottom + dp(33), pen)
                    pen.textAlign = Paint.Align.LEFT
                }
                pen.clearShadowLayer()
            }
            c.restore()
        }
    }

    // MoveHandlerWindow checks the previous MOVE after updating bounds and the last MOVE on UP.
    private fun checkBarState(t: FloatingTask) {
        val delta = when {
            !host.wideScreen -> barLast - y
            t.flymeWideRight -> x - barLast
            else -> barLast - x
        }
        val state = when {
            barLast != 0f && delta < -barThreshold -> BarState.MINI
            barLast != 0f && delta > barThreshold -> BarState.FULLSCREEN
            delta != 0f && abs(delta) <= barThreshold -> BarState.NORMAL
            else -> return
        }
        if (state == barState) return
        if (state != BarState.NORMAL) host.decor.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        barState = state
    }

    private fun followBar(t: FloatingTask, px: Float, py: Float) {
        if (!dragging) {
            dragging = true
            barStartX = px
            barStartY = py
        }
        val wide = host.wideScreen
        val mirror = wide && t.flymeWideRight
        val screen = host.screen
        // Measure all three shrink segments from the window's screen edge.
        // Keep raw coordinates for the release check, which handles the side itself.
        val start = when {
            !wide -> barStartY
            mirror -> screen.width() - barStartX
            else -> barStartX
        }
        val rawPosition = if (wide) px else py
        val position = if (mirror) screen.width() - rawPosition else rawPosition
        val distance = position - start
        val cross = if (wide) py - barStartY else px - barStartX
        val edge: Int
        val room: Int
        if (!wide) {
            edge = screen.height() / 2
            room = abs(screen.height() - barPx(10) - origin.bottom.roundToInt())
        } else if (mirror) {
            room = origin.left.roundToInt() - barPx(46)
            edge = (screen.width() - room) / 2
        } else {
            edge = origin.right.roundToInt() / 2
            room = screen.width() - origin.right.roundToInt()
        }
        val grow = barPx(if (wide) 100 else 50)
        val shrink = barPx(if (wide) 33 else 83)
        // Without Flyme's contact strip only the left landscape window uses 0.7.
        val first = if (wide && !mirror) .7f else .6f
        val peak = if (wide) 1.05f else 1.16f
        val maximum = if (wide) 1.15f else 1.22f
        var primary = 0f
        val scale = when {
            // Custom window sizes can leave no room for the second segment.
            distance >= grow && room <= grow -> peak
            distance >= grow -> mix(peak, maximum, (distance - grow) / (room - grow))
            distance > 0 -> mix(1f, peak, distance / grow)
            -distance < shrink -> mix(1f, first, -distance / shrink)
            position > edge -> {
                val span = start - edge - shrink
                if (abs(span) < 1f) first else mix(first, .5f, (-distance - shrink) / span)
            }
            else -> {
                val limit = barPx(if (wide) 86 else 233)
                primary = -((edge - position) / edge * (edge - limit)).roundToInt().toFloat()
                mix(.4f, .5f, position / edge)
            }
        }.coerceIn(.4f, maximum)
        val span = ((if (wide) screen.height() else screen.width()) + barPx(180)) / 2
        val lateral = sign(cross) * (abs(cross) / span * barPx(if (wide) 17 else 200)).roundToInt()
        val width = (origin.width() * scale).roundToInt()
        val height = (width / origin.width() * origin.height()).roundToInt()
        goal.set(origin)
        goal.inset((origin.width() - width) / 2, (origin.height() - height) / 2)
        if (wide) goal.offset(if (mirror) -primary else primary, lateral) else goal.offset(lateral, primary)
        t.box.set(goal)
        t.render()
        checkBarState(t)
        barLast = rawPosition
    }

    private fun releaseBar(t: FloatingTask, dx: Float, vx: Float, vy: Float) {
        // Flyme mirrors the distance for a right-hand window but always checks raw X velocity.
        val fling = 1500f
        val speed = if (host.wideScreen) vx else vy
        when {
            barState == BarState.MINI && speed <= fling -> t.flymeMini()
            barState == BarState.FULLSCREEN && speed >= -fling -> t.exit(false)
            barState == BarState.NORMAL && host.config.edge && !host.wideScreen &&
                abs(dx) > barThreshold && vx * sign(dx) >= -fling -> t.pin(dx > 0f, goal.centerY())
            else -> t.returnFlymeBar()
        }
    }

    // Track velocity in the same display coordinates as the drag.
    private fun trackVelocity(e: MotionEvent) {
        val localX = e.x
        val localY = e.y
        e.setLocation(e.rawX, e.rawY)
        try {
            velocity?.addMovement(e)
        } finally {
            e.setLocation(localX, localY)
        }
    }

    private fun touchBar(t: FloatingTask, e: MotionEvent) {
        trackVelocity(e)
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            barPointer = e.getPointerId(e.actionIndex)
            barState = BarState.NORMAL
            barLast = 0f
            barThreshold = barPx(50)
            t.startDrag(bar = true)
            return
        }
        if (!t.flymeBarActive || !t.moving) {
            forget(t)
            return
        }
        if (e.actionMasked != MotionEvent.ACTION_CANCEL && e.getPointerId(e.actionIndex) != barPointer) return
        if (e.actionMasked == MotionEvent.ACTION_CANCEL || e.flags and MotionEvent.FLAG_CANCELED != 0) {
            forget(t)
            t.returnFlymeBar()
            return
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> followBar(t, e.rawX, e.rawY)
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                velocity?.computeCurrentVelocity(1000, ViewConfiguration.get(host.app).scaledMaximumFlingVelocity.toFloat())
                val vx = velocity?.xVelocity ?: 0f
                val vy = velocity?.yVelocity ?: 0f
                val dx = e.rawX - x
                val dy = e.rawY - y
                checkBarState(t)
                val last = if (dragging) barLast - (if (host.wideScreen) x else y) else 0f
                android.util.Log.i(TAG, "Flyme release task=${t.id} part=BAR state=$barState " +
                    "lastDelta=$last threshold=$barThreshold dx=$dx dy=$dy vx=$vx vy=$vy")
                forget(t)
                releaseBar(t, dx, vx, vy)
            }
        }
    }

    private fun dragPin(t: FloatingTask, dx: Float, dy: Float) {
        val top = host.flymePinTop(origin.top + dy.roundToInt(), origin.height())
        goal.offsetTo(origin.left + dx.roundToInt(), top)
        t.box.set(goal)
        t.render()
        if (!dismissTarget(goal)) minimizeFeedback(host.shouldMinimizePin(goal, 0f))
    }

    private fun minimizeFeedback(hide: Boolean) {
        if (hide && !minimizing) host.decor.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        minimizing = hide
    }

    private fun dismissTarget(frame: RectF) =
        frame.right >= 0 && frame.left <= host.screen.width() &&
            max(-frame.top, frame.bottom - host.screen.height()) / frame.height() > .3f

    private fun releasePin(t: FloatingTask, start: Point, vx: Float, vy: Float, minimized: Boolean) {
        val frame = t.box
        val height = host.screen.height()
        // Flyme checks the window's vertical overhang before choosing a side.
        if (dismissTarget(frame) && (hypot(vx, vy) < 1000f ||
                vy < 0f && frame.top < 0f || vy > 0f && frame.bottom > height)) {
            val up = frame.top < 0f
            host.flymePinPosition = FlymePinPosition(frame.centerX() > host.screen.centerX(), if (up) 0f else 1f)
            t.exit(true, end = RectF(frame).apply { offsetTo(left, if (up) -height() else height.toFloat()) })
            return
        }
        val snap = host.flymePinSnap(frame, start, vx, vy, minimized)
        if (!minimized) minimizeFeedback(snap.minimized)
        t.flingMini(snap, vx, vy)
    }

    // MiniModeHandlerWindow starts translation at the first MOVE past slop.
    // Its fling origin is the outer edge of the handler at release.
    private fun touchMiniHandle(t: FloatingTask, e: MotionEvent) {
        trackVelocity(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                t.pressMiniHandle(true, e.eventTime)
                x = e.rawX.toInt().toFloat()
                y = e.rawY.toInt().toFloat()
            }
            MotionEvent.ACTION_MOVE -> {
                if (!dragging) {
                    val slop = (ViewConfiguration.get(host.app).scaledTouchSlop * .6f).toInt()
                    if (abs(e.rawX - x) <= slop && abs(e.rawY - y) <= slop) return
                    x = e.rawX.toInt().toFloat()
                    y = e.rawY.toInt().toFloat()
                    dragging = true
                    t.beginMiniPull()
                }
                if (t.pullingMini) t.dragMiniHandle(origin, e.rawX.toInt() - x.toInt(), e.rawY.toInt() - y.toInt())
            }
            MotionEvent.ACTION_CANCEL -> {
                t.pressMiniHandle(false, e.eventTime)
                if (t.pullingMini) t.settleMiniPin()
                forget(t)
            }
            MotionEvent.ACTION_UP -> {
                t.pressMiniHandle(false, e.eventTime)
                val moved = dragging
                velocity?.computeCurrentVelocity(1000, ViewConfiguration.get(host.app).scaledMaximumFlingVelocity.toFloat())
                val vx = velocity?.xVelocity ?: 0f
                val vy = velocity?.yVelocity ?: 0f
                forget(t)
                if (!moved) {
                    t.restore(true)
                    return
                }
                if (!t.pullingMini) return
                val handle = t.flymeHandle ?: return
                val outer = if (t.right) handle.right + barPx(10) else handle.left - barPx(10)
                val start = Point(outer.toInt(), handle.top.toInt())
                releasePin(t, start, vx, vy, minimized = true)
            }
        }
    }

    fun touch(e: MotionEvent): Boolean {
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            val hit = targets.firstOrNull { it.region.contains(e.x.toInt(), e.y.toInt()) } ?: return false
            if (hit.part == Part.HANDLER && hit.task.from == Mode.MINI &&
                hit.task.lastHandleUp != 0L && e.eventTime - hit.task.lastHandleUp < 550L) return true
            host.main.removeCallbacks(tap)
            if (pending != null && pending !== hit.task) tap.run()
            target = hit
            interruptedPin = hit.task.catchMini(hit.part == Part.HANDLER)
            val bar = hit.part == Part.BAR
            x = if (bar || hit.part == Part.PIN) e.rawX else e.x
            y = if (bar || hit.part == Part.PIN) e.rawY else e.y
            android.util.Log.i(TAG, "Flyme down task=${hit.task.id} part=${hit.part} x=$x y=$y")
            resizeSize = host.config.flymeSize
            // A new bar gesture cancels any return and starts from the saved NORMAL bounds.
            origin.set(if (bar) hit.task.normal else hit.task.visual)
            goal.set(origin)
            dragging = false
            minimizing = false
            velocity?.recycle()
            velocity = VelocityTracker.obtain()
            if (hit.task.mode == Mode.NORMAL) host.raise(hit.task)
        }
        val hit = target ?: return true
        val t = hit.task
        if (hit.part == Part.BAR) {
            touchBar(t, e)
            return true
        }
        if (hit.part == Part.HANDLER && t.from == Mode.MINI) {
            touchMiniHandle(t, e)
            return true
        }
        val pin = hit.part == Part.PIN
        if (pin) trackVelocity(e) else velocity?.addMovement(e)
        val dx = (if (pin) e.rawX else e.x) - x
        val dy = (if (pin) e.rawY else e.y) - y
        if (pin && e.actionMasked == MotionEvent.ACTION_POINTER_DOWN && e.pointerCount == 2) {
            interruptedPin = null
            pinchSpan = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)).coerceAtLeast(1f)
            origin.set(t.box)
            pinching = true
            dragging = true
            host.main.removeCallbacks(tap)
            pending = null
            t.startDrag()
            return true
        }
        if (pinching) {
            if (e.actionMasked == MotionEvent.ACTION_MOVE && e.pointerCount >= 2) {
                val span = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
                val small = host.miniScaleFor(t.logical) * t.logical.width()
                val large = if (t.logical.width() > t.logical.height()) min(host.screen.width(), host.screen.height()) - dp(24)
                    else min(host.screen.width(), host.screen.height()) * .37f
                val factor = (span / pinchSpan).coerceIn(small / origin.width(), large / origin.width())
                val w = origin.width() * factor
                val h = origin.height() * factor
                val left = if (origin.centerX() > host.screen.centerX()) origin.right - w else origin.left
                val top = if (origin.centerY() > host.screen.centerY()) origin.bottom - h else origin.top
                goal.set(left, top, left + w, top + h)
                t.follow.move(goal)
                return true
            }
            if (e.actionMasked in listOf(MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL)) {
                t.follow.stop()
                t.moving = false
                pinching = false
                dragging = false
                target = null
                velocity?.recycle()
                velocity = null
                val larger = goal.width() > origin.width()
                if (e.actionMasked == MotionEvent.ACTION_CANCEL || t.flymePinLarge == larger) t.rollback(origin)
                else t.resizeFlymePin(larger, origin)
                return true
            }
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(dx, dy) > ViewConfiguration.get(host.app).scaledTouchSlop) {
                    dragging = true
                    t.startDrag()
                    if (pending === t) pending = null
                }
                if (!dragging) return true
                goal.set(origin)
                if (pin) {
                    dragPin(t, dx, dy)
                    return true
                } else if (hit.part == Part.RESIZE) {
                    val horizontal = if (host.wideScreen) (if (t.flymeWideRight) -dx else dx) / origin.width()
                        else (if (x > origin.centerX()) dx else -dx) * 2 / origin.width()
                    val vertical = if (host.wideScreen) (if (y > origin.centerY()) dy else -dy) * 2 / origin.height()
                        else dy / (origin.height() * .6f)
                    val delta = if (abs(horizontal) > abs(vertical)) horizontal else vertical
                    resizeSize = (host.config.flymeSize * (1 + delta)).roundToInt().coerceIn(flymeSizeRange)
                    goal.set(t.flymeResizeFrame(resizeSize))
                } else if (hit.part == Part.HANDLER) {
                    val center = origin.centerY() + dy
                    goal.set(t.bubbleBox(t.right, center.coerceIn(
                        t.normal.top + origin.height() / 2, t.normal.bottom - origin.height() / 2)))
                }
                t.follow.move(goal)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (pin) {
                    velocity?.computeCurrentVelocity(1000, ViewConfiguration.get(host.app).scaledMaximumFlingVelocity.toFloat())
                } else velocity?.computeCurrentVelocity(1000)
                val pointer = e.getPointerId(e.actionIndex)
                val vx = (if (pin) velocity?.getXVelocity(pointer) else velocity?.xVelocity) ?: 0f
                val vy = (if (pin) velocity?.getYVelocity(pointer) else velocity?.yVelocity) ?: 0f
                velocity?.recycle()
                velocity = null
                target = null
                t.follow.stop()
                t.moving = false
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) {
                    cancelDrag(hit)
                    dragging = false
                    return true
                }
                if (!dragging) {
                    when (hit.part) {
                        Part.PIN -> if (pending === t) {
                            pending = null
                            t.exit(false)
                        } else {
                            pending = t
                            host.main.postDelayed(tap, 220)
                        }
                        Part.HANDLER -> t.restore(true)
                        else -> t.render()
                    }
                    return true
                }
                dragging = false
                android.util.Log.i(TAG, "Flyme release task=${t.id} part=${hit.part} dx=$dx dy=$dy vx=$vx vy=$vy")
                when {
                    hit.part == Part.RESIZE -> {
                        if (resizeSize == host.config.flymeSize) t.rollback(origin)
                        else {
                            host.saveDock(host.config.copy(flymeSize = resizeSize))
                            host.tasks.values.forEach { it.reconfigure() }
                        }
                    }
                    hit.part == Part.HANDLER -> {
                        val inward = if (t.right) -dx else dx
                        if (inward > abs(dy) && inward > origin.width()) t.restore(true)
                        else t.pin(t.right, goal.centerY())
                    }
                    pin -> {
                        val start = Point(origin.left.roundToInt(), origin.top.roundToInt())
                        releasePin(t, start, vx, vy, minimized = false)
                    }
                }
            }
        }
        return true
    }
}
