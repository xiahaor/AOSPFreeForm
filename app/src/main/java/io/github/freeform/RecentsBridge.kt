package io.github.freeform

import android.app.WallpaperManager
import android.content.*
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.os.*
import android.util.Log
import android.view.*

internal val LAUNCHERS = setOf("com.android.launcher3", "com.google.android.apps.nexuslauncher")

// Match RecentTasks.loadRecentsComponent even when a different app handles HOME.
internal val Context.recentsPackage: String
    get() = resources.getString(
        resources.getIdentifier("config_recentsComponentName", "string", "android")
    ).substringBefore('/')

private const val TO_SHELL = "$PACKAGE.RECENTS"
internal const val TO_HOME = "$PACKAGE.QUICKSTEP"

enum class Origin {
    FULL,
    HOT,
}

// Only the initial Binder exchange crosses ActivityManager. Snapshots travel through
// ResultReceiver so their hardware buffers never become broadcast extras.
abstract class RecentsChannel(val app: android.app.Application) : BroadcastReceiver() {
    private val home = app.packageName != SYSTEM_UI
    private val target = if (home) SYSTEM_UI else app.recentsPackage
    internal var peer: ResultReceiver? = null
        private set
    private val receiver =
        object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(resultCode: Int, resultData: Bundle) {
                receive(Intent().replaceExtras(resultData))
            }
        }

    private fun connect(event: String) {
        app.sendBroadcast(
            Intent(if (home) TO_SHELL else TO_HOME).apply {
                setPackage(target)
                addFlags(Intent.FLAG_RECEIVER_FOREGROUND or Intent.FLAG_RECEIVER_REGISTERED_ONLY)
                putExtra("event", event)
                putExtra("receiver", receiver)
            },
            "android.permission.STATUS_BAR_SERVICE",
        )
    }

    fun listen() {
        app.registerReceiver(
            this,
            IntentFilter(if (home) TO_HOME else TO_SHELL),
            "android.permission.STATUS_BAR_SERVICE",
            null,
            Context.RECEIVER_EXPORTED,
        )
        connect(if (home) "ready" else "connect")
    }

    override fun onReceive(context: Context, intent: Intent) {
        intent.getParcelableExtra("receiver", ResultReceiver::class.java)?.let { peer = it }
        when (intent.getStringExtra("event")) {
            "connect" -> connect("ready")
            "linked", "corners" -> receive(intent)
            "ready" -> {
                connect("linked")
                receive(intent)
            }
        }
    }

    abstract fun receive(intent: Intent)

    fun signal(event: String, id: Int = -1, data: Intent.() -> Unit = {}) {
        val message =
            Intent().apply {
                putExtra("event", event)
                putExtra("id", id)
                data()
            }
        peer?.send(0, message.extras)
    }
}

fun Canvas.preview(bitmap: Bitmap?, box: RectF, radius: Float, paint: Paint) {
    save()
    clipPath(Path().apply { addRoundRect(box, radius, radius, Path.Direction.CW) })
    if (bitmap != null) {
        val source = Rect(0, 0, bitmap.width, bitmap.height)
        val targetRatio = box.width() / box.height()
        val sourceRatio = bitmap.width.toFloat() / bitmap.height
        if (sourceRatio < targetRatio) {
            source.bottom = (bitmap.width / targetRatio).toInt()
        } else if (sourceRatio > targetRatio) {
            val width = (bitmap.height * targetRatio).toInt()
            source.inset((bitmap.width - width) / 2, 0)
        }
        drawBitmap(bitmap, source, box, paint)
    } else drawColor(0xff55575c.toInt())
    restore()
}

class RecentsBridge(private val host: Windows) : RecentsChannel(host.app) {
    @Volatile var connected = false
    private var overview = false
    private val wallpaper by lazy {
        val wall =
            (app.getSystemService(WallpaperManager::class.java).drawable as? BitmapDrawable)?.bitmap
        wall?.let {
            var image = it
            for (size in listOf(360, 180, 90, 45, 22, 12)) image =
                Bitmap.createScaledBitmap(image, size, size * 2, true)
            image
        }
    }
    private val curtain =
        object : View(app) {
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
            val box = RectF()
            private val clipPath = Path()
            private val strokeRect = RectF()
            var border = 0f
            var image: Bitmap? = null
            var resizedImage: Bitmap? = null
            var blend = 0f
            var radius = 0f
            var targets = 0f
            private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textAlign = Paint.Align.CENTER
            }

            private fun target(c: Canvas, x: Float, mini: Boolean) {
                val u = minOf(width, height) / 1200f
                c.save()
                c.translate(x, 346 * u)
                c.scale(u, u)
                paint.color = Color.argb((targets * 108).toInt(), 36, 40, 48)
                c.drawCircle(0f, 0f, 75f, paint)
                paint.style = Paint.Style.STROKE
                paint.strokeWidth = 4.5f
                paint.color = Color.argb((targets * 255).toInt(), 255, 255, 255)
                if (mini) {
                    c.drawRoundRect(-23f, -29f, 23f, 29f, 7f, 7f, paint)
                    c.drawRoundRect(-4f, -18f, 12f, 7f, 3f, 3f, paint)
                } else {
                    c.drawRoundRect(-23f, -22f, 23f, -4f, 5f, 5f, paint)
                    c.drawRoundRect(-23f, 5f, 23f, 23f, 5f, 5f, paint)
                }
                paint.style = Paint.Style.FILL
                c.restore()
            }

            override fun onDraw(canvas: Canvas) {
                if (hotId >= 0) {
                    for (t in host.tasks.values) if (t.visible && t.id != hotId) {
                        clipPath.rewind()
                        clipPath.addRoundRect(t.visual, t.radius, t.radius, Path.Direction.CW)
                        canvas.clipOutPath(clipPath)
                    }
                }
                if (flymeSwipe && !landing) {
                    hintPaint.textSize = host.density * 13f
                    canvas.drawText("停顿将应用悬浮", width * .5f, host.dp(57).toFloat(), hintPaint)
                    return
                }
                if (targets > 0f) {
                    val x =
                        if (width > height) width * .16f
                        else minOf(width, height) * 176f / 1200
                    target(canvas, x, false)
                    target(canvas, width - x, true)
                }
                if (border > 0f && !box.isEmpty) {
                    paint.color = Color.argb((border * 78).toInt(), 255, 255, 255)
                    val r = host.dp(11) * border / 2
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = 2 * r
                    strokeRect.set(box)
                    strokeRect.inset(-r, -r)
                    canvas.drawRoundRect(
                        strokeRect,
                        radius + r,
                        radius + r,
                        paint,
                    )
                    paint.style = Paint.Style.FILL
                }
                if (hotId >= 0 && !landing) return
                paint.alpha = 255
                canvas.preview(image, box, radius, paint)
                resizedImage?.let {
                    paint.alpha = (blend * 255).toInt()
                    canvas.preview(it, box, radius, paint)
                }
            }
        }
    private val motion = Motion()
    private val contentMotion = Motion()
    private var showing = false
    private var attached = false
    private var flymeSwipe = false
    private var hotId = -1
    private var landing = false
    private var prepared = emptyList<FloatingTask>()
    private var focusedBefore: FloatingTask? = null
    private val follow = Follow(curtain.box, .29f, speedProvider = { host.animationSpeed }) { curtain.invalidate() }
    private var controlsReady = false
    private var drawn = false
    private var waiting = false
    private var fading = false
    private var frameRetries = 0
    private var frameFallback = false
    private val resizeTimeout = Runnable { clear() }
    private var landed = false
    private var home = false

    fun prepare() {
        if (!connected) {
            host.overview()
            return
        }
        prepared = host.tasks.values.filter { it.mode == Mode.NORMAL && it.visible && !it.exiting }
        focusedBefore = prepared.firstOrNull { it.info.focused }
        // Shell cancels recents if a focusable always-on-top task joins the transition.
        for (task in prepared) change(task.token) { focus(false) }
    }

    private fun release(restore: Boolean = false) {
        for (task in prepared) if (
            host.tasks[task.id] === task && task.mode == Mode.NORMAL && !task.exiting
        )
            change(task.token) { focus(true) }
        val previous = focusedBefore
        if (
            restore &&
                previous != null &&
                host.tasks[previous.id] === previous &&
                previous.visible &&
                previous.mode == Mode.NORMAL &&
                !previous.exiting
        ) {
            atm.call("setFocusedTask", previous.id)
        }
        prepared = emptyList()
        focusedBefore = null
        if (!showing) detachCurtain()
    }

    fun start() {
        listen()
    }

    fun warm() = attach()

    var deferRecents = false
        set(value) {
            if (field == value) return
            field = value
            if (connected) sendDeferRecents()
        }

    private fun sendDeferRecents() {
        signal("defer-recents") { putExtra("defer", deferRecents) }
    }

    fun sync() {
        if (connected) signal("tasks") { putExtra("active", host.tasks.keys.toIntArray()) }
    }

    fun sendViewport() {
        if (connected) signal("viewport") { putExtra("bounds", host.viewport) }
    }

    fun detach() {
        app.unregisterReceiver(this)
        clear()
    }

    fun background(task: FloatingTask) {
        // Publish through WM before the exit hides the task. Quickstep enables
        // its screenshot action from the actual snapshot, not our overlay.
        val snapshot = task.visibleSnapshot(updateCache = true) ?: return
        if (!connected) return
        val thumb =
            if (snapshot.width <= 576) snapshot
            else
                Bitmap.createScaledBitmap(
                    snapshot,
                    576,
                    snapshot.height * 576 / snapshot.width,
                    true,
                )
        signal("background", task.id) {
            putExtra("frame", thumb)
            putExtra("token", task.token as Parcelable)
            putExtra("ratio", task.visibleFrame.width().toFloat() / task.visibleFrame.height())
        }
    }

    fun leaveOverview(id: Int): Boolean {
        if (!overview) return false
        overview = false
        signal("home", id)
        return true
    }

    override fun receive(intent: Intent) {
        val event = intent.getStringExtra("event")
        val id = intent.getIntExtra("id", -1)
        if (event == "ready") {
            connected = true
            sync()
            sendDeferRecents()
            sendViewport()
            host.main.post { signal("wall") { putExtra("wall", wallpaper) } }
            return
        }
        if (!host.active()) return
        when (event) {
            "flyme-corner" -> {
                val e = intent.getParcelableExtra("motion", MotionEvent::class.java) ?: return
                try { host.wheel.motion(e, intent.getBooleanExtra("navHidden", false)) } finally { e.recycle() }
            }
            "overview" -> {
                overview = true
                prepared = emptyList()
                focusedBefore = null
                host.overview()
            }
            "left" -> {
                overview = false
                release()
            }
            "release" -> release(intent.getBooleanExtra("restore", false))
            "restore" -> host.tasks[id]?.takeIf { it.mode == Mode.MINI && !it.exiting && !it.closing }?.restore()
            "open" -> {
                val start = intent.getParcelableExtra("start", RectF::class.java)!!
                host.source(id, start, icon = true)
                val task = host.recentTasks().firstOrNull { it.taskId == id }
                val bounds = task?.let(host::frameFor) ?: host.launchBounds()
                atm.call(
                    "startActivityFromRecents",
                    id,
                    options(host.contentBounds(bounds)).toBundle(),
                )
            }
            "flyme-hold" -> begin(id, flyme = true)
            "hold" -> begin(id)
            "hover",
            "split",
            "back" -> if (hotId == id) hover(event)
            "outline",
            "land" ->
                if (hotId == id && !landing) {
                    val rect = intent.getParcelableExtra("rect", RectF::class.java)!!
                    val nextRadius = intent.getFloatExtra("radius", 0f)
                    val changed =
                        event == "land" ||
                            curtain.box != rect ||
                            kotlin.math.abs(curtain.radius - nextRadius) > 0.5f
                    curtain.box.set(rect)
                    curtain.radius = nextRadius
                    if (event == "land") land() else if (changed) curtain.invalidate()
                }
            "cancel" -> if (hotId == id) clear()
            "mini" ->
                if (hotId == id) {
                    home = true
                    handoff()
                }
        }
    }

    private fun attach() {
        if (attached) return
        val lp = host.layout("Preview", -1, -1)
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        @Suppress("DEPRECATION")
        val maxRate = host.wm.defaultDisplay?.supportedModes?.maxOfOrNull { it.refreshRate } ?: 0f
        if (maxRate > 0f) lp.preferredRefreshRate = maxRate
        curtain.alpha = 0f
        host.wm.addView(curtain, lp)
        attached = true
    }

    private fun detachCurtain() {
        if (!attached) return
        host.wm.removeViewImmediate(curtain)
        attached = false
    }

    private fun show() {
        if (showing) return
        attach()
        curtain.alpha = 1f
        showing = true
        curtain.invalidate()
    }

    private fun begin(id: Int, flyme: Boolean = false) {
        clear(keepAttached = true)
        hotId = id
        flymeSwipe = flyme
        curtain.box.setEmpty()
        if (flyme) {
            show()
            curtain.image = taskSnapshot(id)
            return
        }
        val task = host.recentTasks().firstOrNull { it.taskId == id }
        val logical = task?.let(host::frameFor) ?: host.launchBounds()
        val dest = host.miniDestination(logical, true, host.screen.height() * .087f)
        signal("goal", id) { putExtra("rect", dest) }
        show()
        motion.play(210) { s, end ->
            curtain.targets = if (end) 1f else sine(s / .21f)
            curtain.invalidate()
        }
        // Keep the snapshot for the release, never paint it over a live tile.
        curtain.image = taskSnapshot(id)?.takeUnless { it.isTransparentFrame() }
    }

    private fun hover(event: String) {
        val t = curtain.targets
        val b = curtain.border
        motion.play(130) { s, end ->
            val p = if (end) 1f else sine(s / .13f)
            curtain.border = mix(b, if (event == "back") 0f else 1f, p)
            curtain.targets = mix(t, if (event == "back") 1f else 0f, p)
            curtain.invalidate()
        }
    }

    private fun land() {
        val task =
            host.recentTasks().firstOrNull { it.taskId == hotId && it.standard && it.mode == 1 }
                ?: return clear()
        landing = true
        host.main.postDelayed(resizeTimeout, 1200)
        val dest = host.miniDestination(host.frameFor(task), true, host.safe.top.toFloat())
        val radius = curtain.radius
        val border = curtain.border
        val targets = curtain.targets
        val release = if (flymeSwipe) RectF(curtain.box) else null
        if (release == null) follow.move(dest)
        // Resize behind the opaque preview while it is still moving. The last
        // part of the spring must already show the destination layout.
        Log.i(TAG, "mini from recents $hotId from ${curtain.box} to $dest")
        curtain.viewTreeObserver.registerFrameCommitCallback {
            if (landing && hotId == task.taskId) {
                signal("covered", hotId)
                host.convert(task, Launch(dest, null, false, Origin.HOT))
            }
        }
        val speed = host.animationSpeed
        motion.play(
            ((if (release != null) FlymeMove.MOVE_PIN.millis else 505) / speed).toLong().coerceAtLeast(1L),
            {
                landed = true
                handoff()
            },
        ) { rawSeconds, end ->
            val s = rawSeconds * speed
            if (release != null) {
                val move = FlymeMove.MOVE_PIN
                move.bounds(curtain.box, release, dest, s, move.scale(s), end)
                curtain.radius = host.flymeCornerRadius(curtain.box)
                curtain.invalidate()
                return@play
            }
            val p = if (end) 1f else spring(s, .95f, .4f)
            if (end) {
                follow.stop()
                curtain.box.set(dest)
            }
            curtain.targets = targets * (1 - sine(s / .13f))
            curtain.radius = mix(radius, host.windowRadius(dest.width(), small = true), p)
            curtain.border = mix(border, .65f, p)
            curtain.invalidate()
        }
    }

    private fun Bitmap.isTransparentFrame(): Boolean {
        if (!hasAlpha()) return false
        return runCatching {
            val soft =
                if (config == Bitmap.Config.HARDWARE) copy(Bitmap.Config.ARGB_8888, false)
                else this
            try {
                val w = soft.width
                val h = soft.height
                if (w <= 0 || h <= 0) return@runCatching true
                for (fy in 1..3) {
                    for (fx in 1..3) {
                        if ((soft.getPixel(w * fx / 4, h * fy / 4) ushr 24) >= 16) {
                            return@runCatching false
                        }
                    }
                }
                true
            } finally {
                if (soft !== this) soft.recycle()
            }
        }.getOrDefault(false)
    }

    private fun handoff() {
        val task = host.tasks[hotId]
        if (task == null) {
            if (hotId >= 0 && landed) clear()
            return
        }
        if (!home || !landed || fading || (curtain.blend < 1f && !frameFallback)) return
        fade(task)
    }

    fun vanished(id: Int) {
        if (id == hotId && landing && !fading) clear()
    }

    fun hold(source: Launch, start: () -> Unit) {
        if (source.origin == Origin.HOT || source.frame == null) {
            start()
            return
        }
        motion.stop()
        curtain.box.set(source.rect)
        curtain.image = source.frame
        curtain.radius = 0f
        show()
        curtain.viewTreeObserver.registerFrameCommitCallback {
            if (showing && curtain.image === source.frame) start()
        }
        curtain.invalidate()
    }

    fun reveal(id: Int) = if (id == hotId && landing) 1f - curtain.alpha else 1f

    fun commitMini(id: Int, operation: Change) {
        operation.commitWithFrame { transaction ->
            transaction.use { t ->
                host.transforms[id]?.applyTo(t)
                t.addTransactionCommittedListener(host.app.mainExecutor) {
                    if (id == hotId) {
                        drawn = true
                        host.tasks[id]?.let(::visible)
                    }
                }
                t.apply()
            }
        }
    }

    private val frameReady =
        object : Runnable {
            override fun run() {
                val task = host.tasks[hotId]
                if (task == null) {
                    waiting = false
                    if (landing) clear()
                    return
                }
                if (!controlsReady || fading || !task.visible) {
                    waiting = false
                    return
                }
                val frame = task.visibleSnapshot(updateCache = true)
                if (
                    frame != null &&
                        frame.width == task.visibleFrame.width() &&
                        frame.height == task.visibleFrame.height()
                ) {
                    if (frame.isTransparentFrame()) {
                        if (frameRetries++ < 8) {
                            host.main.postDelayed(this, 32)
                        } else {
                            waiting = false
                            frameFallback = true
                            handoff()
                        }
                        return
                    }
                    Log.i(TAG, "mini content ready ${task.id} ${frame.width}x${frame.height}")
                    curtain.resizedImage = frame
                    contentMotion.play(
                        100,
                        {
                            curtain.image = frame
                            curtain.resizedImage = null
                            handoff()
                        },
                    ) { seconds, end ->
                        curtain.blend = if (end) 1f else sine(seconds / .1f)
                        curtain.invalidate()
                    }
                } else host.main.postDelayed(this, 32)
            }
        }

    fun visible(task: FloatingTask) {
        if (task.id != hotId || !drawn || !controlsReady || waiting || fading || !task.visible)
            return
        waiting = true
        curtain.postOnAnimation(frameReady)
    }

    private fun fade(task: FloatingTask) {
        host.main.removeCallbacks(resizeTimeout)
        fading = true
        motion.play(170, ::clear) { seconds, end ->
            val p = (seconds / .17f).coerceIn(0f, 1f)
            curtain.alpha = if (end) 0f else 1 - p * p * (3 - 2 * p)
            task.render()
        }
    }

    fun appeared(task: FloatingTask) {
        sync()
        if (task.id == hotId && landing) {
            host.decor.viewTreeObserver.registerFrameCommitCallback {
                if (host.tasks[hotId] === task) {
                    controlsReady = true
                    visible(task)
                }
            }
            host.decor.invalidate()
            return
        }
        if (!showing || task.snapshot !== curtain.image) return
        val preview = curtain.image
        host.decor.viewTreeObserver.registerFrameCommitCallback {
            if (showing && curtain.image === preview) clear()
        }
        host.decor.invalidate()
    }

    fun clear(keepAttached: Boolean = false) {
        val task = host.tasks[hotId]
        host.main.removeCallbacks(resizeTimeout)
        host.main.removeCallbacks(frameReady)
        hotId = -1
        flymeSwipe = false
        controlsReady = false
        drawn = false
        waiting = false
        fading = false
        frameRetries = 0
        frameFallback = false
        contentMotion.stop()
        curtain.resizedImage = null
        curtain.blend = 0f
        landing = false
        landed = false
        home = false
        follow.stop()
        curtain.targets = 0f
        motion.stop()
        if (!keepAttached) detachCurtain()
        showing = false
        curtain.alpha = if (keepAttached) 0f else 1f
        task?.render()
        curtain.border = 0f
        curtain.image = null
    }
}
