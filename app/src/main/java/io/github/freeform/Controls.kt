package io.github.freeform

import android.graphics.*
import android.view.*
import android.view.WindowManager.LayoutParams
import java.lang.reflect.Proxy
import kotlin.math.*

private enum class Hit {
    TOP,
    BOTTOM,
    LEFT,
    RIGHT,
    MINI,
    BUBBLE,
}

private data class Target(val task: FloatingTask, val hit: Hit, val rect: RectF)

class Controls(val host: Windows) : View(host.app) {
    private val ink = Paint(Paint.ANTI_ALIAS_FLAG)
    private val clipPath = Path()
    private val targets = mutableListOf<Target>()
    private val region = Region()
    private var touched: Target? = null
    private var velocity: VelocityTracker? = null
    private var dragging = false
    private val start = RectF()
    private val goal = RectF()
    private var downX = 0f
    private var downY = 0f
    private var miniCandidate = false
    private var attached = false
    private var pending: FloatingTask? = null
    private val singleTap = Runnable {
        pending?.restore()
        pending = null
    }
    private val menu = CaptionMenu(host, ::changed)
    private val flyme = FlymeControls(host)
    internal val handles = FlymeHandleLayer(host)
    internal val dim = FlymeDimWindow(host, ::detachIfIdle)

    private fun dp(n: Int) = host.dp(n).toFloat()

    private val indicator = Motion()
    private var full = false
    private var highlight = 0f

    private fun preview(value: Boolean) {
        if (value == full) return
        full = value
        if (value) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        val a = highlight
        indicator.play(200) { s, _ ->
            highlight = mix(a, if (value) 1f else 0f, sine(s / .2f))
            invalidate()
        }
    }

    private val insetsListener =
        Class.forName("android.view.ViewTreeObserver\$OnComputeInternalInsetsListener")
    private val insets =
        Proxy.newProxyInstance(insetsListener.classLoader, arrayOf(insetsListener)) { proxy, m, args
            ->
            when (m.name) {
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args!![0]
                "onComputeInternalInsets" -> {
                    val data = args!![0]
                    data.call("setTouchableInsets", 3)
                    (data.field("touchableRegion") as Region).set(region)
                    null
                }
                else -> null
            }
        }

    fun attach() {
        if (attached) return
        visibility = VISIBLE
        val lp = host.layout("Controls", -1, -1)
        lp.flags = lp.flags or LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        lp.softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        viewTreeObserver.call("addOnComputeInternalInsetsListener", insets)
        host.wm.addView(this, lp)
        attached = true
        changed()
    }

    fun detach() {
        if (!attached) return
        attached = false
        host.main.removeCallbacks(releaseIdle)
        requestedFrameRate = REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
        flyme.cancel()
        handles.release()
        dim.release()
        viewTreeObserver.call("removeOnComputeInternalInsetsListener", insets)
        host.wm.removeViewImmediate(this)
        velocity?.recycle()
        velocity = null
        menu.clear()
        indicator.stop()
        full = false
        highlight = 0f
        host.main.removeCallbacks(singleTap)
        pending = null
        touched = null
        targets.clear()
        region.setEmpty()
    }

    fun overview() {
        flyme.cancel()
        menu.clear()
        changed()
    }

    fun forget(task: FloatingTask) {
        flyme.forget(task)
        if (menu.task === task) menu.clear()
        if (pending === task) {
            host.main.removeCallbacks(singleTap)
            pending = null
        }
        if (touched?.task === task) {
            touched = null
            dragging = false
        }
        changed()
        detachIfIdle()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        changed()
    }

    // Avoid requestLayout and hit-region IPC while a drag owns the pointer stream;
    // during post-release settle springs keep targets/region synced so grabbing
    // another mini-window never hits the previous window's stale rect.
    fun frameChanged(task: FloatingTask) {
        if (task.moving || (host.config.flyme && task.animatingExit && !flyme.hasTargets(task))) {
            updateFrameRate()
            invalidate()
        } else changed()
    }

    fun detachIfIdle() {
        if (host.tasks.isEmpty() && !host.split.drawing && !host.wheel.showing && !dim.active) detach()
    }
    private val releaseIdle = Runnable { detachIfIdle() }

    fun wheelOpened() {
        host.main.removeCallbacks(releaseIdle)
        attach()
    }

    fun wheelDim(view: View) {
        if (attached) dim.wheel(view)
    }

    // Keep the measured controls for a launch, even after a long wheel gesture.
    fun wheelClosed() {
        if (!attached) return
        dim.wheel(null)
        host.main.removeCallbacks(releaseIdle)
        host.main.postDelayed(releaseIdle, 1500)
    }

    fun pickerDim(fraction: Float) {
        if (fraction > 0f) attach()
        dim.picker(fraction)
    }

    private fun updateFrameRate() {
        val rate = if (host.config.flyme && host.tasks.values.any { it.animatingFrame })
            FLYME_ANIMATION_RATE else REQUESTED_FRAME_RATE_CATEGORY_DEFAULT
        if (requestedFrameRate != rate) requestedFrameRate = rate
    }

    fun changed() {
        if (!attached) return
        region.setEmpty()
        targets.clear()
        if (host.config.flyme) {
            updateFrameRate()
            dim.update()
            flyme.regions(region)
            menu.regions(region)
            requestLayout()
            invalidate()
            return
        }
        val occupied = Region()
        for (t in host.tasks.values.toList().asReversed()) {
            if (t.exiting || !t.visible && t.mode != Mode.PINNED) continue
            val b = t.visual
            fun add(h: Hit, r: RectF) {
                targets += Target(t, h, r)
                val active = Region(Rect().also { r.roundOut(it) })
                active.op(occupied, Region.Op.DIFFERENCE)
                region.op(active, Region.Op.UNION)
            }
            when (t.mode) {
                Mode.NORMAL -> {
                    // Keep immersive back and player controls reachable beside the marks.
                    val immersive = t.immersive
                    val topPad = if (immersive) max(0f, b.width() / 2 - dp(35)) else 0f
                    val pad =
                        if (immersive) b.width() * (1 - t.barFraction) / 2
                        else min(dp(68), (b.width() - dp(70)) / 2)
                    val cornerTop = b.bottom - if (immersive) dp(4) else t.bottomSpace
                    add(
                        Hit.TOP,
                        RectF(b.left + topPad, b.top - dp(6), b.right - topPad, b.top + t.topSpace),
                    )
                    add(
                        Hit.LEFT,
                        RectF(
                            b.left - dp(11),
                            cornerTop,
                            b.left + dp(40),
                            b.bottom + dp(11),
                        ),
                    )
                    add(
                        Hit.RIGHT,
                        RectF(
                            b.right - dp(40),
                            cornerTop,
                            b.right + dp(11),
                            b.bottom + dp(11),
                        ),
                    )
                    if (!host.typing || !t.info.focused)
                        add(
                            Hit.BOTTOM,
                            RectF(
                                b.left + pad,
                                b.bottom - t.bottomSpace,
                                b.right - pad,
                                b.bottom + dp(11),
                            ),
                        )
                }
                Mode.MINI -> add(Hit.MINI, b)
                Mode.PINNED -> add(Hit.BUBBLE, b)
            }
            occupied.op(Rect().also { b.roundOut(it) }, Region.Op.UNION)
        }
        menu.regions(region)
        if (host.ime > 0) region.op(0, host.ime, width, height, Region.Op.DIFFERENCE)
        systemGestureExclusionRects =
            targets
                .filter {
                    it.hit == Hit.BUBBLE ||
                        it.hit == Hit.MINI ||
                        it.hit == Hit.LEFT ||
                        it.hit == Hit.RIGHT
                }
                .map { Rect().apply { it.rect.roundOut(this) } }
        requestLayout()
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        if (host.config.flyme) {
            dim.update()
            handles.update()
            flyme.draw(c)
            menu.draw(c)
            host.notifications.draw(c)
            return
        }
        if (highlight > 0f) {
            c.save()
            for (task in host.tasks.values) {
                if (task.visible)
                    c.clipOutPath(
                        Path().apply {
                            addRoundRect(task.visual, task.radius, task.radius, Path.Direction.CW)
                        }
                    )
            }
            val r = RectF(host.screen)
            r.inset(dp(24) * (1 - highlight), dp(36) * (1 - highlight))
            ink.color = 0x4dc4c4c4
            ink.alpha = (77 * highlight).toInt()
            val previewRadius = host.displayRadius.takeIf { it > 0f } ?: dp(32)
            c.drawRoundRect(r, previewRadius, previewRadius, ink)
            ink.style = Paint.Style.STROKE
            ink.strokeWidth = 5f
            ink.alpha = (204 * highlight).toInt()
            c.drawRoundRect(r, previewRadius, previewRadius, ink)
            ink.style = Paint.Style.FILL
            c.restore()
        }
        val frontToBack = host.tasks.values.toList().asReversed()
        for (t in frontToBack) {
            if (t.closing || (!t.visible && t.mode != Mode.PINNED && !t.exiting && t.cover == 0f)) continue
            val b = t.visual
            c.save()
            for (other in frontToBack) {
                if (other === t) break
                if (other.visible || other.mode == Mode.PINNED) {
                    val ob = other.visual
                    val or = other.radius.coerceIn(0f, min(ob.width(), ob.height()) / 2f)
                    clipPath.rewind()
                    clipPath.addRoundRect(ob, or, or, Path.Direction.CW)
                    c.clipOutPath(clipPath)
                }
            }
            t.snapshot?.let {
                c.save()
                c.clipPath(Path().apply { addRoundRect(b, t.radius, t.radius, Path.Direction.CW) })
                ink.alpha = (255 * t.snapshotAlpha).roundToInt()
                val dst =
                    if (t.expanding) {
                        val z = max(b.width() / it.width, b.height() / it.height)
                        val x = b.centerX() - it.width * z / 2
                        val y = b.centerY() - it.height * z / 2
                        RectF(x, y, x + it.width * z, y + it.height * z)
                    } else b
                c.drawBitmap(it, null, dst, ink)
                c.restore()
            }
            if (t.border > .01f) {
                ink.color = Color.WHITE
                ink.alpha = (t.border * t.alpha * host.recents.reveal(t.id) * 130).roundToInt()
                ink.style = Paint.Style.STROKE
                ink.strokeWidth = dp(7)
                val outer = RectF(b).apply { inset(-dp(3), -dp(3)) }
                val outerRadius =
                    (t.radius + dp(3)).coerceIn(0f, min(outer.width(), outer.height()) / 2f)
                c.drawRoundRect(outer, outerRadius, outerRadius, ink)
                ink.style = Paint.Style.FILL
            }
            if (t.notificationOpening && t.cover > .01f) {
                drawNotificationCard(
                    c,
                    b,
                    t.radius,
                    t.notificationIcon ?: t.icon,
                    t.cover,
                    ink,
                    host,
                )
            } else if (t.cover > .01f && host.config.flyme) {
                ink.color = 0xa6333333.toInt()
                ink.alpha = (t.cover * 166).roundToInt()
                c.drawRoundRect(b, dp(9), dp(9), ink)
                ink.color = Color.WHITE
                ink.alpha = (t.cover * 180).roundToInt()
                c.drawRoundRect(b.centerX() - dp(1), b.centerY() - dp(13),
                    b.centerX() + dp(1), b.centerY() + dp(13), dp(1), dp(1), ink)
            } else if (t.cover > .01f) {
                ink.color = Color.WHITE
                ink.alpha = (t.cover * 190).roundToInt()
                c.drawRoundRect(b, t.radius, t.radius, ink)
                val d = min(dp(56), min(b.width(), b.height()) * .88f).roundToInt()
                val x = (b.centerX() - d / 2).roundToInt()
                val y = (b.centerY() - d / 2).roundToInt()
                t.icon?.let {
                    it.setBounds(x, y, x + d, y + d)
                    it.alpha = (255 * t.cover).roundToInt()
                    it.draw(c)
                }
            }
            if (!host.config.flyme && t.decorAlpha > 0 && t.corner > 0) {
                ink.color = Color.WHITE
                ink.alpha = (255 * t.corner * t.decorAlpha).roundToInt()
                ink.style = Paint.Style.STROKE
                ink.strokeCap = Paint.Cap.ROUND
                ink.strokeWidth = dp(5) + dp(1) * t.hold
                ink.setShadowLayer(dp(3), 0f, dp(1), 0x66000000)
                val cornerR = max(dp(20), t.radius + dp(2))
                val radius = cornerR + dp(3) * t.hold
                val offset = (cornerR - dp(3)) - dp(5) * t.hold / 2
                val x = if (t.cornerRight) b.right - offset else b.left + offset
                val cy = b.bottom - offset
                c.drawArc(
                    x - radius,
                    cy - radius,
                    x + radius,
                    cy + radius,
                    if (t.cornerRight) 5f else 95f,
                    80f,
                    false,
                    ink,
                )
                ink.clearShadowLayer()
                ink.style = Paint.Style.FILL
            }
            c.restore()
        }
        host.split.draw(c)
        menu.draw(c)
        host.notifications.draw(c)
    }

    private fun candidate(t: FloatingTask, on: Boolean) {
        if (on == miniCandidate) return
        miniCandidate = on
        t.decorAlpha = if (on) 0f else 1f
        t.border = if (on) 1f else 0f
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
    }

    private fun resize(t: FloatingTask, left: Boolean, dx: Float, dy: Float, release: Boolean) {
        val a = host.safe
        val ratio = start.height() / start.width()
        val maxH = a.bottom - start.top
        val maxW = if (left) start.right - a.left else a.right - start.left
        val limit = if (host.config.locked) min(maxW, maxH / ratio) else maxW
        val low = min((t.miniScale + .10f) * t.logical.width(), limit)
        val raw = start.width() + if (left) -dx else dx
        val w = raw.coerceIn(low, limit)
        val width = if (release) w else w + .52f * friction(raw - w, w)
        val h =
            if (host.config.locked) width * ratio
            else (start.height() + dy).coerceIn(min(dp(104), maxH), maxH)
        val x = if (left) start.right - width else start.left
        goal.set(x, start.top, x + width, start.top + h)
        candidate(t, raw < low)
    }

    private fun bottom(t: FloatingTask, dx: Float, dy: Float) {
        val w = width.toFloat()
        val h = height.toFloat()
        val x: Float
        val y: Float
        val s: Float
        if (dy < 0) {
            val p = 2 * friction(-dy, h) / h
            val k = (1 + p) * .5f
            x = start.centerX() + k * k * friction(dx, w / 2)
            y = start.centerY() - 400 * p
            s = max(t.miniScale, start.width() * (1 - p) / t.logical.width())
        } else {
            val q = friction(-dy / start.bottom, 1f) / 4
            x = start.centerX() + .25f * friction(dx, w / 2)
            y = start.centerY() * (1 - q)
            s = max(.3f, 2 * (start.bottom * (1 - q) - y) / t.logical.height())
        }
        val hw = t.logical.width() * s / 2
        val hh = t.logical.height() * s / 2
        goal.set(x - hw, y - hh, x + hw, y + hh)
        candidate(t, dy < 0 && s <= t.miniScale + .30f)
        preview(dy > if (w > h) 25 else 300)
    }

    private fun shouldPin(mini: Boolean, x: Float, y: Float, vx: Float, vy: Float): Boolean {
        if (!host.config.edge) return false
        val px = x + vx / 5.04f
        val outside = px < 0 || px > width
        if (mini) return outside && abs(vx) > abs(vy)
        if (hypot(vx, vy) < host.density * 363.63f) return false
        val side = if (vx > 0) width - x else x
        val edge = if (vy > 0) height - y else y
        return abs(vy) * side < abs(vx) * edge && (if (vx > 0) width - px else px) < dp(145)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (host.config.flyme) {
            if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) { menu.close(); return true }
            if (e.actionMasked == MotionEvent.ACTION_DOWN && menu.touch(e.x, e.y)) return true
            return flyme.touch(e)
        }
        if (e.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            menu.close()
            return true
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN) {
            if (menu.touch(e.x, e.y)) return true
            val target = targets.firstOrNull { it.rect.contains(e.x, e.y) } ?: return false
            val t = target.task
            if (pending != null) {
                host.main.removeCallbacks(singleTap)
                if (pending !== t) singleTap.run()
            }
            touched = target
            start.set(t.box)
            goal.set(start)
            downX = e.x
            downY = e.y
            dragging = false
            miniCandidate = false
            velocity = VelocityTracker.obtain()
            if (target.hit == Hit.LEFT || target.hit == Hit.RIGHT) {
                t.cornerRight = target.hit == Hit.RIGHT
                t.corner(true, true)
            }
            if (t.mode != Mode.PINNED) host.raise(t)
        }
        val (t, hit) = touched ?: return true
        val dx = e.x - downX
        val dy = e.y - downY
        velocity?.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                if (!dragging && hypot(dx, dy) > ViewConfiguration.get(context).scaledTouchSlop) {
                    dragging = true
                    start.set(t.box)
                    t.startDrag()
                    if (pending === t) pending = null
                }
                if (!dragging) return true
                when (hit) {
                    Hit.LEFT,
                    Hit.RIGHT -> resize(t, hit == Hit.LEFT, dx, dy, false)
                    Hit.BOTTOM -> bottom(t, dx, dy)
                    Hit.TOP,
                    Hit.MINI,
                    Hit.BUBBLE -> {
                        goal.set(start)
                        goal.offset(dx, dy)
                        if (hit == Hit.TOP) {
                            goal.inset(-start.width() * .01f, -start.height() * .01f)
                            preview(e.y < host.safe.top + dp(18) && e.x in width * .3f..width * .7f)
                        }
                    }
                }
                t.follow.move(goal)
            }
            MotionEvent.ACTION_CANCEL,
            MotionEvent.ACTION_UP -> {
                velocity?.computeCurrentVelocity(1000)
                val vx = velocity?.xVelocity ?: 0f
                val vy = velocity?.yVelocity ?: 0f
                velocity?.recycle()
                velocity = null
                touched = null
                t.moving = false
                t.follow.stop()
                val maximize = full
                if (hit != Hit.BOTTOM || e.actionMasked == MotionEvent.ACTION_CANCEL) preview(false)
                if (hit == Hit.LEFT || hit == Hit.RIGHT) t.corner(true)
                if (e.actionMasked == MotionEvent.ACTION_CANCEL) {
                    if (pending === t) pending = null
                    if (dragging) t.rollback(start)
                    dragging = false
                    return true
                }
                if (!dragging) {
                    when (hit) {
                        Hit.TOP -> if (abs(e.x - start.centerX()) <= dp(35)) menu.open(t)
                        Hit.MINI ->
                            if (pending === t) {
                                pending = null
                                t.exit(false)
                            } else {
                                pending = t
                                host.main.postDelayed(singleTap, 200)
                            }
                        Hit.BUBBLE -> t.restore(true)
                        else -> t.render()
                    }
                    return true
                }
                dragging = false
                val right = e.x + vx / 5.04f >= width / 2
                val py = e.y + vy / 5.04f
                when (hit) {
                    Hit.BOTTOM -> {
                        bottom(t, dx, dy)
                        preview(false)
                        android.util.Log.i(
                            TAG,
                            "bottom ${t.id} dy=$dy vy=$vy scale=${goal.width()/t.logical.width()}",
                        )
                        when {
                            host.config.flyme && dy < -dp(24) ->
                                t.mini(goal.centerX() > width / 2, host.safe.top.toFloat())
                            t.temporary && dy < -80 -> t.fling(start)
                            dy < 0 && abs(vy) < 1000 && miniCandidate ->
                                t.mini(goal.centerX() > width / 2, goal.top)
                            dy < -80 && vy < -1000 -> t.fling(start)
                            dy > 80 && vy > 1000 || dy > if (width > height) 25 else 300 ->
                                t.exit(false)
                            else -> t.rollback(start)
                        }
                    }
                    Hit.LEFT,
                    Hit.RIGHT -> {
                        resize(t, hit == Hit.LEFT, dx, dy, true)
                        if (miniCandidate) t.mini(goal.centerX() > width / 2, start.top)
                        else t.resizeTo(goal, !host.config.locked)
                    }
                    Hit.TOP ->
                        when {
                            maximize -> t.exit(false)
                            shouldPin(false, e.x, e.y, vx, vy) -> t.pin(right, py)
                            e.y < host.safe.top + dp(24) -> t.mini(right, host.safe.top.toFloat())
                            else ->
                                t.resizeTo(
                                    RectF(start).apply { offset(dx + vx / 5.04f, dy + vy / 5.04f) },
                                    false,
                                )
                        }
                    Hit.MINI ->
                        when {
                            host.config.flyme && e.y > height - dp(80) ->
                                t.exit(true, end = RectF(goal).apply { offsetTo(left, host.screen.height().toFloat()) })
                            py < 100 && vy < -1500 ->
                                t.exit(
                                    true,
                                    end = RectF(goal).apply { offsetTo(left, -height() - 100) },
                                )
                            shouldPin(true, e.x, e.y, vx, vy) -> t.pin(right, py)
                            else -> t.mini(right, goal.top + vy / 5.04f)
                        }
                    Hit.BUBBLE ->
                        if (abs(dx) > abs(dy) && (if (t.right) -dx else dx) > dp(28))
                            t.restore(true)
                        else t.pin(right, py)
                }
            }
        }
        return true
    }
}
