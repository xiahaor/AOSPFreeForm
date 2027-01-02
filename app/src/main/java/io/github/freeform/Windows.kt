package io.github.freeform

import android.app.*
import android.app.ActivityManager.RunningTaskInfo
import android.content.*
import android.content.pm.ActivityInfo
import android.graphics.*
import android.os.*
import android.provider.Settings
import android.util.Log
import android.view.*
import io.github.libxposed.api.XposedModule
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.*

data class Launch(
    val rect: RectF,
    val drop: PointF? = null,
    val icon: Boolean = true,
    val origin: Origin? = null,
    val frame: Bitmap? = null,
    val wheelRight: Boolean? = null,
    val notification: Boolean = false,
    val notificationIcon: android.graphics.drawable.Drawable? = null,
)

class Relay(val component: ComponentName, val caption: TaskCaption)

internal const val NAVIGATION_PANEL = 2024 // TYPE_NAVIGATION_BAR_PANEL
internal const val TASK_REMOVED = "$PACKAGE.TASK_REMOVED"

class Windows(val app: Application, private val prefs: SharedPreferences, loader: ClassLoader) {
    val main = Handler(Looper.getMainLooper())
    val wm = app.getSystemService(WindowManager::class.java)
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    @Volatile var config = Config.load(prefs)
    val tasks = linkedMapOf<Int, FloatingTask>()
    val relays = ConcurrentHashMap<Int, Relay>()

    fun takeRelay(outgoing: Any, incoming: Any): TaskCaption? {
        val previous = outgoing.call("getActivityComponent") as? ComponentName ?: return null
        val next = incoming.call("getActivityComponent") as? ComponentName ?: return null
        if (previous.packageName != next.packageName) return null
        val id =
            if (Build.VERSION.SDK_INT >= 37) {
                val task = outgoing.call("getActivityTransitionInfo")!!.call("getTaskId") as Int
                if (incoming.call("getActivityTransitionInfo")!!.call("getTaskId") != task)
                    return null
                task
            } else {
                relays.entries
                    .firstOrNull {
                        it.value.component == previous &&
                            transforms[it.key]?.crop?.width() ==
                                (incoming.call("getEndAbsBounds") as Rect).width()
                    }
                    ?.key ?: return null
            }
        val relay = relays[id] ?: return null
        if (relay.component != previous) return null
        relays.remove(id, relay)
        return relay.caption
    }

    val iconLaunches = ConcurrentHashMap.newKeySet<Int>()
    val transforms = ConcurrentHashMap<Int, Transform>()
    internal val dirtyCorners = ConcurrentHashMap.newKeySet<Int>()
    internal val vanishedPinning = ConcurrentHashMap<Int, Long>()
    internal val recentQuickstep = ConcurrentHashMap<Int, Long>()
    internal val pendingCloseResets = ConcurrentHashMap<Int, Pair<SurfaceControl, Runnable>>()
    internal val recentlyExited = ConcurrentHashMap<Int, Long>()
    private val recentFullscreen = ConcurrentHashMap<Int, VanishedFullscreen>()
    internal val vanishedAnimating = ConcurrentHashMap.newKeySet<Int>()
    internal val activeVanished = ConcurrentHashMap<IBinder, () -> Unit>()
    internal val pendingOpenTransitions = ConcurrentHashMap<Int, Long>()
    internal val closingIds = ConcurrentHashMap.newKeySet<Int>()
    internal val supersededIds = ConcurrentHashMap.newKeySet<Int>()

    private fun isLauncherHandoff(prev: FloatingTask, next: RunningTaskInfo): Boolean {
        if (prev.exiting || prev.closing || prev.shellFullscreen || prev.temporary) return false
        if (next.baseIntent.temporaryWindow) return false
        if (SystemClock.uptimeMillis() - prev.createdAt > 2500L) return false
        val prevIntent = prev.info.baseIntent
        val nextIntent = next.baseIntent
        if (prevIntent.action != Intent.ACTION_MAIN || !prevIntent.hasCategory(Intent.CATEGORY_LAUNCHER))
            return false
        if (nextIntent.action != Intent.ACTION_MAIN || !nextIntent.hasCategory(Intent.CATEGORY_LAUNCHER))
            return false
        val prevPkg = prev.info.baseActivity?.packageName ?: prevIntent.component?.packageName ?: return false
        val nextPkg = next.baseActivity?.packageName ?: nextIntent.component?.packageName ?: return false
        return prevPkg == nextPkg && prevIntent.component != nextIntent.component
    }

    internal fun hasPendingOpen(id: Int): Boolean {
        val time = pendingOpenTransitions[id] ?: return false
        if (SystemClock.uptimeMillis() - time > 500L) {
            pendingOpenTransitions.remove(id, time)
            return false
        }
        return true
    }

    internal fun cancelPendingCloseReset(id: Int) {
        pendingCloseResets.remove(id)?.let { (sc, runnable) ->
            main.removeCallbacks(runnable)
            sc.release()
        }
    }

    internal fun resetVanishedLeash(id: Int, sc: SurfaceControl?) {
        if (sc == null) return
        if (sc.isValid && id !in tasks && id !in vanishedAnimating) {
            SurfaceControl.Transaction().use {
                it.setLayer(sc, 0)
                    .setScale(sc, 1f, 1f)
                    .setAlpha(sc, 1f)
                    .setCrop(sc, null)
                    .setPosition(sc, 0f, 0f)
                it.call("setCornerRadius", sc, 0f)
                it.call("setShadowRadius", sc, 0f)
                it.apply()
            }
            dirtyCorners.remove(id)
        }
        sc.release()
    }

    internal fun hasRecentFullscreen(id: Int, token: Any): Boolean {
        val entry = recentFullscreen[id] ?: return false
        if (entry.token != token || SystemClock.uptimeMillis() - entry.time > 350L) {
            if (recentFullscreen.remove(id, entry)) {
                vanishedAnimating.remove(id)
                resetVanishedLeash(id, entry.leash)
            }
            return false
        }
        return true
    }

    internal fun takeRecentFullscreen(id: Int, token: Any): VanishedFullscreen? {
        val entry = recentFullscreen[id] ?: return null
        if (!recentFullscreen.remove(id, entry)) return null
        if (entry.token == token && SystemClock.uptimeMillis() - entry.time <= 350L) {
            return entry
        }
        vanishedAnimating.remove(id)
        resetVanishedLeash(id, entry.leash)
        return null
    }
    val notifications = Notifications(this)
    val sidebar = Sidebar(this)
    var catalog = LauncherCatalog(this)
        private set
    private val screenRatios = ConcurrentHashMap<String, Boolean>()
    private val launcherChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // A replacement sends PACKAGE_ADDED once the new package is ready.
            if (intent.action == Intent.ACTION_PACKAGE_REMOVED &&
                intent.getBooleanExtra(Intent.EXTRA_REPLACING, false)) return
            intent.data?.schemeSpecificPart?.let { screenRatios.remove(it) }
            catalog = catalog.replacement()
            catalog.preload()
        }
    }
    val wheel = FlymeWheel(this)
    internal var flymePinPosition: FlymePinPosition? = null
    // Share SystemUI's Shell component, including after an LSPosed reload.
    internal val wmComponent by lazy {
        val factory = loader.loadClass("com.android.systemui.SystemUIAppComponentFactoryBase")
        val field = factory.declaredFields.firstOrNull { it.name == "systemUIInitializer" }
        val initializer = field?.apply { isAccessible = true }?.get(null)
        initializer?.call("getWMComponent")
    }
    val split = Split(this)
    val recents = RecentsBridge(this)
    private val sources = ConcurrentHashMap<String, Launch>()

    fun iconLaunch(task: RunningTaskInfo): Boolean {
        if (
            task.taskId in iconLaunches ||
                sources[task.taskId.toString()]?.icon == true ||
                notifications.matches(task)
        )
            return true
        val pkg =
            task.baseActivity?.packageName ?: task.baseIntent.component?.packageName ?: return false
        return sources[pkg]?.icon == true
    }

    fun overview() {
        if (tasks.isEmpty()) return
        decor.overview()
        val normals = tasks.values.filter { it.visible && it.mode == Mode.NORMAL && !it.exiting }
        normals.forEach { it.enterOverview() }
    }

    fun source(key: Any, rect: RectF, drop: PointF? = null, icon: Boolean = false, wheelRight: Boolean? = null) {
        val value = Launch(rect, drop = drop, icon = icon, wheelRight = wheelRight)
        sources[key.toString()] = value
        main.postDelayed({ sources.remove(key.toString(), value) }, 3000)
    }

    val decor = Controls(this)
    private val pendingMini = mutableMapOf<Int, Any>()
    var ime = 0
        private set

    private var keyboardTop = 0
    val typing
        get() = keyboardTop != 0 || ime != 0

    private val keyboardMotion = Motion()
    private var pendingKeyboard: Int? = null
    private val keyboardFrame = Choreographer.FrameCallback {
        val top = pendingKeyboard ?: return@FrameCallback
        pendingKeyboard = null
        if (top != keyboardTop) moveKeyboard(top)
    }

    // Visibility and frame changes can arrive separately in the same frame.
    // A show/hide/show burst should leave the running animation alone.
    fun keyboard(top: Int) {
        if (closed || (pendingKeyboard ?: keyboardTop) == top) return
        if (pendingKeyboard == null) Choreographer.getInstance().postFrameCallback(keyboardFrame)
        pendingKeyboard = top
    }

    private fun resetKeyboard() {
        Choreographer.getInstance().removeFrameCallback(keyboardFrame)
        pendingKeyboard = null
        keyboardMotion.stop()
        keyboardTop = 0
        ime = 0
    }

    private fun moveKeyboard(top: Int) {
        keyboardTop = top
        if (tasks.isEmpty()) {
            keyboardMotion.stop()
            ime = top
            return
        }
        val start = if (ime == 0) screen.height() else ime
        val end = if (top == 0) screen.height() else top
        keyboardMotion.play(if (top == 0) 180 else 230) { seconds, last ->
            ime =
                if (last) top
                else
                    mix(
                            start.toFloat(),
                            end.toFloat(),
                            sine(seconds / if (top == 0) .18f else .23f),
                        )
                        .roundToInt()
            // Flyme adjusts the client in WindowBars. Only its controls follow
            // the keyboard here, so leave the task surface to its own animation.
            if (config.flyme) decor.changed()
            else tasks.values.forEach {
                if (it.mode == Mode.NORMAL && (it.info.focused || last)) it.render()
            }
        }
    }

    private var closed = false
    val density
        get() = app.resources.displayMetrics.density

    fun dp(n: Int) = (n * density).roundToInt()

    private var metrics = wm.currentWindowMetrics
    val screen
        get() = metrics.bounds

    var viewport: RectF? = null
        private set

    fun observeViewport(entry: XposedModule) {
        val global = Class.forName("android.view.WindowManagerGlobal")
        val manager = global.call("getInstance")!!
        // The unscaled navigation panel fills the gap beside the one-handed
        // display. Its actual bounds include live resizing and side changes.
        fun bounds(lp: WindowManager.LayoutParams): RectF? {
            if (lp.type != NAVIGATION_PANEL || lp.y <= 0) return null
            val w = screen.width()
            val h = screen.height()
            if (lp.y + lp.height != h || (lp.x != 0 && lp.x + lp.width != w)) return null
            val gap = w * lp.y.toFloat() / h
            if (lp.width != gap.roundToInt()) return null
            val left = if (lp.x == 0) gap else 0f
            return RectF(left, lp.y.toFloat(), left + w - gap, h.toFloat())
        }
        fun update(area: RectF?) {
            if (viewport == area) return
            val resize = viewport != null && area != null
            viewport = area
            if (resize) sidebar.resizeHandle() else sidebar.refresh()
            recents.sendViewport()
        }
        for (method in
            global.declaredMethods.filter {
                it.name in listOf("addView", "updateViewLayout", "removeView") &&
                    it.parameterTypes.firstOrNull() == View::class.java
            }) {
            entry.hook(method).intercept { chain ->
                val attrs =
                    if (method.name == "removeView") (chain.getArg(0) as View).layoutParams
                    else chain.getArg(1)
                val area = (attrs as? WindowManager.LayoutParams)?.let(::bounds)
                val result = chain.proceed()
                if (area != null)
                    main.post { update(if (method.name == "removeView") null else area) }
                result
            }
        }
        // Hot reload can attach while the phone is already in one-handed mode.
        val roots = manager.call("getWindowViews") as List<*>
        viewport = roots.firstNotNullOfOrNull {
            bounds((it as View).layoutParams as WindowManager.LayoutParams)
        }
    }

    val wideScreen
        get() = screen.width() > screen.height()

    val dockRight
        get() = if (wideScreen) config.wideRight else config.right

    val safe: Rect
        get() {

            val bars =
                metrics.windowInsets.getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
            return Rect(
                bars.left + dp(6),
                bars.top + dp(8),
                metrics.bounds.width() - bars.right - dp(6),
                metrics.bounds.height() - bars.bottom - dp(16),
            )
        }

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
        main.removeCallbacks(refresh)
        main.postDelayed(refresh, 60)
    }
    private val refresh = Runnable {
        val before = config
        config = Config.load(prefs)
        if (!before.enabled && config.enabled) enableMultiWindow()
        if (before.flymeRightWindow && !config.flymeRightWindow)
            tasks.values.forEach { it.disableFlymeRightWindow() }
        if (
            before.enabled != config.enabled ||
                before.theme != config.theme ||
                before.notification != config.notification ||
                before.headsUp != config.headsUp ||
                before.ongoingNotifications != config.ongoingNotifications
        )
            notifications.refresh()
        if (!config.enabled) {
            recents.clear()
            split.clear()
            tasks.values.toList().forEach { it.exit(false, false) }
        } else if (
            config.flyme && config.flymeSize != before.flymeSize ||
                config.width != before.width ||
                config.height != before.height ||
                config.density != before.density
        ) {
            tasks.values.forEach { it.reconfigure() }
        } else if (config.cornerAuto != before.cornerAuto || config.cornerRadiusDp != before.cornerRadiusDp) {
            tasks.values.forEach { it.refreshCornerRadius() }
        }
        if (before != config) {
            sidebar.refresh()
            wheel.hide()
            if (before.theme != config.theme) {
                decor.detach()
                tasks.values.forEach { it.themeChanged() }
                if (active() && tasks.isNotEmpty()) decor.attach()
            }
        }
    }

    private val power = app.getSystemService(PowerManager::class.java)
    private val lockState = KeyguardManager.KeyguardLockedStateListener { locked ->
        if (!closed) syncOverlays(locked)
    }

    private fun syncOverlays(locked: Boolean = keyguard.isKeyguardLocked) {
        if (locked || !power.isInteractive) {
            recents.clear()
            sidebar.hide()
            wheel.hide()
            decor.detach()
        } else {
            sidebar.ensure()
            if (tasks.isNotEmpty() || split.drawing) decor.attach()
        }
    }

    private val taskRemoved =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (sentFromPackage != "android") return
                val id = intent.getIntExtra("task", -1)
                if (id >= 0) removed(id)
            }
        }

    private val events =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    REQUEST_TASK_STATE -> tasks.values.forEach {
                        it.publishImeBounds()
                        if (it.miniMinimized) it.publishMiniState(true)
                    }
                    Intent.ACTION_CONFIGURATION_CHANGED -> {
                        val old = Rect(screen)
                        metrics = wm.currentWindowMetrics
                        val rotated =
                            old.width() != screen.width() || old.height() != screen.height()
                        if (rotated) resetKeyboard()
                        sidebar.refresh()
                        wheel.hide()
                        tasks.values.forEach { it.reconfigure(rotated) }
                    }
                    Intent.ACTION_SCREEN_OFF -> syncOverlays(true)
                    Intent.ACTION_USER_UNLOCKED -> catalog.preload()
                    Intent.ACTION_USER_PRESENT,
                    Intent.ACTION_SCREEN_ON -> syncOverlays()
                    Intent.ACTION_CLOSE_SYSTEM_DIALOGS -> { sidebar.dismiss(); wheel.hide() }
                }
            }
        }

    fun launchers() =
        app.packageManager
            .queryIntentActivities(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                0,
            )
            .distinctBy { it.activityInfo.packageName }
            .filter { it.activityInfo.packageName != PACKAGE }

    private val packages =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (sentFromPackage != PACKAGE) return
                val reply =
                    intent.getParcelableExtra("result", ResultReceiver::class.java) ?: return
                val pending = goAsync()
                java.util.concurrent.ForkJoinPool.commonPool().execute {
                    try {
                        val pm = app.packageManager
                        val list = launchers()
                        reply.send(
                            0,
                            Bundle().apply {
                                putStringArray(
                                    "packages",
                                    list.map { it.activityInfo.packageName }.toTypedArray(),
                                )
                                putStringArray(
                                    "labels",
                                    list.map { it.loadLabel(pm).toString() }.toTypedArray(),
                                )
                                putBooleanArray(
                                    "system",
                                    list
                                        .map {
                                            it.activityInfo.applicationInfo.flags and
                                                android.content.pm.ApplicationInfo.FLAG_SYSTEM != 0
                                        }
                                        .toBooleanArray(),
                                )
                                putLongArray(
                                    "installed",
                                    list
                                        .map {
                                            pm.getPackageInfo(it.activityInfo.packageName, 0)
                                                .firstInstallTime
                                        }
                                        .toLongArray(),
                                )
                                putLongArray(
                                    "updated",
                                    list
                                        .map {
                                            pm.getPackageInfo(it.activityInfo.packageName, 0)
                                                .lastUpdateTime
                                        }
                                        .toLongArray(),
                                )
                            },
                        )
                    } finally {
                        pending.finish()
                    }
                }
            }
        }

    private val external =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!active()) return
                val pkg = intent.getStringExtra("package") ?: return
                val r = dp(24).toFloat()
                val origin = RectF(-r, -r, r, r)
                origin.offset(safe.exactCenterX(), safe.exactCenterY())
                launch(pkg, origin)
            }
        }

    private fun enableMultiWindow() {
        val resolver = app.contentResolver
        for (key in listOf("force_resizable_activities", "enable_non_resizable_multi_window")) {
            try {
                if (Settings.Global.getInt(resolver, key, 0) != 1 &&
                    !Settings.Global.putInt(resolver, key, 1)
                ) Log.w(TAG, "Failed to enable $key")
            } catch (e: SecurityException) {
                Log.w(TAG, "Cannot enable $key", e)
            }
        }
    }

    fun start(saved: ArrayList<Bundle>?) {
        if (config.enabled) enableMultiWindow()
        keyguard.addKeyguardLockedStateListener(app.mainExecutor, lockState)
        recents.start()
        prefs.registerOnSharedPreferenceChangeListener(listener)
        app.registerReceiver(external, IntentFilter(OPEN), Context.RECEIVER_EXPORTED)
        app.registerReceiver(packages, IntentFilter(APP_LIST), Context.RECEIVER_EXPORTED)
        app.registerReceiver(launcherChanges, IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }, Context.RECEIVER_NOT_EXPORTED)
        app.registerReceiver(
            taskRemoved,
            IntentFilter(TASK_REMOVED),
            "android.permission.STATUS_BAR_SERVICE",
            null,
            Context.RECEIVER_EXPORTED,
        )
        app.registerReceiver(
            events,
            IntentFilter().apply {
                addAction(REQUEST_TASK_STATE)
                addAction(Intent.ACTION_CONFIGURATION_CHANGED)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_UNLOCKED)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            },
            Context.RECEIVER_NOT_EXPORTED,
        )
        catalog.preload()
        main.post {
            saved?.forEach { b ->
                val task = b.getParcelable("info", RunningTaskInfo::class.java)!!
                val leash = b.getParcelable("leash", SurfaceControl::class.java)!!
                if (leash.isValid) appear(task, leash, b)
            }
            syncOverlays()
        }
    }

    fun detach(): ArrayList<Bundle> {
        closed = true
        keyguard.removeKeyguardLockedStateListener(lockState)
        resetKeyboard()
        recents.detach()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        app.unregisterReceiver(external)
        app.unregisterReceiver(packages)
        app.unregisterReceiver(launcherChanges)
        app.unregisterReceiver(taskRemoved)
        app.unregisterReceiver(events)
        pendingCloseResets.keys.toList().forEach(::cancelPendingCloseReset)
        main.removeCallbacksAndMessages(null)
        notifications.detach()
        split.clear()
        sidebar.hide()
        wheel.hide()
        decor.detach()
        tasks.values.filter { it.shellFullscreen }.forEach { it.dispose() }
        val saved = ArrayList(tasks.values.toList().map { it.save() })
        return saved
    }

    fun active() = config.enabled && power.isInteractive && !keyguard.isKeyguardLocked

    fun accepts(task: RunningTaskInfo) = config.enabled && task.mode == FREEFORM && task.standard

    fun appear(info: RunningTaskInfo, leash: SurfaceControl, saved: Bundle? = null) {
        if (closed || !leash.isValid || !accepts(info)) {
            leash.release()
            return
        }
        val id = info.taskId
        val existing = tasks[id]
        if (existing != null && existing.token == info.tokenHandle && !existing.shellFullscreen && !existing.closing) {
            existing.leash.release()
            existing.leash = leash
            if (active()) decor.attach()
            existing.render()
            return
        }
        existing?.dispose()
        val mini = pendingMini.remove(id) == info.tokenHandle
        vanishedPinning.remove(id)
        recentlyExited.remove(id)
        closingIds.remove(id)
        supersededIds.remove(id)
        dirtyCorners.add(id)
        // Record iconLaunches before notifications.take() clears the launch cookie so
        // Shell's startAnimationHook still recognizes this notification OPEN transition.
        if (iconLaunch(info)) iconLaunches.add(id)
        val src =
            notifications.take(info)
                ?: sources.remove(id.toString())
                ?: (info.baseActivity ?: info.baseIntent.component)?.let {
                    sources.remove(it.packageName)
                }
        val handoffTask =
            if (saved == null && src == null)
                tasks.values.lastOrNull { it.id != id && isLauncherHandoff(it, info) }
            else null
        val handoff = handoffTask?.let { prev ->
            val state = prev.handoffState()
            val prevId = prev.id
            supersededIds.add(prevId)
            main.postDelayed({ supersededIds.remove(prevId) }, 5000L)
            prev.closing = true
            if (prev.leash.isValid) SurfaceControl.Transaction().use {
                it.setVisibility(prev.leash, false).setAlpha(prev.leash, 0f).apply()
            }
            prev.dispose(restoreSurface = false)
            Log.i(TAG, "task $id took over launcher handoff from $prevId")
            state
        }
        val task = FloatingTask(this, info, leash)
        tasks[id] = task
        if (handoff != null) iconLaunches.add(id)
        task.begin(mini, saved, src, handoff)
        if (saved == null && task.mode == Mode.NORMAL && !info.focused)
            atm.call("setFocusedTask", id)
        decor.attach()
        recents.appeared(task)
        Log.i(TAG, "task $id appeared ${task.mode} ${task.box}")
    }

    fun removed(id: Int, checkAlive: Boolean = false) {
        val task = tasks[id]
        if (task == null) {
            pendingOpenTransitions.remove(id)
            closingIds.remove(id)
            return
        }
        if (checkAlive) {
            val live = recentTasks().firstOrNull { it.taskId == id && it.tokenHandle == task.token }
            if (live != null && live.mode == FREEFORM &&
                ((live.isRunning && live.numActivities > 0) || task.info.baseIntent.temporaryWindow)
            ) {
                Log.i(TAG, "ignored premature removal for live task $id (running=${live.isRunning} activities=${live.numActivities})")
                return
            }
        }
        pendingOpenTransitions.remove(id)
        closingIds.add(id)
        task.dismissRemoved()
    }

    fun vanish(info: RunningTaskInfo) {
        val task = tasks[info.taskId] ?: return
        if (task.token != info.tokenHandle) return
        // A CHANGE leaves the freeform listener before its animation can start.
        if (task.shellFullscreen) return
        if (task.closing || task.id in closingIds) {
            task.dispose(restoreSurface = false)
            recents.vanished(info.taskId)
            Log.i(TAG, "task ${info.taskId} left freeform while closing")
            return
        }
        // A launcher can move the existing task to fullscreen before Shell sees the reopen.
        // Snapshot its last freeform transform so RemoteTransitionHandler can animate it smoothly.
        val live =
            recentTasks().firstOrNull { it.taskId == task.id && it.tokenHandle == task.token }
        if (live != null && live.mode == 1 && !task.exiting && (task.isPinning || task.mode == Mode.PINNED)) {
            val now = SystemClock.uptimeMillis()
            vanishedPinning[task.id] = now
            val hiddenLeash = task.leash.takeIf { it.isValid }?.copyForTask()
            main.postDelayed(
                {
                    if (vanishedPinning.remove(task.id, now)) {
                        resetVanishedLeash(task.id, hiddenLeash)
                    } else {
                        hiddenLeash?.release()
                    }
                },
                3000L,
            )
        } else if (live != null && live.mode == 1 && !task.exiting && task.visible &&
            task.id !in vanishedAnimating &&
            hasPendingOpen(task.id)
        ) {
            transforms[task.id]?.takeIf { it.visible && it.alpha > 0.01f }?.let { source ->
                val move = when {
                    !config.flyme -> null
                    task.mode == Mode.MINI -> FlymeMove.MINI_FULLSCREEN
                    else -> FlymeMove.FULLSCREEN
                }
                val status = (task.info.field("requestedVisibleTypes") as Int) and WindowInsets.Type.statusBars() != 0
                val insets = if (task.landscape || !status) Insets.NONE else fullscreenInsets
                val above = if (move == null) source.crop.captionHeight(density) * 26 / 42 else 0
                val reveal = Insets.of(insets.left, (insets.top - above).coerceAtLeast(0), 0, 0)
                val savedTime = SystemClock.uptimeMillis()
                recentFullscreen.put(
                    task.id,
                    VanishedFullscreen(
                        source = source,
                        token = task.token,
                        insets = reveal,
                        move = move,
                        time = savedTime,
                        leash = task.leash.takeIf { it.isValid }?.copyForTask(),
                    ),
                )?.leash?.release()
                vanishedAnimating.add(task.id)
                main.postDelayed(
                    {
                        val stale = recentFullscreen[task.id]
                        if (stale != null && stale.time == savedTime && recentFullscreen.remove(task.id, stale)) {
                            vanishedAnimating.remove(task.id)
                            resetVanishedLeash(task.id, stale.leash)
                        }
                    },
                    350L,
                )
            }
        }
        task.dispose(restoreSurface = task.id !in vanishedAnimating)
        recents.vanished(info.taskId)
        if (live != null && live.mode != FREEFORM) {
            change(task.token) {
                focus(true)
                top(false)
                noPip(false)
                fullscreenActivities(false)
                dpi(0)
            }
        }
        Log.i(TAG, "task ${info.taskId} left freeform")
    }

    fun update(info: RunningTaskInfo) {
        val task = tasks[info.taskId] ?: return
        if (task.token != info.tokenHandle || task.exiting || task.closing) return
        if (notifications.matches(info)) notifications.take(info)
        val wasVisible = task.info.isVisible
        val changedPage =
            task.info.topActivity != info.topActivity ||
                task.info.numActivities != info.numActivities
        task.info = info
        if (!wasVisible && info.isVisible) recents.visible(task)
        task.caption.focus(info.isVisible && info.focused && task.mode == Mode.NORMAL)
        if (info.mode != FREEFORM) {
            vanish(info)
            return
        }
        task.updateFrame()
        // WindowOrganizer applies the override only to activities already in the task.
        if (changedPage) change(task.token) { fullscreenActivities(true) }
        task.onSharePageChanged()
        if (
            info.isVisible &&
                info.focused &&
                task.mode == Mode.NORMAL &&
                tasks.values.last() !== task
        )
            raise(task, false)
        if (!wasVisible && info.isVisible && task.mode == Mode.PINNED && !task.parkedMini && task.settled())
            task.restore()
        else task.render()
    }

    // The default Shell handler may rewrite the leash after the decor callbacks.
    private val syncSurfaces = Runnable {
        tasks.values.forEach { t ->
            if (!t.exiting && !t.closing && !t.moving) {
                t.render()
                if (t.mode == Mode.MINI) t.releaseFocus()
            }
        }
    }

    fun afterTransition() {
        sidebar.ensure()
        split.refresh()
        if (tasks.isEmpty()) return
        if (active()) decor.attach()
        main.removeCallbacks(syncSurfaces)
        main.postDelayed(syncSurfaces, 32)
    }

    fun transition(info: RunningTaskInfo, opening: Boolean) {
        val task = tasks[info.taskId] ?: return
        if (task.token != info.tokenHandle || task.exiting || task.closing) return
        if (opening && task.settled() && task.mode != Mode.NORMAL) task.restore() else task.render()
    }

    fun raise(task: FloatingTask, reorder: Boolean = true) {
        tasks.remove(task.id)
        tasks[task.id] = task
        if (reorder && task.mode == Mode.NORMAL && !task.info.focused)
            atm.call("setFocusedTask", task.id)
        tasks.values.forEach { it.render() }
    }

    val flymeCutoutInsets
        get() = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.displayCutout())
    val fullscreenInsets
        get() = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.statusBars() or WindowInsets.Type.displayCutout(),
        )
    val displayRadius: Float
        get() {
            val insets = metrics.windowInsets
            return maxOf(
                insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
            ).toFloat()
        }

    val animationSpeed
        get() = (config.animationSpeed / 100f).coerceIn(0.5f, 2f)

    // Match floating/mini window corners proportionally to the physical screen corners
    // when cornerAuto is enabled; otherwise scale from the user's custom dp radius.
    fun windowRadius(width: Float, small: Boolean = false): Float {
        val short = min(screen.width(), screen.height()).toFloat().coerceAtLeast(1f)
        if (!config.cornerAuto) {
            val baseDp = if (config.cornerRadiusDp >= 0) config.cornerRadiusDp else DEFAULT_CORNER_RADIUS_DP
            val custom = baseDp * density
            val ref = short * 0.7f
            val scaled = if (small) custom * (width / ref).coerceAtMost(1f) else custom
            return scaled.coerceIn(0f, width / 2f)
        }
        val base = dp(if (small) 12 else 18).toFloat()
        val display = displayRadius
        if (display <= 0f) return base
        return (display * (width / short)).coerceIn(base, display)
    }

    fun flymeCornerRadius(frame: RectF): Float {
        val shortSide = min(frame.width(), frame.height())
        val short = min(screen.width(), screen.height()).toFloat().coerceAtLeast(1f)
        if (!config.cornerAuto) {
            val baseDp = if (config.cornerRadiusDp >= 0) config.cornerRadiusDp else DEFAULT_CORNER_RADIUS_DP
            val custom = baseDp * density
            val ref = short * 0.7f
            return (custom * (shortSide / ref).coerceAtMost(1f)).coerceIn(0f, shortSide / 2f)
        }
        val fallback = shortSide / 16f
        val display = displayRadius
        if (display <= 0f) return fallback
        return (display * (shortSide / short)).coerceIn(fallback, display)
    }
    val flymeNavigationInsets
        get() = metrics.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())

    fun initialScale(w: Int, h: Int): Float {
        if (config.flyme) return flymeGeometry(w > h).scale
        val base = if (w > h && screen.height() > screen.width()) .5899f else .7f
        return min(base, min(safe.width().toFloat() / w, safe.height().toFloat() / h))
    }

    internal fun screenRatio(pkg: String, activity: ActivityInfo?) =
        screenRatios.getOrPut(pkg) { app.packageManager.screenRatio(pkg, activity) }

    // Start with the task's base package. Only an app orientation
    // change lets the top activity select a different aspect ratio.
    internal fun screenRatio(task: RunningTaskInfo, useTop: Boolean = false): Boolean {
        if (task.baseIntent.flymeUnResize()) return true
        val activity = task.topInfo
        val top = task.topActivity?.packageName ?: activity?.packageName
        val pkg = (if (useTop) top else null) ?: task.baseIntent.component?.packageName
            ?: task.baseActivity?.packageName ?: top ?: return false
        return screenRatio(pkg, activity)
    }

    fun launchBounds(landscape: Boolean = false, screenRatio: Boolean = false,
                     specialSize: Boolean = false): Rect {
        if (config.flyme)
            return flymeLogical(landscape, screen.width(), screen.height(), screenRatio, specialSize)
        val short = min(screen.width(), screen.height())
        val frame = launchFrame(screen, config.width, config.height, landscape, screenRatio)
        val w = frame.width()
        val h = frame.height()
        val s = initialScale(w, h)
        val area = safe
        val extra = (area.width() - (w * s).roundToInt()).coerceAtLeast(0)
        val inset = min(dp(if (config.sidebar && !config.flyme) 26 else 6), extra / 2)
        val x =
            when {
                !wideScreen -> area.left + extra / 2
                dockRight -> area.right - inset - (w * s).roundToInt()
                else -> area.left + inset
            }
        val y =
            if (screen.width() > screen.height()) area.centerY() - (h * s / 2).roundToInt()
            else
                min(
                    area.top + (short * .105f).roundToInt() + dp(16),
                    area.bottom - (h * s).roundToInt(),
                )
        return Rect(x, y, x + w, y + h)
    }

    fun contentBounds(frame: Rect, position: RectF? = null): Rect {
        // Flyme's display frame starts at the origin. In landscape even a
        // Hyper window's left edge can lie beyond its entire client width.
        val bounds = Rect(0, 0, frame.width(), frame.height())
        if (config.flyme || wideScreen) return bounds
        // Preserve Hyper's portrait placement within the physical display.
        bounds.offsetTo(
            min(position?.left?.roundToInt() ?: frame.left, max(0, screen.width() - frame.width())),
            min(position?.top?.roundToInt() ?: frame.top, max(0, screen.height() - frame.height())),
        )
        return bounds
    }

    fun launchOptions(activity: ActivityInfo? = null): ActivityOptions {
        val ratio = activity != null && screenRatio(activity.packageName, activity)
        return options(contentBounds(launchBounds(requestedDirection(activity?.screenOrientation) == 2, ratio)))
    }

    internal fun taskOptions(task: RunningTaskInfo?): ActivityOptions {
        if (task == null || !config.flyme && !screenRatio(task)) return launchOptions()
        return options(contentBounds(frameFor(task)))
    }

    fun collapse() {
        app.getSystemService("statusbar")!!.call("collapsePanels")
    }

    fun launch(pkg: String, rect: RectF, drop: PointF? = null, wheelRight: Boolean? = null) {
        val open = tasks.values.lastOrNull { it.info.baseActivity?.packageName == pkg }
        if (open != null) {
            open.restore(wheelRight = wheelRight)
            return
        }
        val current = foreground()
        if (current != null && current.baseActivity?.packageName == pkg) {
            convert(
                current,
                Launch(RectF(screen), drop = drop, icon = false, origin = Origin.FULL, frame = taskSnapshot(current.taskId), wheelRight = wheelRight),
            )
            return
        }
        val launcher =
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg)
        val entry =
            app.packageManager
                .queryIntentActivities(launcher, 0)
                .firstOrNull { it.activityInfo.exported && it.activityInfo.permission == null }
                ?.activityInfo ?: return
        val intent = launcher.setClassName(pkg, entry.name)
        val launch = Launch(RectF(rect), drop = drop, icon = true, wheelRight = wheelRight)
        sources[pkg] = launch
        main.postDelayed({ sources.remove(pkg, launch) }, 3000)
        // Only the icon-to-window spring should write scale during a sidebar launch.
        app.startActivity(
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED
            ),
            launchOptions(entry).toBundle(),
        )
    }

    fun convert(target: RunningTaskInfo, source: Launch) {
        val id = target.taskId
        val key = id.toString()
        sources[key] = source
        if (source.origin == Origin.HOT) pendingMini[id] = target.tokenHandle
        main.postDelayed(
            {
                if (sources.remove(key, source)) {
                    pendingMini.remove(id)
                    recents.clear()
                }
            },
            1800,
        )
        val bounds = contentBounds(frameFor(target))
        recents.hold(source) {
            // Quickstep already animated this task. Starting it from Recents would
            // put Shell's unscaled CHANGE snapshot above the mini for a second time.
            val operation =
                Change(target.tokenHandle).apply {
                    bounds(bounds)
                    mode(FREEFORM)
                    fullscreenActivities(true)
                    top(true)
                    noPip(true)
                    if (source.origin == Origin.HOT) {
                        dpi(app.resources.displayMetrics.densityDpi * config.density / 100)
                        focus(false)
                        order(true)
                    }
                }
            if (source.origin == Origin.HOT) recents.commitMini(id, operation)
            else operation.commit()
        }
    }

    fun frameFor(task: RunningTaskInfo): Rect {
        val landscape = requestedDirection(task.topInfo?.screenOrientation) == 2
        return launchBounds(landscape, screenRatio(task), specialSize = config.flyme && task.baseIntent.flymeSpecialSize())
    }

    fun shrink() {
        val target = foreground()
        collapse()
        if (target == null) return
        main.postDelayed(
            {
                if (!active() || foreground()?.tokenHandle != target.tokenHandle) return@postDelayed
                pendingMini[target.taskId] = target.tokenHandle
                main.postDelayed({ pendingMini.remove(target.taskId) }, 2000)
                atm.call(
                    "startActivityFromRecents",
                    target.taskId,
                    taskOptions(target).toBundle(),
                )
            },
            180,
        )
    }
}
