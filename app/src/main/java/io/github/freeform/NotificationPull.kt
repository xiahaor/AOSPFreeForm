package io.github.freeform

import android.graphics.*
import android.graphics.drawable.Drawable
import android.service.notification.StatusBarNotification
import android.view.*
import kotlin.math.*

class NotificationPull(private val host: Windows) {
    private var row: View? = null
    private var tracker: VelocityTracker? = null
    private var tracking = false
    private var consumedDownTime = -1L
    private var x = 0f
    private var y = 0f
    private lateinit var key: String
    private lateinit var pkg: String
    var icon: Drawable? = null
        private set

    private val start = RectF()
    private val card = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val motion = Motion()
    private var opacity = 1f

    fun down(view: View, sbn: StatusBarNotification, e: MotionEvent): Boolean {
        val xy = IntArray(2)
        view.getLocationOnScreen(xy)
        val height = view.field("mActualHeight") as Int
        start.set(
            xy[0].toFloat(),
            xy[1].toFloat(),
            (xy[0] + view.width).toFloat(),
            (xy[1] + height).toFloat(),
        )
        if (!start.contains(e.rawX, e.rawY)) return false
        clear()
        // Prepare the transparent overlay during touch slop so the first drag
        // frame can replace the banner in the same vsync.
        host.decor.attach()
        row = view
        key = sbn.key
        pkg = sbn.packageName
        tracker = VelocityTracker.obtain().apply { addMovement(e) }
        x = e.rawX
        y = e.rawY
        return true
    }

    fun handle(
        event: MotionEvent,
        cancelShade: () -> Unit,
        launch: (View, String, RectF) -> Unit,
    ): Boolean {
        if (event.downTime == consumedDownTime) return true
        val v = row ?: return false
        val velocity = tracker ?: return false
        velocity.addMovement(event)
        val dy = event.rawY - y
        val dx = abs(event.rawX - x)
        if (!tracking) {
            val slop = ViewConfiguration.get(v.context).scaledTouchSlop
            if (
                event.actionMasked != MotionEvent.ACTION_MOVE ||
                    dy < -slop ||
                    dx > max(dy, slop.toFloat())
            ) {
                clear()
                return false
            }
            if (dy <= slop) return false
            if (!v.isAttachedToWindow || v.call("isPinned") != true) {
                clear()
                return false
            }
            tracking = true
            cancelShade()
            icon = host.app.packageManager.getApplicationIcon(pkg)
            if (host.decor.isLaidOut) v.transitionAlpha = 0f
            else
                host.decor.viewTreeObserver.registerFrameCommitCallback {
                    if (row === v && tracking) v.transitionAlpha = 0f
                }
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val threshold = host.dp(if (host.wideScreen) 50 else 60)
                val distance = friction(max(dy, 0f), host.screen.height() * .72f)
                card.set(start)
                card.offset(0f, distance * .62f)
                card.bottom += min(distance * 1.65f, host.screen.height() * .36f)
                host.decor.invalidate()
                if (dy >= threshold) {
                    consumedDownTime = event.downTime
                    velocity.recycle()
                    tracker = null
                    v.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
                    launch(v, key, card)
                }
            }
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_POINTER_DOWN,
            MotionEvent.ACTION_CANCEL -> {
                velocity.computeCurrentVelocity(1000)
                val quick = dy > host.dp(15) && velocity.yVelocity > 1000
                velocity.recycle()
                tracker = null
                if (event.actionMasked == MotionEvent.ACTION_UP && quick && v.isAttachedToWindow)
                    launch(v, key, card)
                else {
                    val from = RectF(card)
                    motion.play(220, ::clear) { s, _ ->
                        card.interpolate(from, start, spring(s, .95f, .24f))
                        opacity = 1f - sine((s - .13f) / .09f)
                        v.transitionAlpha = 1f - opacity
                        host.decor.invalidate()
                    }
                }
            }
        }
        return true
    }

    fun draw(canvas: Canvas) {
        if (tracking)
            drawNotificationCard(canvas, card, host.dp(20).toFloat(), icon, opacity, paint, host)
    }

    fun clear(restoreBanner: Boolean = true, invalidate: Boolean = true, detach: Boolean = true) {
        motion.stop()
        tracker?.recycle()
        tracker = null
        val oldRow = row
        val wasTracking = tracking
        if (wasTracking && oldRow != null) {
            if (restoreBanner) oldRow.transitionAlpha = 1f
            else host.main.postDelayed({
                if (oldRow.isAttachedToWindow && oldRow.call("isPinned") == true)
                    oldRow.transitionAlpha = 1f
            }, 500L)
        }
        if (detach && oldRow != null && host.tasks.isEmpty() && !host.split.drawing) host.decor.detach()
        else if (wasTracking && invalidate) host.decor.invalidate()
        tracking = false
        row = null
        icon = null
        opacity = 1f
    }
}

fun drawNotificationCard(
    canvas: Canvas,
    box: RectF,
    radius: Float,
    icon: Drawable?,
    alpha: Float,
    paint: Paint,
    host: Windows,
) {
    paint.style = Paint.Style.FILL
    paint.color =
        if (host.app.resources.configuration.isNightModeActive) 0xff28282c.toInt()
        else 0xfff4f3f8.toInt()
    paint.alpha = (245 * alpha).roundToInt()
    canvas.drawRoundRect(box, radius, radius, paint)
    val d = min(host.dp(44), (box.height() * .75f).roundToInt())
    val x = (box.centerX() - d / 2).roundToInt()
    val y = (box.centerY() - d / 2).roundToInt()
    icon?.setBounds(x, y, x + d, y + d)
    icon?.alpha = (255 * alpha).roundToInt()
    icon?.draw(canvas)
}
