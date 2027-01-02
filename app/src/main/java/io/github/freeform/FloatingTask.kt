package io.github.freeform

import android.app.ActivityManager.RunningTaskInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.*
import android.util.Log
import android.view.SurfaceControl
import kotlin.math.*

private const val FLYME_GEOMETRY_VERSION = 5

enum class Mode {
    NORMAL,
    MINI,
    PINNED,
}

data class Transform(
    val sc: SurfaceControl,
    val x: Float,
    val y: Float,
    val sx: Float,
    val sy: Float,
    val shadow: Float,
    val layer: Int,
    val crop: Rect,
    val radius: Float,
    val alpha: Float,
    val visible: Boolean,
    val maxCornerRadius: Float = Float.MAX_VALUE,
) {
    val localRadius get() = (radius * 2 / (sx + sy)).coerceIn(0f, maxCornerRadius)

    fun applyTo(t: SurfaceControl.Transaction) {
        if (!sc.isValid) return
        t.setCrop(sc, crop)
            .setScale(sc, sx, sy)
            .setPosition(sc, x, y)
            .setLayer(sc, layer)
            .setAlpha(sc, alpha)
            .setVisibility(sc, visible)
        t.call("setCornerRadius", sc, if (visible) localRadius else 0f)
        t.call("setShadowRadius", sc, if (visible) shadow else 0f)
    }
}

class FloatingTask(val host: Windows, var info: RunningTaskInfo, var leash: SurfaceControl) {
    val id = info.taskId
    val temporary = info.baseIntent.temporaryWindow
    val token = info.tokenHandle
    val caption = TaskCaption(this)
    val icon = info.baseActivity?.let { host.app.packageManager.getApplicationIcon(it.packageName) }
    var mode = Mode.NORMAL
    var flymePinLarge = false
        private set
    var flymeWideRight = false
        private set
    private var flymeFrame: FlymeFrame? = null
    private var screenRatio: Boolean? = null
    // An orientation change can deliver TaskInfo after the first animation frame.
    internal val clientFrame
        get() = flymeFrame?.takeIf {
            host.config.flyme && !expanding && it.crop.width() == logical.width() &&
                (it.crop.height() == logical.height() || it.height == logical.height())
        }
    internal val visibleFrame
        get() = clientFrame?.crop ?: logical

    internal fun updateFrame() {
        val frame = if (host.config.flyme) (info.field("configuration") as Configuration).flymeFrame() else null
        if (frame == flymeFrame) return
        flymeFrame = frame
        if (!logical.isEmpty && !expanding) publishImeBounds()
    }

    // Only an app orientation change selects a new policy. A manual Hyper
    // resize changes the current bounds without changing the next launch frame.
    private fun taskRatio(useTop: Boolean = false) =
        screenRatio?.takeUnless { useTop }
            ?: host.screenRatio(info, useTop).also { screenRatio = it }

    private fun taskGeometry(landscape: Boolean, size: Int = host.config.flymeSize): FlymeGeometry {
        val changed = !logical.isEmpty && this.landscape != landscape
        return host.flymeGeometry(landscape, taskRatio(changed), info.baseIntent.flymeSpecialSize(), size,
            onRight = flymeWideRight, frame = flymeFrame)
    }

    fun flymeResizeFrame(size: Int) = taskGeometry(landscape, size).visible

    private fun pinRange(): Pair<Float, Float> {
        val size = host.flymePinSize(visibleFrame, flymePinLarge)
        val movement = host.flymePinMovement(size.x, size.y)
        return movement.top.toFloat() to movement.bottom.toFloat()
    }

    // The session default is shared, but rotation must preserve each task's own anchor.
    private var miniAnchor = 0f
    private var handleAnchor = .5f
    internal val parkedMini
        get() = mode == Mode.PINNED && from == Mode.MINI
    // Only Flyme keeps a separate off-screen MINI frame behind the handle.
    private val minimizedMini = RectF()
    private val flymeParkedMini
        get() = host.config.flyme && parkedMini
    // Flyme decides at release. Hyper waits until the bubble animation finishes.
    internal var miniMinimized = false
        private set(value) {
            if (field == value) return
            field = value
            publishMiniState(value)
        }

    private fun positionMinimizedMini(center: Float? = null) {
        val size = host.flymePinSize(visibleFrame, flymePinLarge)
        val movement = host.flymePinMovement(size.x, size.y)
        val left = if (right) host.screen.width() else -size.x
        val top = center?.let { it - size.y / 2f }
            ?: mix(movement.top.toFloat(), movement.bottom.toFloat(), miniAnchor).roundToInt().toFloat()
        minimizedMini.set(0f, 0f, size.x.toFloat(), size.y.toFloat())
        minimizedMini.offsetTo(left.toFloat(), host.flymePinTop(top, minimizedMini.height()))
    }

    private fun rememberPin(frame: RectF) {
        val (top, bottom) = pinRange()
        val ratio = if (bottom == top) 0f else ((frame.top - top) / (bottom - top)).coerceIn(0f, 1f)
        miniAnchor = ratio
        host.flymePinPosition = FlymePinPosition(right, ratio)
    }

    fun flymeMini() {
        val (top, bottom) = pinRange()
        val last = host.flymePinPosition
        val side = if (host.wideScreen) flymeWideRight else last?.right ?: true
        mini(side, mix(top, bottom, last?.ratio ?: 0f))
    }

    fun resizeFlymePin(large: Boolean, origin: RectF) {
        if (mode != Mode.MINI || !host.config.flyme || flymePinLarge == large) return
        flymePinLarge = large
        val height = miniBox(right, origin.top).height()
        val top = if (origin.centerY() > host.screen.centerY()) origin.bottom - height else origin.top
        val target = miniBox(right, top)
        rememberPin(target)
        animate(target)
    }
    var from = Mode.NORMAL
    var right = true
    var opening = false
        private set

    var notificationIcon: android.graphics.drawable.Drawable? = null
        private set

    var notificationOpening = false
        private set

    var expanding = false
        private set
    internal var shellFullscreen = false
        private set

    @Volatile var exiting = false
    @Volatile internal var closing = false
    private var removing = false
    var moving = false
    var alpha = 1f
    val box = RectF()
    val normal = RectF()
    // Requested task bounds. Flyme adds the clipped system bars during layout.
    val logical = Rect()
    private val captionHeight
        get() = if (expanding) 0 else logical.captionHeight(host.density)

    private var fullFrame = 0f
    private val captionSpace
        get() = visual.height() * captionHeight / logical.height() * (1 - border) * (1 - fullFrame)

    val topSpace
        get() = captionSpace * (26f / 42)

    val bottomSpace
        get() = captionSpace - topSpace

    private var changed = SystemClock.uptimeMillis()
    val follow = Follow(box, speedProvider = { host.animationSpeed }, render = ::render)
    private val motion = Motion()
    private var shellFinish: (() -> Unit)? = null
    var cover = 0f
    var border = 0f
    var decorAlpha = 1f
    var radius = dp(18).toFloat()
    var barFraction = .32f
    var cornerRight = true
    var corner = 0f
    var hold = 0f
    private val hint = Motion()
    private val press = Motion()
    private val showTip = Runnable {
        cornerRight = box.centerX() <= host.screen.exactCenterX() + 1.5f
        corner(true)
    }
    private val hideTip = Runnable { corner(false) }

    private fun tip() {
        if (host.config.flyme) return
        host.main.removeCallbacks(showTip)
        host.main.removeCallbacks(hideTip)
        host.main.postDelayed(showTip, 450)
    }

    fun corner(show: Boolean, pressed: Boolean = false) {
        host.main.removeCallbacks(showTip)
        host.main.removeCallbacks(hideTip)
        val initial = corner
        hint.play(320) { s, end ->
            corner = mix(initial, if (show) 1f else 0f, if (end) 1f else sine(s / .2f))
            host.decor.invalidate()
        }
        val before = hold
        press.play(300) { s, end ->
            hold = mix(before, if (pressed) 1f else 0f, if (end) 1f else spring(s, .95f, .25f))
            host.decor.invalidate()
        }
        if (show && !pressed) host.main.postDelayed(hideTip, 3000)
    }

    val miniScale
        get() = host.miniScaleFor(logical)

    val scale
        get() = box.width() / logical.width()

    val landscape
        get() = logical.width() > logical.height()

    val immersive
        get() = (info.field("requestedVisibleTypes") as Int) and localBarTypes == 0

    private var lastDirection: Int? = null

    private var pinningNow = false
    internal val isPinning get() = pinningNow
    private var miniSnap: FlymePinSnap? = null
    internal val pullingMini
        get() = mode == Mode.MINI && pinningNow && moving
    internal val enteringHandle
        get() = flymeHandle?.takeIf { mode == Mode.MINI && pinningNow && handleAlpha > 0f }
    private val handleFade = android.view.animation.PathInterpolator(.42f, 0f, .58f, 1f)
    var handleAlpha = 0f
        private set
    internal var handleScale = 1f
        private set
    internal var lastHandleUp = 0L
        private set
    var flymeHandle: RectF? = null
        private set
    var snapshot: Bitmap? = null
        private set

    var flymeExitBar: RectF? = null
        private set
    internal var flymeBarActive = false
        private set
    var flymeBarScale = 1f
        private set
    var snapshotAlpha = 0f
        private set

    internal val settleTarget = RectF()
    internal val animatingFrame get() = moving || !settleTarget.isEmpty
    private var rateRequested = false
    internal val animatingExit get() = exiting && animatingFrame
    val inMotion
        get() = moving || !settleTarget.isEmpty || exiting || pinningNow

    private val settle = Runnable {
        host.iconLaunches.remove(id)
        render()
        if (mode == Mode.MINI) releaseFocus()
    }
    private var pendingShare = false
    private val shareEntry =
        info.baseIntent.component.takeIf {
            info.baseIntent.identifier == SHARE_RELAY_ID
        }
    private val showTranslucentSheet = Runnable {
        if (pendingShare) {
            if (info.field("isTopActivityTransparent") == true) caption.shareBackground()
            revealShare()
        }
    }

    fun onSharePageChanged() {
        if (!pendingShare || !info.isVisible || info.topActivity == null) return
        // An opaque child over the original relay may finish back into it
        // during process startup. Wait for the relay to yield the task.
        if (info.baseActivity != shareEntry && info.field("isTopActivityTransparent") == false)
            revealShare()
    }

    private fun revealShare() {
        host.main.removeCallbacks(showTranslucentSheet)
        pendingShare = false
        animate(RectF(normal), 380, launch = true)
        tip()
    }

    val visible
        get() = !pendingShare && mode != Mode.PINNED && info.isVisible

    internal val dimsBackground
        get() = visible && mode == Mode.NORMAL && !exiting && !closing && !pinningNow

    fun settled() = SystemClock.uptimeMillis() - changed > 450

    fun dp(n: Int) = host.dp(n)

    // Move the complete frame with the keyboard, keeping the saved position and
    // client layout intact. Scale only if the area above the IME is too short.
    val visual: RectF
        get() {
            val r = RectF(box)
            if (host.config.flyme || host.ime == 0 || mode != Mode.NORMAL || !info.focused || exiting) return r
            val limit = host.ime - dp(8)
            if (r.bottom <= limit) return r
            val top = host.safe.top
            val room = (limit - top).toFloat()
            if (room < r.height()) {
                // On phones in landscape the IME can take most of the height. Let
                // the client pan its editor rather than reducing the task to a mini.
                val height = max(room, r.height() * MIN_IME_SCALE)
                val width = r.width() * height / r.height()
                val left = if (r.centerX() > host.screen.exactCenterX()) r.right - width else r.left
                r.set(left, r.top, left + width, r.top + height)
            }
            r.offset(0f, max(top - r.top, limit - r.bottom))
            return r
        }

    class HandoffState(
        val mode: Mode,
        val normal: RectF,
        val logical: Rect,
        val box: RectF,
        val direction: Int?,
        val right: Boolean,
        val miniAnchor: Float,
        val flymeWideRight: Boolean,
        val screenRatio: Boolean?,
        val cover: Float,
        val alpha: Float,
        val decorAlpha: Float,
        val radius: Float,
        val border: Float,
        val opening: Boolean,
        val elapsedMs: Long,
    )

    internal val createdAt = SystemClock.uptimeMillis()

    internal fun handoffState() = HandoffState(
        mode = mode,
        normal = RectF(normal),
        logical = Rect(logical),
        box = RectF(box),
        direction = lastDirection,
        right = right,
        miniAnchor = miniAnchor,
        flymeWideRight = flymeWideRight,
        screenRatio = screenRatio,
        cover = cover,
        alpha = alpha,
        decorAlpha = decorAlpha,
        radius = radius,
        border = border,
        opening = opening,
        elapsedMs = SystemClock.uptimeMillis() - createdAt,
    )

    fun begin(mini: Boolean, saved: Bundle?, source: Launch?, handoff: HandoffState? = null) {
        updateFrame()
        val onRight = saved?.getBoolean("flymeWideRight") ?: (source?.wheelRight == true)
        flymeWideRight = onRight && host.config.flymeRightWindow
        if (shareEntry != null && info.baseActivity == shareEntry)
            host.relays[id] = Relay(shareEntry, caption)
        else if (temporary && info.field("isTopActivityTransparent") == true)
            info.topActivity?.let { host.relays[id] = Relay(it, caption) }
        if (handoff != null) {
            lastDirection = requestedDirection(info.topInfo?.screenOrientation) ?: handoff.direction
            flymeWideRight = handoff.flymeWideRight && host.config.flymeRightWindow
            screenRatio = handoff.screenRatio
            right = handoff.right
            miniAnchor = handoff.miniAnchor
            mode = handoff.mode
            if (lastDirection == handoff.direction && !handoff.logical.isEmpty) {
                normal.set(handoff.normal)
                logical.set(handoff.logical)
            } else if (host.config.flyme) {
                val g = taskGeometry(lastDirection == 2)
                logical.set(g.logical)
                normal.set(g.visible)
            } else {
                val bounds = host.launchBounds(lastDirection == 2, taskRatio())
                val scale = host.initialScale(bounds.width(), bounds.height())
                logical.set(bounds)
                normal.set(
                    bounds.left.toFloat(), bounds.top.toFloat(),
                    bounds.left + bounds.width() * scale,
                    bounds.top + bounds.height() * scale,
                )
                clamp(normal)
                logical.set(host.contentBounds(logical, normal))
            }
            box.set(handoff.box)
            configure()
            stableStyle()
            cover = handoff.cover
            alpha = handoff.alpha
            decorAlpha = handoff.decorAlpha
            radius = handoff.radius
            border = handoff.border
            if (host.config.flyme) Log.i(TAG, "Flyme geometry $id logical=$logical client=$clientFrame normal=$normal scale=$scale")
            val target = RectF(if (mode == Mode.NORMAL) normal else destination())
            val needsAnim =
                handoff.opening ||
                    handoff.cover > 0.01f ||
                    handoff.alpha < 0.99f ||
                    abs(box.width() - target.width()) > 1f ||
                    abs(box.height() - target.height()) > 1f
            if (needsAnim) {
                val baseMs = if (host.config.flyme) 380L else 660L
                val remaining = (baseMs - handoff.elapsedMs).coerceIn(180L, baseMs)
                animate(
                    target,
                    remaining,
                    .95f,
                    .40f,
                    launch = !host.config.flyme && handoff.opening,
                )
            }
            if (mode == Mode.NORMAL && !pendingShare) tip()
            render()
            host.main.postDelayed(settle, 680)
            return
        }
        if (saved != null) {
            flymePinLarge = saved.getBoolean("flymePinLarge", false)
            miniAnchor = saved.getFloat("miniAnchor")
            handleAnchor = saved.getFloat("handleAnchor", .5f)
            mode = Mode.valueOf(saved.getString("mode")!!)
            from = Mode.valueOf(saved.getString("from")!!)
            right = saved.getBoolean("right")
            lastDirection = saved.getInt("direction").takeIf { it != 0 }
            box.set(saved.getParcelable("box", RectF::class.java)!!)
            normal.set(saved.getParcelable("normal", RectF::class.java)!!)
            // A hot reload can restore bounds saved with the old surface offset.
            logical.set(host.contentBounds(saved.getParcelable("logical", Rect::class.java)!!))
            if (flymeParkedMini) {
                val frame = saved.getParcelable("minimizedMini", RectF::class.java)
                if (frame == null || frame.isEmpty) positionMinimizedMini(box.centerY())
                else minimizedMini.set(frame)
            }
            val ratioKey = if (saved.containsKey("screenRatio")) "screenRatio" else "flymeScreenRatio"
            if (saved.containsKey(ratioKey)) screenRatio = saved.getBoolean(ratioKey)
            val oldGeometry = saved.getInt("flymeGeometryVersion", 0) < FLYME_GEOMETRY_VERSION || screenRatio == null
            if (host.config.flyme && (oldGeometry || host.wideScreen && onRight != flymeWideRight)) {
                val g = taskGeometry(lastDirection == 2)
                logical.set(g.logical)
                normal.set(g.visible)
                if (oldGeometry || mode == Mode.NORMAL) box.set(destination())
            } else if (!host.config.flyme && screenRatio == null && taskRatio()) {
                // Upgrade the old default frame, leaving a manually reshaped window alone.
                val previous = host.launchBounds(lastDirection == 2)
                if (logical.width() == previous.width() && logical.height() == previous.height()) {
                    updateHyperBounds(false)
                    box.set(destination())
                }
            }
            configure()
        } else {
            lastDirection = requestedDirection(info.topInfo?.screenOrientation)
            val a = host.safe
            if (host.config.flyme) {
                val g = taskGeometry(lastDirection == 2)
                logical.set(g.logical)
                normal.set(g.visible)
            } else {
                val bounds = host.launchBounds(lastDirection == 2, taskRatio())
                val scale = host.initialScale(bounds.width(), bounds.height())
                logical.set(bounds)
                val stagger = (host.tasks.size - 1) * dp(14)
                val dx = if (!host.wideScreen) 0 else if (host.dockRight) -stagger else stagger
                normal.set(
                    bounds.left + dx.toFloat(), bounds.top + stagger.toFloat(),
                    bounds.left + dx + bounds.width() * scale,
                    bounds.top + stagger + bounds.height() * scale,
                )
            }
            if (source?.drop != null)
                normal.offsetTo(
                    source.drop.x - normal.width() / 2,
                    source.drop.y - normal.height() / 2,
                )
            clamp(normal)
            if (!host.config.flyme) logical.set(host.contentBounds(logical, normal))
            mode = if (mini) Mode.MINI else Mode.NORMAL
            box.set(if (mini) miniBox(true, a.top.toFloat()) else normal)
            if (source?.origin != Origin.HOT) configure()
        }
        stableStyle()
        if (host.config.flyme) Log.i(TAG, "Flyme geometry $id logical=$logical client=$clientFrame normal=$normal scale=$scale")
        if (saved == null) {
            val target = RectF(box)
            if (source?.origin == Origin.HOT) {
                // The task starts at its final scale underneath the moving preview.
                box.set(source.rect)
            } else if (source?.origin == Origin.FULL) {
                box.set(source.rect)
                fullFrame = 1f
                radius = host.displayRadius
                decorAlpha = 0f
                animate(target, 684, .95f, .32f, previous = source.frame, linkage = true)
            } else if (host.config.flyme && !mini && source?.icon == true) {
                alpha = 0f
                decorAlpha = 0f
                animate(target, launch = true)
            } else if (source?.notification == true) {
                box.set(source.rect)
                radius = dp(20).toFloat()
                alpha = 0f
                decorAlpha = 0f
                cover = 1f
                notificationIcon = source.notificationIcon
                animate(target, 526, .88f, .38f, .95f, .34f, launch = true, notification = true)
            } else if (source == null && !mini) {
                // A link has no sidebar icon. Reveal the client only inside its final crop.
                box.inset(box.width() * .075f, box.height() * .075f)
                alpha = 0f
                decorAlpha = 0f
                // Start on the destination page. A translucent sheet that never
                // starts another activity still needs to become interactive.
                pendingShare = info.baseIntent.shareRequest && host.relays.containsKey(id)
                if (pendingShare) host.main.postDelayed(showTranslucentSheet, 1500)
                else animate(target, 380, launch = true)
            } else {
                box.set(source?.rect ?: RectF(host.screen))
                cover = if (source?.icon == true) 1f else 0f
                alpha = if (source == null) 1f else 0f
                decorAlpha = 0f
                // Project the destination radius into the icon. The first app buffer may
                // retain the local radius from this frame even after the leash has grown.
                radius =
                    when {
                        source == null -> 0f
                        source.icon ->
                            radius *
                                (box.width() / target.width() + box.height() / target.height()) / 2
                        else -> dp(12).toFloat()
                    }
                animate(
                    target,
                    if (mini) 520 else 660,
                    if (source?.icon == false) .82f else .95f,
                    .40f,
                    previous = host.split.takeFrame(id),
                    launch = source?.icon == true,
                )
            }
        }
        if (mode == Mode.NORMAL && !pendingShare) tip()
        render()
        host.main.postDelayed(settle, 680)
    }

    private fun configure() {
        val density = host.app.resources.displayMetrics.densityDpi * host.config.density / 100
        val background = mode == Mode.PINNED && !parkedMini
        change(token) {
            bounds(logical)
            dpi(density)
            fullscreenActivities(true)
            noPip(true)
            top(!background)
            focus(this@FloatingTask.mode == Mode.NORMAL)
        }
        miniMinimized = parkedMini
        publishImeBounds()
    }

    internal fun disableFlymeRightWindow() {
        if (!flymeWideRight || exiting) return
        flymeWideRight = false
        if (!host.config.flyme || !host.wideScreen) return
        // MINI and the edge handle keep their own positions until restored to NORMAL.
        normal.set(taskGeometry(landscape).visible)
        if (mode == Mode.NORMAL && !pinningNow) {
            configure()
            animate(normal)
        }
    }

    fun reconfigure(rotated: Boolean = false) {
        if (exiting || closing) return
        if (mode == Mode.MINI && pinningNow) settleMiniPin()
        cancel()
        if (host.config.flyme) {
            val g = taskGeometry(lastDirection == 2)
            logical.set(g.logical)
            normal.set(g.visible)
            clamp(normal)
        } else updateHyperBounds(rotated)
        configure()
        if (rotated && mode == Mode.MINI) {
            val target = destination()
            val start = RectF(target).apply {
                inset(width() * .07f, height() * .07f)
            }
            box.set(start)
            alpha = 0f
            border = 0f
            radius = host.windowRadius(target.width(), true)
            render()
            animate(target, 280, .92f, .28f)
            return
        }
        animate(destination(), 453, pinning = mode == Mode.PINNED)
    }

    private fun updateHyperBounds(rotated: Boolean) {
        val bounds = host.launchBounds(lastDirection == 2, taskRatio())
        val s = host.initialScale(bounds.width(), bounds.height())
        normal.set(
            normal.left,
            normal.top,
            normal.left + bounds.width() * s,
            normal.top + bounds.height() * s,
        )
        if (rotated) normal.offsetTo(bounds.left.toFloat(), bounds.top.toFloat())
        clamp(normal)
        logical.set(host.contentBounds(bounds, normal))
    }

    fun orientation(direction: Int) {
        val orientation = requestedDirection(direction) ?: return
        if (exiting || lastDirection == orientation) return
        lastDirection = orientation
        if ((orientation == 2) == landscape) return
        if (mode == Mode.MINI && pinningNow) settleMiniPin()
        val previous = if (visible && host.decor.isShown) visibleSnapshot() else null
        if (previous == null) {
            rotateTo(direction, orientation, null)
            return
        }
        // Keep the old buffer on screen until Controls has actually submitted its copy.
        motion.stop()
        snapshot = previous
        snapshotAlpha = 1f
        host.decor.viewTreeObserver.registerFrameCommitCallback {
            if (snapshot !== previous) return@registerFrameCommitCallback
            if (lastDirection == orientation) rotateTo(direction, orientation, previous)
            else {
                snapshot = null
                host.decor.invalidate()
            }
        }
        host.decor.invalidate()
    }

    private fun rotateTo(direction: Int, orientation: Int, previous: Bitmap?) {
        val old = if (mode == Mode.NORMAL) RectF(box) else RectF(normal)
        if (host.config.flyme) {
            val g = taskGeometry(orientation == 2)
            normal.set(g.visible)
            clamp(normal)
            logical.set(g.logical)
            configure()
            animate(destination(), 453, pinning = mode == Mode.PINNED, previous = previous)
            return
        }
        val target = host.launchBounds(orientation == 2, taskRatio(useTop = true))
        val s = host.initialScale(target.width(), target.height())
        val w = target.width() * s
        val h = target.height() * s
        normal.set(
            old.centerX() - w / 2,
            old.centerY() - h / 2,
            old.centerX() + w / 2,
            old.centerY() + h / 2,
        )
        clamp(normal)
        logical.set(host.contentBounds(target, normal))
        change(token) { bounds(logical) }
        publishImeBounds()
        Log.i(TAG, "orientation $id $direction $old -> $normal logical=$logical")
        animate(destination(), 453, .95f, .36f, pinning = mode == Mode.PINNED, previous = previous)
    }

    private fun destination() =
        when (mode) {
            Mode.NORMAL -> RectF(normal)
            Mode.MINI -> if (host.config.flyme) {
                val (top, bottom) = pinRange()
                miniBox(right, mix(top, bottom, miniAnchor))
            } else miniBox(right, box.top)
            Mode.PINNED -> if (flymeParkedMini) {
                positionMinimizedMini()
                pinTarget(minimizedMini.centerY())
            } else bubbleBox(right, if (host.config.flyme) handleAnchor * host.screen.height() else box.centerY())
        }

    fun themeChanged() {
        if (shellFullscreen) return
        host.main.removeCallbacks(showTip)
        host.main.removeCallbacks(hideTip)
        hint.stop()
        press.stop()
        handleScale = 1f
        corner = 0f
        hold = 0f
        cancel()
        stableStyle()
        if (host.config.flyme) {
            val geometry = taskGeometry(landscape)
            logical.set(geometry.logical)
            normal.set(geometry.visible)
            configure()
        } else {
            reconfigure()
        }
        box.set(destination())
        render()
    }

    // Match physical screen corners proportionally in Flyme mode too; fall back
    // to Flyme's original min(w, h) / 16f on square displays.
    private fun flymeRadius(frame: RectF) = host.flymeCornerRadius(frame)

    internal fun refreshCornerRadius() {
        if (shellFullscreen || exiting || closing || moving) return
        radius = if (host.config.flyme) {
            if (mode == Mode.PINNED) dp(9).toFloat() else flymeRadius(box)
        } else host.windowRadius(box.width(), mode == Mode.MINI)
        render()
    }

    private fun stableStyle() {
        border = if (mode == Mode.MINI && !host.config.flyme) 1f else 0f
        cover = if (mode == Mode.PINNED) 1f else 0f
        radius = if (host.config.flyme) {
            if (mode == Mode.PINNED) dp(9).toFloat()
            else flymeRadius(box)
        } else host.windowRadius(box.width(), mode == Mode.MINI)
        decorAlpha = if (mode == Mode.NORMAL) 1f else 0f
        barFraction = if (landscape) .21f else .32f
    }

    fun clamp(r: RectF) {
        // FlymeGeometry already reserves the controls and positions the window.
        // Applying the stock safe area again shrinks the task after rotation.
        val a = if (host.config.flyme) host.screen else host.safe
        r.offsetTo(
            r.left.coerceIn(a.left.toFloat(), max(a.left.toFloat(), a.right - r.width())),
            r.top.coerceIn(a.top.toFloat(), max(a.top.toFloat(), a.bottom - r.height())),
        )
    }

    fun miniBox(onRight: Boolean, top: Float) = host.miniDestination(visibleFrame, onRight, top, this)

    fun bubbleBox(onRight: Boolean, center: Float): RectF {
        val a = host.safe
        if (host.config.flyme) {
            val mini = mode == Mode.MINI || mode == Mode.PINNED && from == Mode.MINI
            val w = (if (mini) dp(34) - (10f * host.density).toInt() else dp(24)).toFloat()
            val h = dp(86).toFloat()
            val x = if (onRight) host.screen.width() - w else 0f
            val top = center - h / 2
            val y = if (mini) top.toInt().toFloat() else top.coerceIn(a.top.toFloat(), a.bottom - h)
            return RectF(x, y, x + w, y + h)
        }
        val d = dp(64).toFloat()
        val x = if (onRight) host.screen.width() - dp(24).toFloat() else -dp(40).toFloat()
        val y = (center - d / 2).coerceIn(a.top.toFloat(), a.bottom - d)
        return RectF(x, y, x + d, y + d)
    }

    fun render() {
        if (shellFullscreen || !leash.isValid || host.tasks[id] !== this || (closing && !exiting)) return
        val crop = clientFrame?.let { Rect(it.crop) } ?: Rect(0, 0, logical.width(), logical.height())
        val w = crop.width()
        val h = crop.height()
        // FlymePinWindowInfo keeps the minimized task at full MINI size just
        // outside the display. Only the handler uses the small on-screen box.
        val parked = flymeParkedMini
        val frame = if (parked) minimizedMini else visual
        if (moving && !host.config.flyme && mode != Mode.PINNED) {
            radius = host.windowRadius(frame.width(), mode == Mode.MINI)
        }
        if (moving && host.config.flyme && mode != Mode.PINNED) {
            radius = flymeRadius(frame)
            if (mode == Mode.NORMAL && !flymeBarActive) {
                val ratio = (frame.width() / normal.width()).coerceIn(0f, 1f)
                decorAlpha = ((ratio - .65f) / .35f).coerceIn(0f, 1f)
            }
        }
        val sx = frame.width() / w
        val sy = frame.height() / h
        // The app has already laid out for the destination. Reveal it without stretching.
        val zoom = max(sx, sy)
        val cropToFrame = expanding || notificationOpening
        if (host.config.flyme && expanding) {
            val visibleWidth = (box.width() / zoom).roundToInt().coerceIn(1, w)
            val visibleHeight = (box.height() / zoom).roundToInt().coerceIn(1, h)
            val left = (w - visibleWidth) / 2
            // Reveal the fullscreen layout from the top rather than clipping
            // the app's toolbar out of the first frames on tall displays.
            crop.set(left, 0, left + visibleWidth, visibleHeight)
        } else if (cropToFrame) {
            crop.inset(
                ((w - box.width() / zoom) / 2).roundToInt(),
                ((h - box.height() / zoom) / 2).roundToInt(),
            )
        }
        val scaleX = if (cropToFrame) zoom else sx
        val scaleY = if (cropToFrame) zoom else sy
        val t =
            Transform(
                leash,
                frame.left - crop.left * scaleX,
                frame.top - crop.top * scaleY,
                scaleX,
                scaleY,
                if (host.relays.containsKey(id)) 0f
                else
                    dp(60) *
                        (1 + border / 3) *
                        (1 - cover) *
                        alpha *
                        host.recents.reveal(id) *
                        (1 - caption.backdropAlpha),
                200 + host.tasks.keys.indexOf(id) * 10,
                crop,
                if (parked) flymeRadius(frame) else radius,
                if (parked) 0f else alpha,
                visible || exiting,
                maxCornerRadius = if (!host.config.cornerAuto) {
                    val custom = (if (host.config.cornerRadiusDp >= 0) host.config.cornerRadiusDp else DEFAULT_CORNER_RADIUS_DP) * host.density
                    max(host.displayRadius.takeIf { it > 0f } ?: host.dp(56).toFloat(), custom)
                } else {
                    host.displayRadius.takeIf { it > 0f } ?: host.dp(56).toFloat()
                },
            )
        host.transforms[id] = t
        val transaction = SurfaceControl.Transaction()
        t.applyTo(transaction)
        caption.apply(transaction, t)
        if (host.config.flyme && exiting && !expanding) host.decor.dim.onClosing(this, transaction)
        if (host.config.flyme && mode == Mode.PINNED) host.decor.handles.onPinned(leash, transaction)
        val highRate = host.config.flyme && animatingFrame
        if (highRate != rateRequested) {
            rateRequested = highRate
            if (highRate) transaction.setFrameRate(leash, FLYME_ANIMATION_RATE,
                android.view.Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                android.view.Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
            else transaction.clearFrameRate(leash)
        }
        submit(transaction, highRate)
    }

    private fun submit(transaction: SurfaceControl.Transaction, highRate: Boolean) {
        // Sync with Controls' draw when an overlay drawn on Controls (border, cover,
        // corner hint, snapshot, notification card, or recents fade) shares this frame.
        // Otherwise apply immediately so transitions don't lag behind Shell's apply().
        val syncDecor =
            !(mode == Mode.PINNED && !moving) &&
                ((host.config.flyme && (decorAlpha > 0f || flymeHandle != null)) ||
                    border > .01f ||
                    cover > .01f ||
                    corner > .01f ||
                    snapshot != null ||
                    notificationOpening ||
                    host.recents.reveal(id) != 1f)
        val synced =
            syncDecor &&
                host.decor.isAttachedToWindow &&
                host.decor.visibility == android.view.View.VISIBLE &&
                host.decor.rootSurfaceControl?.applyTransactionOnDraw(transaction) == true
        if (!synced) {
            if (highRate) transaction.matchAnimationFrame()
            transaction.use { it.apply() }
        }
        host.decor.frameChanged(this)
    }

    fun startDrag(bar: Boolean = false) {
        if (pinningNow && mode == Mode.NORMAL) change(token) { focus(true) }
        cancel()
        stableStyle()
        flymeBarActive = bar
        moving = true
    }

    private fun cancel() {
        pendingShare = false
        opening = false
        notificationOpening = false
        motion.stop()
        miniSnap = null
        flymeHandle = null
        flymeExitBar = null
        flymeBarActive = false
        flymeBarScale = 1f
        finishTransition()
        follow.stop()
        settleTarget.setEmpty()
        snapshot = null
        fullFrame = 0f
        pinningNow = false
        alpha = 1f
        moving = false
    }

    private fun animate(
        target: RectF,
        ms: Long = 420,
        z: Float = .95f,
        r: Float = .35f,
        sizeZ: Float = z,
        sizeR: Float = r,
        pinning: Boolean = false,
        fromHandle: Boolean = false,
        fade: Boolean = false,
        previous: Bitmap? = null,
        linkage: Boolean = false,
        launch: Boolean = false,
        notification: Boolean = false,
        leavingMini: Boolean = false,
        toMini: Boolean = false,
        barReturn: Boolean = false,
        transitionFinish: (() -> Unit)? = null,
        done: () -> Unit = {},
    ) {
        val initialFull = fullFrame
        val beginAlpha = if (cover == 1f && !pinning) 0f else alpha
        cancel()
        // cancel() resets alpha to 1f; restore beginAlpha immediately so a render()
        // or Relay transition running before ValueAnimator's first frame cannot flash.
        alpha = beginAlpha
        shellFinish = transitionFinish
        opening = launch
        notificationOpening = notification
        pinningNow = pinning
        flymeBarActive = barReturn
        snapshot = previous
        val to = RectF(target)
        settleTarget.set(to)
        val start = RectF(box)
        // The task slides horizontally at full size. Only the independent handle fades.
        val slideOut = host.config.flyme && pinning && mode != Mode.PINNED
        val slideIn = host.config.flyme && fromHandle
        if (slideOut) {
            flymeHandle = RectF(to)
            to.set(start)
            to.offsetTo(if (right) host.screen.width().toFloat() else -start.width(), start.top)
        } else if (slideIn) {
            flymeHandle = RectF(start)
            start.set(to)
            start.offsetTo(if (right) host.screen.width().toFloat() else -to.width(), to.top)
            box.set(start)
        }
        val initialCover = cover
        val initialBorder = border
        val initialDecor = decorAlpha
        val initialRadius = if (host.config.flyme) min(radius, min(box.width(), box.height()) / 2) else radius
        val initialBar = barFraction
        val small = mode == Mode.MINI && !pinning
        val show = mode == Mode.NORMAL && !exiting && !pinning
        val move = when {
            !host.config.flyme || notification -> null
            slideOut -> FlymeMove.SLIDE_OUT
            slideIn -> FlymeMove.SLIDE_IN
            exiting && fade && small -> FlymeMove.DISMISS_PIN
            exiting && fade -> FlymeMove.CLOSE
            launch && show -> FlymeMove.OPEN
            linkage -> FlymeMove.FROM_FULL
            leavingMini -> FlymeMove.RESTORE
            toMini -> FlymeMove.pin(start, to)
            barReturn -> FlymeMove.BAR_RETURN
            abs(start.width() - to.width()) > 1f -> FlymeMove.RESIZE
            else -> FlymeMove.RETURN
        }
        if (move == FlymeMove.OPEN) {
            start.set(to)
            start.inset(to.width() * .05f, to.height() * .05f)
        }
        if (move == FlymeMove.CLOSE) to.inset(to.width() * .05f, to.height() * .05f)
        if (move != null && initialDecor > 0f && toMini)
            flymeExitBar = RectF(start)
        val speed = host.animationSpeed
        val duration = ((move?.millis ?: ms) / speed).roundToLong().coerceAtLeast(1L)
        motion.play(
            duration,
            {
                pinningNow = false
                flymeHandle = null
                flymeExitBar = null
                finishTransition()
                done()
            },
        ) { rawSeconds, end ->
            val s = rawSeconds * speed
            if (end) {
                settleTarget.setEmpty()
                flymeBarActive = false
                opening = false
                notificationOpening = false
                notificationIcon = null
            }
            snapshotAlpha =
                if (linkage) (1 - spring(s, .90f, .30f)).coerceIn(0f, 1f)
                else 1 - sine((s - .035f) / .19f)
            if (snapshotAlpha == 0f || end) snapshot = null
            val size = if (end) 1f else move?.scale(s) ?: spring(s, sizeZ, sizeR)
            if (move != null) {
                move.bounds(box, start, to, s, size, end)
            } else {
                box.interpolate(start, to, if (end) 1f else spring(s, z, r), size)
            }
            if (slideOut) handleAlpha = handleFade.getInterpolation((s / .2f).coerceAtMost(1f))
            if (slideIn) handleAlpha = 1 - handleFade.getInterpolation((s / .05f).coerceAtMost(1f))
            fullFrame = initialFull * (1 - size)
            cover =
                mix(
                    initialCover,
                    if (pinning) 1f else 0f,
                    if (move != null) size.coerceIn(0f, 1f) else if (end) 1f else spring(if (launch) max(0f, s - .075f) else s, .95f, .30f),
                )
            border = mix(initialBorder, if (small && !host.config.flyme) 1f else 0f, size)
            radius =
                if (host.config.flyme) {
                    val destinationRadius = when {
                        mode == Mode.PINNED -> dp(9).toFloat()
                        else -> flymeRadius(to)
                    }
                    val progress = move?.radiusProgress(s, size) ?: size
                    (if (slideOut || slideIn) destinationRadius else mix(initialRadius, destinationRadius, progress))
                        .coerceIn(0f, min(box.width(), box.height()) / 2)
                }
                else if (notification) mix(initialRadius, host.windowRadius(to.width()), size)
                else if (launch) host.windowRadius(to.width()) * min(box.width() / to.width(), box.height() / to.height())
                else
                    mix(
                        initialRadius,
                        if (exiting) 0f else host.windowRadius(to.width(), small),
                        size,
                    )
            barFraction = mix(initialBar, if (landscape) .21f else .32f, size)
            decorAlpha =
                mix(
                    initialDecor,
                    if (show) 1f else 0f,
                    if (end) 1f
                    else ((s - if (show && beginAlpha < 1) .10f else 0f) / .15f).coerceIn(0f, 1f),
                )
            fadeFlymeBar(initialDecor, s, end)
            alpha =
                when {
                    notification -> sine((s - .035f) / .14f)
                    move == FlymeMove.OPEN -> mix(beginAlpha, 1f, FlymeMove.opacity(s, true))
                    move == FlymeMove.CLOSE -> beginAlpha * (1 - FlymeMove.opacity(s, false))
                    move == FlymeMove.DISMISS_PIN -> beginAlpha
                    fade -> beginAlpha * (1 - sine(s / .30f))
                    slideOut || slideIn -> 1f
                    pinning -> 1 - cover
                    else -> mix(beginAlpha, 1f, sine(s / .15f))
                }
            render()
        }
    }

    private fun fadeFlymeBar(initial: Float, s: Float, end: Boolean) {
        if (flymeExitBar == null) return
        flymeBarScale = .9f + .1f * (1 - s / .22f).coerceAtLeast(0f).pow(5)
        decorAlpha = initial * (1 - s / .15f).coerceAtLeast(0f).pow(3)
        if (end) flymeExitBar = null
    }

    fun rollback(origin: RectF) = animate(origin, pinning = mode == Mode.PINNED)

    // A new DOWN can interrupt the return. Always settle at the saved NORMAL frame.
    internal fun returnFlymeBar() {
        if (!flymeBarActive || !moving) return
        if (box != normal) animate(normal, barReturn = true)
        else {
            moving = false
            flymeBarActive = false
            render()
        }
    }

    fun enterOverview() {
        if (mode != Mode.NORMAL || !visible || exiting || pinningNow) return
        mini(true, host.safe.top.toFloat(), true)
    }

    internal fun settleMiniPin() {
        val handle = RectF(settleTarget)
        cancel()
        changed = SystemClock.uptimeMillis()
        finishPin(handle)
    }

    internal fun pressMiniHandle(down: Boolean, time: Long) {
        if (!down) lastHandleUp = time
        val start = handleScale
        val end = if (down) .9f else 1f
        val response = (2 * PI / sqrt(250.0)).toFloat()
        press.play(550) { seconds, last ->
            handleScale = if (last) end else mix(start, end, spring(seconds, 1f, response))
            host.decor.invalidate()
        }
    }

    // A new pointer can catch the moving MINI or the handle as it slides in.
    internal fun catchMini(onHandle: Boolean): FlymePinSnap? {
        val snap = miniSnap ?: return null
        val handle = enteringHandle
        if (onHandle && handle != null) {
            if (snap.moveHandle) {
                settleTarget.set(handle)
                minimizedMini.offsetTo(minimizedMini.left, box.top)
                rememberPin(minimizedMini)
                handleAnchor = handle.centerY() / host.screen.height()
            }
            settleMiniPin()
            return null
        }
        cancel()
        miniMinimized = false
        stableStyle()
        render()
        return snap
    }

    // A tap and the first MOVE past slop both start from the parked MINI.
    internal fun beginMiniPull() {
        if (minimizedMini.isEmpty) positionMinimizedMini(box.centerY())
        cancel()
        changed = SystemClock.uptimeMillis()
        flymeHandle = RectF(box)
        handleAlpha = 1f
        settleTarget.set(box)
        box.set(minimizedMini)
        box.offsetTo(box.left, host.flymePinTop(box.top, box.height()))
        mode = Mode.MINI
        moving = true
        pinningNow = true
        stableStyle()
        // The Pin stayed on top while parked. Only its stacking order can change.
        host.raise(this, false)
        change(token) { order(true) }
    }

    internal fun dragMiniHandle(origin: RectF, dx: Int, dy: Int) {
        val handle = flymeHandle ?: return
        handle.offsetTo(origin.left + dx, origin.top + dy)
        // MiniModeHandlerWindow.e1 moves the app twice as far for the first
        // two thirds of the handler width, then keeps a constant leading offset.
        val lead = dp(34) * 2 / 3
        if (abs(dx) >= lead) handleAlpha = 0f
        box.offsetTo(
            minimizedMini.left + dx + dx.coerceIn(-lead, lead),
            host.flymePinTop(minimizedMini.top + dy, minimizedMini.height()),
        )
        render()
    }

    internal fun flingMini(snap: FlymePinSnap, vx: Float, vy: Float) {
        moving = false
        // FlymePinWindowControllerImpl.moveWindowWithAnimation sets the flag at
        // release. A vertical fling along the edge keeps the existing state.
        miniMinimized = snap.minimized
        val handleStart = flymeHandle
        val startAlpha = handleAlpha
        val bounds = snap.bounds
        right = bounds.centerX() > host.screen.centerX()
        pinningNow = snap.minimized
        miniSnap = snap
        changed = SystemClock.uptimeMillis()
        val target: RectF
        var slide: PinSpring? = null
        if (snap.minimized) {
            target = RectF(bounds)
            target.offsetTo(target.left, host.flymePinTop(target.top, target.height()))
            minimizedMini.set(target)
            from = Mode.MINI
            val handle = pinTarget(target.centerY())
            settleTarget.set(handle)
            if (snap.moveHandle && handleStart != null) {
                rememberPin(target)
                flingMiniHandle(handleStart, target, vy)
                return
            }
            flymeHandle = handle
            handleAlpha = if (handleStart == null) 0f else 1f
            if (handleStart == null) {
                // The 34dp handler window rests 10dp beyond the display edge.
                val offset = if (right) dp(34) else -dp(34)
                slide = PinSpring(handle.left + offset, handle.left, 0f, .78f)
            }
        } else {
            target = miniBox(right, bounds.top.toFloat())
            right = target.centerX() > host.screen.centerX()
            settleTarget.set(target)
        }
        rememberPin(target)
        val damping = if (snap.minimized) 1f else .75f
        val x = PinSpring(box.left, target.left, vx, damping)
        val y = PinSpring(box.top, target.top, vy, damping)
        val speed = host.animationSpeed
        // The springs stop independently. The animator only bounds their lifetime.
        motion.play((1500 / speed).roundToLong().coerceAtLeast(1L)) { rawSeconds, end ->
            val seconds = rawSeconds * speed
            box.offsetTo(x.at(seconds), y.at(seconds))
            if (snap.minimized) {
                cover = handleFade.getInterpolation((seconds / .2f).coerceAtMost(1f))
                // MiniModeHandlerWindow shows the handle from outside the display
                // 200 ms after starting the window fling.
                if (slide != null && seconds >= .2f) {
                    handleAlpha = 1f
                    flymeHandle?.offsetTo(slide.at(seconds - .2f), settleTarget.top)
                }
            } else if (handleStart != null) {
                handleAlpha = startAlpha * (1 - handleFade.getInterpolation((seconds / .05f).coerceAtMost(1f)))
                if (seconds >= .05f) flymeHandle = null
            }
            if (end || x.settled && y.settled && (slide == null || slide.settled)) {
                if (snap.minimized) return@play settleMiniPin()
                motion.stop()
                miniSnap = null
                flymeHandle = null
                settleTarget.setEmpty()
                box.set(target)
            }
            render()
        }
    }

    // MiniModeHandlerWindow.flingToTarget drives both surfaces from the
    // handler's vertical spring. The app's horizontal travel stops at the edge.
    private fun flingMiniHandle(handle: RectF, target: RectF, vy: Float) {
        val start = RectF(box)
        val left = handle.left
        val top = handle.top
        val distance = settleTarget.top - top
        if (distance == 0f) return settleMiniPin()
        val limit = if (host.wideScreen) 2000f else 8000f
        val y = PinSpring(top, settleTarget.top, vy.coerceIn(-limit, limit))
        handleAlpha = 1f
        val speed = host.animationSpeed
        motion.play((1500 / speed).roundToLong().coerceAtLeast(1L)) { rawSeconds, end ->
            val current = y.at(rawSeconds * speed)
            if (end || y.settled) return@play settleMiniPin()
            val progress = (current - top) / distance
            handle.offsetTo(mix(left, settleTarget.left, progress), current)
            box.offsetTo(
                mix(start.left, target.left, min(1f, progress)),
                mix(start.top, target.top, progress),
            )
            render()
        }
    }

    fun mini(onRight: Boolean, top: Float, overview: Boolean = false) {
        changed = SystemClock.uptimeMillis()
        mode = Mode.MINI
        right = onRight
        change(token) {
            focus(false)
            top(true)
            if (!overview) order(true)
        }
        if (!overview) releaseFocus()
        val target = miniBox(right, top)
        if (host.config.flyme) rememberPin(target)
        animate(target, if (overview) 468 else 510, .95f, .40f, toMini = true)
    }

    fun releaseFocus() {
        val list = host.recentTasks()
        if (list.none { it.taskId == id && it.focused }) return
        val next = list.firstOrNull {
            it.taskId != id &&
                it.isVisible &&
                (it.mode == 1 || host.tasks[it.taskId]?.mode == Mode.NORMAL)
        }
        if (next != null) atm.call("setFocusedTask", next.taskId)
    }

    fun restore(previous: Boolean = false, wheelRight: Boolean? = null) {
        if (shellFullscreen || exiting || closing) return
        if (mode == Mode.MINI && host.recents.leaveOverview(id)) return
        if (previous && flymeParkedMini) {
            beginMiniPull()
            flingMini(host.flymePinSnap(box), 0f, 0f)
            return
        }
        changed = SystemClock.uptimeMillis()
        val oldMode = mode
        mode = if (previous) from else Mode.NORMAL
        if (host.config.flyme) {
            // A mini can settle on the opposite edge if its preferred slot is occupied.
            // Use its actual destination even when tapped during the settling animation.
            val side = when {
                wheelRight != null -> wheelRight
                host.wideScreen && oldMode == Mode.MINI && mode == Mode.NORMAL ->
                    (settleTarget.takeUnless { it.isEmpty } ?: box).centerX() > host.screen.centerX()
                else -> null
            }
            if (side != null) {
                flymeWideRight = side && host.config.flymeRightWindow
                normal.set(taskGeometry(landscape).visible)
            }
            configure()
        }
        if (oldMode == Mode.MINI && mode == Mode.NORMAL && !host.config.flyme) {
            normal.offsetTo(
                if (right) box.right - normal.width() else box.left,
                box.centerY() - normal.height() / 2,
            )
            clamp(normal)
        }
        change(token) {
            top(true)
            focus(this@FloatingTask.mode == Mode.NORMAL)
            order(true)
        }
        if (!host.config.flyme) {
            // The task stayed visible to WM. Keep its first frame hidden until
            // the bubble starts fading out, even when restoring straight to NORMAL.
            if (miniMinimized) alpha = 0f
            miniMinimized = false
            publishImeBounds()
        }
        host.raise(this, false)
        if (mode == Mode.NORMAL) {
            atm.call("setFocusedTask", id)
            tip()
        }
        val target = destination()
        if (host.config.flyme && mode == Mode.MINI) rememberPin(target)
        animate(target, if (previous) 540 else 390, .95f, if (previous) .4f else .3f, fromHandle = oldMode == Mode.PINNED, leavingMini = oldMode == Mode.MINI && mode == Mode.NORMAL)
    }

    private fun pinTarget(center: Float): RectF {
        val target = bubbleBox(right, center)
        val edge = host.sidebar.handleRect
        val avoidHandle = !host.config.flyme && host.dockRight == right && !edge.isEmpty
        val gap = dp(6).toFloat()
        val others =
            host.tasks.values
                .filter { it !== this && (it.mode == Mode.PINNED || it.pinningNow) && it.right == right }
                .map { RectF(it.settleTarget.takeUnless { r -> r.isEmpty } ?: it.box) }
        val blockers = if (avoidHandle) others + edge else others
        val startTop = target.top
        var wrapped = false
        for (i in 0..blockers.size + 1) {
            val hitBottom =
                blockers.filter { RectF.intersects(it, target) }.maxOfOrNull { it.bottom } ?: break
            var nextTop = hitBottom + gap
            if (nextTop + target.height() > host.safe.bottom) {
                if (!wrapped) {
                    wrapped = true
                    nextTop = host.safe.top.toFloat()
                } else {
                    target.offsetTo(target.left, startTop)
                    break
                }
            }
            target.offsetTo(target.left, nextTop)
        }
        if (host.config.flyme) handleAnchor = target.centerY() / host.screen.height()
        return target
    }

    private fun finishPin(target: RectF) {
        box.set(target)
        mode = Mode.PINNED
        alpha = 1f
        cover = 1f
        render()
        if (parkedMini) miniMinimized = true
        else change(token) {
            top(false)
            order(false)
            focus(true)
        }
    }

    fun pin(onRight: Boolean, center: Float) {
        if (!host.config.edge && mode != Mode.PINNED) return
        right = onRight
        val target = pinTarget(center)
        if (mode == Mode.PINNED) {
            animate(target, 520, .78f, .6f, 1f, .35f, pinning = true)
            return
        }
        from = mode
        changed = SystemClock.uptimeMillis()
        change(token) { focus(false) }
        animate(target, if (from == Mode.MINI) 710 else 835, .78f, .60f, 1f, .35f, pinning = true) {
            finishPin(target)
        }
    }

    fun resizeTo(rect: RectF, reshape: Boolean) {
        clamp(rect)
        val resized = rect.height() != normal.height() || host.config.flyme && rect.bottom != normal.bottom
        normal.set(rect)
        if (reshape) {
            logical.bottom =
                logical.top + (rect.height() * logical.width() / rect.width()).roundToInt()
            change(token) { bounds(host.contentBounds(logical)) }
        }
        if (resized || reshape) publishImeBounds()
        animate(normal, if (reshape) 180 else 345, .95f, .28f)
    }

    fun fling(origin: RectF) {
        val width = origin.width() * .2f
        val height = origin.height() * .2f
        val top = origin.top + (box.width() - width) / 2
        exit(
            true,
            end =
                RectF(
                    origin.centerX() - width / 2,
                    top,
                    origin.centerX() + width / 2,
                    top + height,
                ),
        )
    }

    private fun finishTransition() {
        val done = shellFinish ?: return
        shellFinish = null
        done()
    }

    fun closeFromShell(done: () -> Unit) {
        exiting = true
        removing = true
        val end = RectF(box).apply { if (!host.config.flyme) inset(width() * .2f, height() * .2f) }
        animate(end, 300, .95f, .34f, fade = true, transitionFinish = done)
    }

    internal fun finishPreemptedFullscreen() {
        if (host.tasks[id] !== this) return
        shellFinish = null
        dispose(restoreSurface = false)
    }

    internal fun expandFromShell(
        animation: FullscreenTransition,
        isPreempted: () -> Boolean = { false },
        done: () -> Unit,
    ) {
        if (isPreempted() || host.tasks[id] !== this) return done()
        shellFinish = done
        val move = animation.move
        val initialDecor = if (animation.rotating) 0f else decorAlpha
        val initialBorder = if (animation.rotating) 0f else border
        if (animation.rotating) {
            border = 0f
            decorAlpha = 0f
            host.decor.invalidate()
        }
        settleTarget.set(animation.target)
        val speed = host.animationSpeed
        motion.play(((move?.millis ?: 620) / speed).roundToLong().coerceAtLeast(1L), ::dispose) { rawSeconds, end ->
            if (isPreempted()) return@play
            val s = rawSeconds * speed
            val size = if (end) 1f else move?.scale(s) ?: spring(s, .95f, .38f).coerceAtMost(1f)
            // Flyme finishes translation and radius together, at 250 ms for MINI.
            val position = if (end) 1f else move?.radiusProgress(s, size) ?: spring(s, .85f, .55f)
            val transaction = SurfaceControl.Transaction()
            val frame = animation.applyFrame(transaction, box, size, position)
            radius = frame.radius
            if (move == null) {
                border = initialBorder * (1f - size)
                decorAlpha = initialDecor * (1f - s / .15f).coerceAtLeast(0f)
            } else {
                fadeFlymeBar(initialDecor, s, end)
            }
            submit(transaction, move != null)
        }
    }

    fun exit(close: Boolean, animated: Boolean = true, end: RectF? = null, split: Int? = null) {
        if (exiting) return
        val removeTask = close && host.config.flyme && host.config.flymeRemoveOnClose
        if (close && visible && !temporary && !removeTask) host.recents.background(this)
        exiting = true
        val target =
            end
                ?: if (close) RectF(box).apply { if (!host.config.flyme) inset(width() * .2f, height() * .2f) }
                else RectF(host.screen)
        fun reset() = Change(token).apply {
            focus(true)
            top(false)
            noPip(false)
            fullscreenActivities(split != null)
            dpi(0)
            if (shellFullscreen) fullscreen()
            else {
                mode(0)
                bounds(Rect())
            }
            if (split == null) order(!close)
        }
        val finish = finish@{
            if ((temporary && close) || removeTask) {
                // WM may retain the exiting surface for a second CLOSE transition.
                // Never restore its fullscreen transform in onTaskVanished.
                removing = true
                if (leash.isValid) SurfaceControl.Transaction().use {
                    it.setVisibility(leash, false).setAlpha(leash, 0f).apply()
                }
                change(token) { remove() }
                return@finish
            }
            host.transforms.remove(id)
            if (close && split == null) {
                // Keep the closing surface hidden while WM reorders it to back; calling
                // resetSurface(alpha=1, visible=true) inside commitWithFrame can still
                // land before WM finishes reordering and flash the raw task at (0, 0).
                val outgoing = leash.copyForTask()
                reset().commitWithFrame { frame ->
                    frame.use {
                        it.setLayer(outgoing, 0)
                            .setScale(outgoing, 1f, 1f)
                            .setCrop(outgoing, null)
                            .setPosition(outgoing, 0f, 0f)
                            .setVisibility(outgoing, false)
                            .setAlpha(outgoing, 0f)
                        it.call("setCornerRadius", outgoing, 0f)
                        it.call("setShadowRadius", outgoing, 0f)
                        it.apply()
                    }
                    outgoing.release()
                }
                dispose(restoreSurface = true)
                return@finish
            }
            if (split != null) host.split.enter(info, split, target, reset()) else reset().commit()
            dispose()
        }
        when {
            !animated || mode == Mode.PINNED -> finish()
            close ->
                animate(
                    target,
                    if (mode == Mode.MINI) 470 else 300,
                    .95f,
                    .34f,
                    fade = true,
                    done = finish,
                )
            split == null -> {
                val source = host.transforms.remove(id) ?: return finish()
                cancel()
                host.main.removeCallbacks(settle)
                shellFullscreen = true
                expanding = true
                if (host.config.flyme && decorAlpha > 0f) flymeExitBar = RectF(box)
                host.decor.changed()
                requestFullscreen(reset(), source)
            }
            else -> {
                val old = if (visible && !host.config.flyme) taskSnapshot(id) else null
                expanding = true
                target.round(logical)
                change(token) {
                    bounds(logical)
                    dpi(0)
                }
                animate(
                    target,
                    420,
                    .85f,
                    .55f,
                    .95f,
                    .38f,
                    previous = old,
                    done = finish,
                )
            }
        }
    }

    private fun clearHint() {
        if (rateRequested && leash.isValid) {
            SurfaceControl.Transaction().use { it.clearFrameRate(leash).apply() }
            rateRequested = false
        }
        caption.release()
        host.main.removeCallbacks(showTranslucentSheet)
        host.main.removeCallbacks(showTip)
        host.main.removeCallbacks(hideTip)
        host.main.removeCallbacks(settle)
        hint.stop()
        press.stop()
    }

    fun save(): Bundle {
        clearHint()
        if (pinningNow && mode != Mode.PINNED) {
            mode = Mode.PINNED
            if (!parkedMini) change(token) {
                top(false)
                order(false)
            }
        }
        if (moving || exiting) box.set(destination())
        if (!settleTarget.isEmpty && !exiting)
            box.set(if (mode == Mode.NORMAL) normal else settleTarget)
        cancel()
        return Bundle().apply {
            putParcelable("info", info)
            putParcelable("leash", leash)
            putInt("flymeGeometryVersion", FLYME_GEOMETRY_VERSION)
            screenRatio?.let { putBoolean("screenRatio", it) }
            putFloat("miniAnchor", miniAnchor)
            putFloat("handleAnchor", handleAnchor)
            if (flymeParkedMini && !minimizedMini.isEmpty)
                putParcelable("minimizedMini", RectF(minimizedMini))
            putBoolean("flymePinLarge", flymePinLarge)
            putString("mode", mode.name)
            putString("from", from.name)
            putBoolean("right", right)
            putBoolean("flymeWideRight", flymeWideRight)
            putInt("direction", lastDirection ?: 0)
            putParcelable("box", box)
            putParcelable("normal", normal)
            putParcelable("logical", logical)
        }
    }

    private fun resetSurface(t: SurfaceControl.Transaction, surface: SurfaceControl) {
        t.setLayer(surface, 0)
            .setScale(surface, 1f, 1f)
            .setAlpha(surface, 1f)
            .setCrop(surface, null)
            .setPosition(surface, 0f, 0f)
        t.call("setCornerRadius", surface, 0f)
        t.call("setShadowRadius", surface, 0f)
        if (mode == Mode.PINNED) t.setVisibility(surface, true)
    }

    fun dismissRemoved() {
        closing = true
        if (exiting || shellFullscreen) return
        exiting = true
        removing = true
        if (leash.isValid) SurfaceControl.Transaction().use {
            it.setVisibility(leash, false).setAlpha(leash, 0f).apply()
        }
        dispose()
    }

    fun dispose(restoreSurface: Boolean = true) {
        val isClosing = closing || id in host.closingIds
        host.closingIds.remove(id)
        host.pendingOpenTransitions.remove(id)
        miniMinimized = false
        host.relays.remove(id)
        host.iconLaunches.remove(id)
        val shellOwnsLeash =
            (shellFullscreen && shellFinish != null) || id in host.vanishedAnimating
        cancel()
        clearHint()
        host.transforms.remove(id)
        host.tasks.remove(id)
        host.recents.sync()
        val delayedCloseReset = exiting && !expanding && !removing && !temporary
        if (exiting && !expanding && !removing) {
            val now = SystemClock.uptimeMillis()
            host.recentlyExited[id] = now
            host.main.postDelayed({ host.recentlyExited.remove(id, now) }, 1000L)
        }
        if (restoreSurface && leash.isValid && !shellOwnsLeash && !removing && !isClosing && !(temporary && exiting && !expanding)) {
            if (delayedCloseReset) {
                // Reset geometry immediately while keeping the surface hidden so a rapid
                // relaunch never inherits a stale freeform scale/crop or flashes fullscreen.
                val closingLeash = leash
                SurfaceControl.Transaction().use {
                    it.setLayer(closingLeash, 0)
                        .setScale(closingLeash, 1f, 1f)
                        .setCrop(closingLeash, null)
                        .setPosition(closingLeash, 0f, 0f)
                        .setVisibility(closingLeash, false)
                        .setAlpha(closingLeash, 0f)
                    it.call("setCornerRadius", closingLeash, 0f)
                    it.call("setShadowRadius", closingLeash, 0f)
                    it.apply()
                }
                host.cancelPendingCloseReset(id)
                lateinit var taskReset: Runnable
                taskReset = Runnable {
                    val entry = host.pendingCloseResets[id]
                    if (entry != null && entry.second === taskReset &&
                        host.pendingCloseResets.remove(id, entry)
                    ) {
                        if (closingLeash.isValid &&
                            id !in host.tasks &&
                            id !in host.vanishedAnimating &&
                            !host.vanishedPinning.containsKey(id) &&
                            !host.recentQuickstep.containsKey(id)
                        ) {
                            SurfaceControl.Transaction().use {
                                resetSurface(it, closingLeash)
                                it.apply()
                            }
                        }
                        closingLeash.release()
                    }
                }
                host.pendingCloseResets[id] = closingLeash to taskReset
                host.main.postDelayed(taskReset, 150L)
                host.decor.forget(this)
                return
            }
            if (host.vanishedPinning.containsKey(id)) {
                // Keep the task leash hidden while WM prepares the fullscreen relaunch transition
                // so the raw freeform surface never flashes at (0, 0) before QuickstepLaunch starts.
                SurfaceControl.Transaction().use {
                    it.setVisibility(leash, false)
                        .setAlpha(leash, 0f)
                        .setLayer(leash, 0)
                        .setScale(leash, 1f, 1f)
                        .setCrop(leash, null)
                        .setPosition(leash, 0f, 0f)
                    it.call("setCornerRadius", leash, 0f)
                    it.call("setShadowRadius", leash, 0f)
                    it.apply()
                }
                leash.release()
                host.decor.forget(this)
                return
            }
            SurfaceControl.Transaction().use {
                resetSurface(it, leash)
                it.apply()
            }
            // Keep id in host.dirtyCorners until FreeformTaskTransitionObserver
            // clears cornerRadius/shadowRadius on the next fullscreen transition.
            val resetLeash = leash.copyForTask()
            host.main.postDelayed(
                {
                    if (resetLeash.isValid &&
                        id !in host.tasks &&
                        id !in host.vanishedAnimating &&
                        !host.vanishedPinning.containsKey(id) &&
                        !host.recentQuickstep.containsKey(id)
                    ) {
                        SurfaceControl.Transaction().use {
                            resetSurface(it, resetLeash)
                            it.apply()
                        }
                    }
                    resetLeash.release()
                },
                64L,
            )
        }
        leash.release()
        host.decor.forget(this)
    }
}

internal data class FlymePinPosition(val right: Boolean, val ratio: Float)

fun Windows.miniScaleFor(logical: Rect): Float {
    if (config.flyme) {
        val fraction = if (logical.width() > logical.height()) .5f else .28f
        return minOf(screen.width(), screen.height()) * fraction / logical.width()
    }
    return minOf(.25f, safe.width() * .46f / logical.width(), safe.height() * .55f / logical.height())
}

fun Windows.miniDestination(
    logical: Rect,
    onRight: Boolean,
    top: Float,
    task: FloatingTask? = null,
): RectF {
    val a = safe
    val w: Float
    val h: Float
    val x: Float
    val minTop: Float
    val maxTop: Float
    if (config.flyme) {
        val size = flymePinSize(logical, task?.flymePinLarge == true)
        val movement = flymePinMovement(size.x, size.y)
        w = size.x.toFloat()
        h = size.y.toFloat()
        x = (if (onRight) movement.right else movement.left).toFloat()
        minTop = movement.top.toFloat()
        maxTop = max(minTop, flymePinTop(movement.bottom.toFloat(), h))
    } else {
        val scale = miniScaleFor(logical)
        w = logical.width() * scale
        h = logical.height() * scale
        x = if (onRight) a.right - dp(6) - w else a.left + dp(6).toFloat()
        minTop = a.top.toFloat()
        maxTop = max(minTop, (if (ime > 0) min(a.bottom, ime) else a.bottom) - dp(10) - h)
    }
    val requested = top.coerceIn(minTop, maxTop)
    var y = requested
    val occupied = tasks.values
        .filter { it !== task && it.mode == Mode.MINI && (config.flyme || it.right == onRight) }
        .map { it.settleTarget.takeUnless { r -> r.isEmpty } ?: it.box }
        .sortedBy { it.top }
    val gap = dp(17)
    if (config.flyme) {
        // Two portrait mini windows can be taller than a landscape display.
        // Prefer the requested edge, then the opposite edge for this rotation only.
        fun slot(left: Float): RectF? {
            val neighbours = occupied.filter { it.left < left + w && it.right > left }
            val candidates = mutableListOf(requested)
            for (frame in neighbours) {
                candidates += frame.bottom + gap
                candidates += frame.top - gap - h
            }
            val free = candidates.filter { y0 ->
                y0 in minTop..maxTop && neighbours.none { y0 < it.bottom && y0 + h > it.top }
            }.minByOrNull { abs(it - requested) } ?: return null
            return RectF(left, free, left + w, free + h)
        }
        return slot(x) ?: slot(screen.width() - x - w) ?: RectF(x, requested, x + w, requested + h)
    }
    for (other in occupied) {
        if (y < other.bottom && y + h > other.top) y = other.bottom + gap
    }
    if (y > maxTop) y = requested
    return RectF(x, y, x + w, y + h)
}
