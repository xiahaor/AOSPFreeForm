package io.github.freeform

import android.app.ActivityManager.RunningTaskInfo
import android.app.Application
import android.content.*
import android.graphics.*
import android.os.*
import android.util.Log
import android.view.*
import android.widget.LinearLayout
import android.widget.TextView
import java.lang.ref.WeakReference

class Quickstep(
    app: Application,
    val prefs: SharedPreferences,
    private val loader: ClassLoader,
) : RecentsChannel(app) {
    @Volatile private var active = intArrayOf()
    @Volatile private var deferRecents = false
    private var overview = WeakReference<View>(null)
    val cards = Cards()
    private val gesture = OverviewGesture(this)
    private val corners = FlymeCorners(this, loader)
    internal val flymeViewport get() = gesture.viewport
    private val moduleResources by lazy { app.packageManager.getResourcesForApplication(PACKAGE) }
    val enabled
        get() = prefs.getBoolean("enabled", true)

    private val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "enabled" || key == "theme" || key == "flymeCorners") corners.refresh()
        if (key == "enabled" && !enabled) {
            gesture.cancel()
            cards.clear()
        }
    }

    override fun receive(intent: Intent) {
        when (intent.getStringExtra("event")) {
            "covered" -> gesture.covered(intent.getIntExtra("id", -1))
            "defer-recents" -> deferRecents = intent.getBooleanExtra("defer", false)
            "viewport" -> {
                gesture.viewport = intent.getParcelableExtra("bounds", RectF::class.java)
                corners.refresh()
            }
            "linked", "corners" -> corners.sync(force = true)
            "goal" ->
                gesture.goal(
                    intent.getIntExtra("id", -1),
                    intent.getParcelableExtra("rect", RectF::class.java)!!,
                )
            "tasks" -> {
                active = intent.getIntArrayExtra("active")!!
                cards.remove(active)
            }
            "wall" -> cards.wall = intent.getParcelableExtra("wall", Bitmap::class.java)
            "background" -> cards.background(intent)
            "home" -> {
                val recents = overview.get()
                if (recents != null && recents.isShown)
                    recents.call(
                        "startHome",
                        false,
                        Runnable { signal("restore", intent.getIntExtra("id", -1)) },
                    )
                else signal("restore", intent.getIntExtra("id", -1))
            }
        }
    }

    fun install(entry: Entry, saved: Bundle?) {
        corners.install(entry)
        val prefix = "com.android.quickstep."
        val recents = loader.loadClass(prefix + "views.RecentsView")
        val task = loader.loadClass(prefix + "views.TaskView")
        val launcher = loader.loadClass(prefix + "views.LauncherRecentsView")
        val state = loader.loadClass("com.android.launcher3.LauncherState")
        val overviewState = state.getField("OVERVIEW").get(null)
        val normalState = state.getField("NORMAL").get(null)
        val consumer = loader.loadClass(prefix + "inputconsumers.OtherActivityInputConsumer")
        // FlymeLauncher fixFor1184751: wait for swipe slop before starting Recents.
        // Starting on DOWN steals focus from Mini's editor and lets the portrait
        // launcher's fixed-rotation transition fade out the landscape wheel.
        // Android 16 overrides this in LauncherActivityInterface, 17 inherits it.
        val defer = runCatching {
            loader.loadClass(prefix + "LauncherActivityInterface").getMethod(
                "deferStartingActivity",
                loader.loadClass(prefix + "RecentsAnimationDeviceState"),
                MotionEvent::class.java,
            )
        }.onFailure { Log.w(TAG, "Quickstep cannot defer Flyme gestures", it) }.getOrNull()
        defer?.let { method ->
            entry.hook(method).intercept { chain ->
                val event = chain.getArg(1) as MotionEvent
                chain.proceed() == true ||
                    enabled && event.actionMasked == MotionEvent.ACTION_DOWN &&
                        event.isFromSource(InputDevice.SOURCE_TOUCHSCREEN) &&
                        event.call("getDisplayId") == Display.DEFAULT_DISPLAY &&
                        (deferRecents || corners.defer(event))
            }
            // The precompiled launcher can inline the decision into its consumer factory.
            runCatching { loader.loadClass(prefix + "InputConsumerUtils") }.getOrNull()
                ?.declaredMethods?.filter { it.name == "createOtherActivityInputConsumer" }
                ?.forEach { entry.deoptimize(it) }
        }
        // A mini-window gesture still targets HOME, but has no workspace icon destination.
        val swipe = loader.loadClass(prefix + "LauncherSwipeHandlerV2")
        for (method in swipe.declaredMethods) when (method.name) {
            "findWorkspaceView" -> entry.hook(method).intercept { chain ->
                if (enabled && gesture.suppressHomeIcon(chain.thisObject!!)) null else chain.proceed()
            }
            "createHomeAnimationFactory" -> entry.deoptimize(method)
        }
        val handler = loader.loadClass(prefix + "AbsSwipeUpHandler")
        val simulator = loader.loadClass(prefix + "util.TaskViewSimulator")
        val home = loader.loadClass(prefix + "SwipeUpAnimationLogic\$SpringAnimationRunner")
        for (owner in listOf(simulator, home)) {
            for (method in owner.declaredMethods.filter { it.name == "onBuildTargetParams" }) {
                entry.hook(method).intercept { chain ->
                    val result = chain.proceed()
                    gesture.transform(chain.thisObject!!, chain.getArg(0)!!, chain.getArg(1)!!)
                    result
                }
            }
        }
        val menu = loader.loadClass(prefix + "views.TaskMenuView")
        for (m in menu.declaredMethods.filter { it.name == "addMenuOptions" }) {
            entry.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (!enabled) return@intercept result
                val view = chain.thisObject as ViewGroup
                // Android 16 passes the selected container, 17 stores it on the menu.
                val container =
                    if (m.parameterCount == 0) view.call("getTaskContainer") else chain.getArg(0)
                if (container != null) addWindowOption(view, container)
                result
            }
        }
        for (m in recents.declaredMethods) when (m.name) {
            "onGestureAnimationStart" -> {
                val fullscreen = fullscreenFactory(m.parameterTypes[0]) ?: continue
                entry.hook(m).intercept { chain ->
                    val group = chain.getArg(0) ?: return@intercept chain.proceed()
                    val first = group.call("getTaskInfo1") ?: return@intercept chain.proceed()
                    if (!enabled || first.call("getWindowingMode") != FREEFORM)
                        return@intercept chain.proceed()
                    // The live surface comes from the fullscreen task. Bind the same task
                    // to the placeholder even if Quickstep cached the focused freeform.
                    val task =
                        gesture.background
                            ?: gesture.chooseBackground(active)
                            ?: return@intercept chain.proceed()
                    val args = chain.args.toTypedArray()
                    args[0] = fullscreen(task)
                    Log.i(TAG, "overview behind freeform: ${task.taskId}")
                    chain.proceed(args)
                }
            }
            "applyLoadPlan" ->
                entry.hook(m).intercept { chain ->
                    val ids = active
                    val plan = chain.getArg(0) as? List<*>
                    if (ids.isEmpty() || plan == null) return@intercept chain.proceed()
                    val args = chain.args.toTypedArray()
                    args[0] = plan.filterNot { group ->
                        ids.any { group!!.call("containsTask", it) == true }
                    }
                    chain.proceed(args)
                }
            "onGestureAnimationEnd" ->
                entry.hook(m).intercept { chain ->
                    val view = chain.thisObject as View
                    val end = (view.field("mCurrentGestureEndTarget") as? Enum<*>)?.name
                    val result = chain.proceed()
                    if (enabled) {
                        if (end == "RECENTS") enter(view)
                        else signal("release") { putExtra("restore", end == "LAST_TASK") }
                        gesture.finished(view, end)
                    }
                    result
                }
        }
        for (m in
            launcher.declaredMethods.filter {
                it.name == "onStateTransitionComplete" && it.parameterTypes[0] == state
            }) {
            entry.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (enabled) {
                    val view = chain.thisObject as View
                    when (chain.getArg(0)) {
                        overviewState -> enter(view)
                        normalState -> {
                            overview.clear()
                            signal("left")
                            gesture.finished(view, "HOME")
                        }
                    }
                }
                result
            }
        }
        for (m in consumer.declaredMethods.filter { it.name == "onMotionEvent" }) {
            entry.hook(m).intercept { chain ->
                val e = chain.getArg(0) as MotionEvent
                if (enabled) {
                    gesture.motion(chain.thisObject!!, e)
                    if (e.actionMasked == MotionEvent.ACTION_DOWN && active.isNotEmpty())
                        gesture.chooseBackground(active)
                }
                chain.proceed()
            }
        }
        for (m in
            handler.declaredMethods.filter {
                it.name == "calculateEndTarget" && it.returnType.isEnum
            }) {
            val targets = m.returnType.enumConstants!!.associateBy { (it as Enum<*>).name }
            entry.hook(m).intercept { chain ->
                val target = gesture.end(chain.thisObject!!)
                targets[target] ?: chain.proceed()
            }
        }
        for (m in task.declaredMethods.filter { it.name == "onBind" }) {
            entry.hook(m).intercept { chain ->
                val result = chain.proceed()
                if (enabled) cards.bind(chain.thisObject as View)
                result
            }
        }
        cards.install(entry, task, saved)
        prefs.registerOnSharedPreferenceChangeListener(listener)
        listen()
        Log.i(TAG, "Quickstep ready")
    }

    // R8 can remove the factory and the unused SplitBounds constructor argument.
    private fun fullscreenFactory(type: Class<*>): ((RunningTaskInfo) -> Any)? {
        val factory = type.declaredMethods.firstOrNull { it.name == "forFullscreenTasks" && it.parameterCount == 1 }
        if (factory != null) return { task -> factory.invoke(null, task)!! }
        val ctor = type.declaredConstructors.firstOrNull {
            val args = it.parameterTypes
            args.size in 5..6 && args[2] == List::class.java && args.last() == IntArray::class.java
        } ?: return null
        ctor.isAccessible = true
        return if (ctor.parameterCount == 5)
            { task -> ctor.newInstance(-1, -1, listOf(task), 1, null) }
        else
            { task -> ctor.newInstance(-1, -1, listOf(task), null, 1, null) }
    }

    private fun addWindowOption(menu: ViewGroup, container: Any) {
        val id = container.call("getTask")!!.field("key")!!.field("id") as Int
        fun resource(name: String, type: String = "id") =
            menu.resources.getIdentifier(name, type, app.packageName)
        val options = menu.findViewById<LinearLayout>(resource("menu_option_layout"))
        val template = options.getChildAt(0)
        val row =
            LayoutInflater.from(menu.context)
                .inflate(resource("task_view_menu_option", "layout"), menu, false) as LinearLayout
        row.layoutParams =
            LinearLayout.LayoutParams(template.layoutParams as LinearLayout.LayoutParams)
        row.background = template.background?.constantState?.newDrawable(menu.resources)
        row.foreground = template.foreground?.constantState?.newDrawable(menu.resources)
        val text = row.findViewById<TextView>(resource("text"))
        text.text = "小窗打开"
        val icon = row.findViewById<View>(resource("icon"))
        icon.background = moduleResources.getDrawable(R.drawable.ic_window, null)
        icon.backgroundTintList = text.textColors
        row.setOnClickListener {
            val rect = Rect()
            icon.getGlobalVisibleRect(rect)
            val recents = container.call("getTaskView")!!.call("getRecentsView")!!
            recents.call(
                "startHome",
                false,
                Runnable {
                    signal("open", id) { putExtra("start", RectF(rect)) }
                },
            )
        }
        options.addView(row, minOf(2, options.childCount))
    }

    private fun enter(view: View) {
        overview = WeakReference(view)
        cards.refresh(view)
        signal("overview")
    }

    fun detach(state: Bundle) {
        corners.detach()
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
        app.unregisterReceiver(this)
        gesture.cancel()
        cards.save(state)
        cards.clear()
    }
}

private class OverviewGesture(private val host: Quickstep) {
    var viewport: RectF? = null
    private var bounds: RectF? = null
    private var handler: Any? = null
    private var root: ViewGroup? = null
    private val main = Handler(Looper.getMainLooper())
    private var taskId = -1
    var background: RunningTaskInfo? = null
        private set

    fun chooseBackground(ids: IntArray): RunningTaskInfo? {
        val live = atm.call("getTasks", ids.size + 4, false, false, 0) as List<*>
        background =
            live.filterIsInstance<RunningTaskInfo>().firstOrNull {
                it.isVisible && it.mode == 1 && it.standard && it.taskId !in ids
            }
        return background
    }

    private var target = 0
    private var chosen = 0
    private var entered = false
    private var armed = false
    private var anchor = 0f
    private var downX = 0f
    private var downY = 0f
    private var displayW = 0f
    private var displayH = 0f
    private var displayRotation = Surface.ROTATION_0
    private var simulator: Any? = null
    private val live = RectF()
    private val box = RectF()
    private val mini = RectF()
    private val matrix = Matrix()
    private val crop = Rect()
    private val cropRectF = RectF()
    private val mapped = RectF()
    private val matrixValues = FloatArray(9)
    private val lastOutline = RectF()
    private var lastOutlineRadius = -1f
    private var radius = 0f
    private var progress = 0f
    private var displayProgress = 0f
    private var progressVelocity = 0f
    private var lastFrameNs = 0L
    private var flymeSwipe = false
    private var split = false
    private var covered = false

    fun covered(id: Int) {
        if (chosen == 1 && id == taskId) covered = true
    }

    fun goal(id: Int, rect: RectF) {
        if (armed && id == taskId) mini.set(rect)
    }

    // Let Quickstep compute the live card and the background every frame. Change
    // only this task's surface properties, leaving the simulator's state intact.
    fun transform(owner: Any, surface: Any, task: Any) {
        // Keep the outgoing task in place until SystemUI submits the preview.
        // The desktop can animate home without also flying this app to its icon.
        if (chosen == 1 && task.field("taskId") == taskId) {
            surface.call("setAlpha", if (covered) 0f else 1f)
            if (!covered) applyFrame(surface)
            return
        }
        if (owner !== simulator || task.field("taskId") != taskId) return
        live.set(owner.call("getCurrentRect") as RectF)
        if (live.isEmpty) return
        matrix.set(owner.call("getCurrentMatrix") as Matrix)
        radius = matrix.mapRadius(owner.call("getCurrentCornerRadius") as Float)
        val ready = split || !mini.isEmpty
        if (!ready || (progress == 0f && displayProgress <= 0.005f)) {
            displayProgress = 0f
            progressVelocity = 0f
            lastFrameNs = 0L
            box.set(live)
            (owner.call("getCurrentCropRect") as RectF).roundOut(crop)
            return
        }
        val now = System.nanoTime()
        var dt =
            if (lastFrameNs == 0L) 0f
            else ((now - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
        lastFrameNs = now
        val omega = (2.0 * kotlin.math.PI / 0.14).toFloat()
        val stiffness = omega * omega
        val damping = 2f * 0.92f * omega
        while (dt > 0f) {
            val h = minOf(dt, 0.004f)
            progressVelocity += h * (stiffness * (progress - displayProgress) - damping * progressVelocity)
            displayProgress += h * progressVelocity
            dt -= h
        }
        displayProgress = displayProgress.coerceIn(0f, 1f)
        if (kotlin.math.abs(progress - displayProgress) < 0.003f &&
            kotlin.math.abs(progressVelocity) < 0.01f
        ) {
            displayProgress = progress
            progressVelocity = 0f
        }
        val p = displayProgress
        if (p <= 0.005f && progress == 0f) {
            displayProgress = 0f
            progressVelocity = 0f
            box.set(live)
            (owner.call("getCurrentCropRect") as RectF).roundOut(crop)
            return
        }
        val rw = root?.rootView?.width?.toFloat() ?: 0f
        val rh = root?.rootView?.height?.toFloat() ?: 0f
        val dw = displayW.takeIf { it > 0f } ?: rw
        val dh = displayH.takeIf { it > 0f } ?: rh
        val dest =
            if (split) {
                if (dw > dh) {
                    RectF(.035f * dw, .06f * dh, .48f * dw, .94f * dh)
                } else {
                    RectF(.05f * dw, .065f * dh, .95f * dw, .47f * dh)
                }
            } else mini
        val source = owner.call("getCurrentCropRect") as RectF
        matrix.getValues(matrixValues)
        val rotated =
            kotlin.math.abs(matrixValues[Matrix.MSKEW_X]) > 0.01f ||
                kotlin.math.abs(matrixValues[Matrix.MSKEW_Y]) > 0.01f
        val axisMismatch =
            (source.width() > source.height()) != (live.width() > live.height())
        val displayRot =
            if (axisMismatch && !rotated && source.width() > source.height() && rw > 0f && rh > 0f && rw < rh) {
                if (displayRotation == Surface.ROTATION_90 || displayRotation == Surface.ROTATION_270) {
                    displayRotation
                } else {
                    runCatching {
                        owner.field("mOrientationState")?.call("getDisplayRotation") as? Int
                    }.getOrNull()
                        ?.takeIf { it == Surface.ROTATION_90 || it == Surface.ROTATION_270 }
                        ?: Surface.ROTATION_90
                }
            } else -1
        val startBox =
            if (displayRot >= 0) {
                if (displayRot == Surface.ROTATION_270) {
                    RectF(rh - live.bottom, live.left, rh - live.top, live.right)
                } else {
                    RectF(live.top, rw - live.right, live.bottom, rw - live.left)
                }
            } else if (axisMismatch && source.height() > 0f) {
                val h = live.width() * source.height() / source.width()
                RectF(live.left, live.centerY() - h / 2f, live.right, live.centerY() + h / 2f)
            } else live
        box.interpolate(startBox, dest, p)
        if (rotated || axisMismatch) {
            val aspect = box.width() / box.height()
            val srcAspect = source.width() / source.height()
            if (srcAspect > aspect) {
                val keepW = source.height() * aspect
                val insetX = (source.width() - keepW) / 2f
                crop.set(
                    (source.left + insetX).toInt(),
                    source.top.toInt(),
                    (source.right - insetX).toInt(),
                    source.bottom.toInt(),
                )
            } else {
                val keepH = source.width() / aspect
                crop.set(
                    source.left.toInt(),
                    source.top.toInt(),
                    source.right.toInt(),
                    (source.top + keepH).toInt(),
                )
            }
            cropRectF.set(crop)
            matrix.mapRect(mapped, cropRectF)
            if (!mapped.isEmpty) {
                val scale = maxOf(box.width() / mapped.width(), box.height() / mapped.height())
                matrix.postScale(scale, scale, mapped.centerX(), mapped.top)
                matrix.postTranslate(box.centerX() - mapped.centerX(), box.top - mapped.top)
            }
        } else {
            val scale = maxOf(box.width() / live.width(), box.height() / live.height())
            val dx = (1 - box.width() / (live.width() * scale)) * source.width() / 2
            val height = source.height() * box.height() / (live.height() * scale)
            crop.set(
                (source.left + dx).toInt(),
                source.top.toInt(),
                (source.right - dx).toInt(),
                (source.top + height).toInt(),
            )
            matrix.postScale(scale, scale, live.centerX(), live.top)
            matrix.postTranslate(box.centerX() - live.centerX(), box.top - live.top)
        }
        val display = root?.rootWindowInsets?.let { insets ->
            maxOf(
                insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
            ).toFloat()
        } ?: 0f
        val short = minOf(root?.rootView?.width ?: 0, root?.rootView?.height ?: 0).toFloat()
        val cornerAuto = host.prefs.getBoolean("cornerAuto", true)
        val density = host.app.resources.displayMetrics.density
        val targetRadius = if (!cornerAuto) {
            val baseDp = host.prefs.getInt("cornerRadiusDp", -1).let {
                if (it < 0) DEFAULT_CORNER_RADIUS_DP else it.coerceIn(cornerRadiusDpRange)
            }
            val custom = baseDp * density
            val ref = if (short > 0f) short * 0.7f else 1f
            val side = if (flymeSwipe) minOf(box.width(), box.height()) else dest.width()
            (custom * (side / ref).coerceAtMost(1f)).coerceIn(0f, minOf(box.width(), box.height()) / 2f)
        } else if (flymeSwipe) {
            val fallback = minOf(box.width(), box.height()) / 16f
            if (display > 0f && short > 0f) (display * (minOf(box.width(), box.height()) / short)).coerceIn(fallback, display) else fallback
        } else if (split) 20 * density else {
            val base = 12 * density
            if (display > 0f && short > 0f) (display * dest.width() / short).coerceIn(base, display) else base
        }
        radius = mix(radius, targetRadius, p)
        applyFrame(surface)
        if (!flymeSwipe && target != 0) {
            val changed =
                lastOutline.isEmpty ||
                    kotlin.math.abs(box.left - lastOutline.left) > 0.5f ||
                    kotlin.math.abs(box.top - lastOutline.top) > 0.5f ||
                    kotlin.math.abs(box.right - lastOutline.right) > 0.5f ||
                    kotlin.math.abs(box.bottom - lastOutline.bottom) > 0.5f ||
                    kotlin.math.abs(radius - lastOutlineRadius) > 0.5f
            if (changed) {
                lastOutline.set(box)
                lastOutlineRadius = radius
                host.signal("outline", taskId) {
                    putExtra("rect", RectF(box))
                    putExtra("radius", radius)
                }
            }
        }
    }

    private fun applyFrame(surface: Any) {
        surface.call("setMatrix", matrix)
        surface.call("setWindowCrop", crop)
        surface.call("setCornerRadius", radius / matrix.mapRadius(1f))
    }

    private val show = Runnable {
        val recents = handler?.field("mRecentsView") as? ViewGroup ?: return@Runnable
        if (!recents.isAttachedToWindow) return@Runnable
        val handles = handler!!.field("mRemoteTargetHandles") as Array<*>
        val simulator = handles.singleOrNull()?.call("getTaskViewSimulator") ?: return@Runnable
        val start = RectF(simulator.call("getCurrentRect") as RectF)
        if (start.isEmpty) return@Runnable
        root = recents
        armed = true
        this.simulator = simulator
        box.set(start)
        matrix.set(simulator.call("getCurrentMatrix") as Matrix)
        (simulator.call("getCurrentCropRect") as RectF).roundOut(crop)
        radius = matrix.mapRadius(simulator.call("getCurrentCornerRadius") as Float)
        host.signal(if (flymeSwipe) "flyme-hold" else "hold", taskId)
    }

    fun motion(consumer: Any, e: MotionEvent) {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                cancel()
                flymeSwipe = host.prefs.getString("theme", "original") == "flyme"
                bounds = viewport
                downX = e.x - (bounds?.left ?: 0f)
                downY = e.y - (bounds?.top ?: 0f)
                val size = Point()
                val disp = host.app.getSystemService(android.hardware.display.DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)
                @Suppress("DEPRECATION")
                disp?.getRealSize(size)
                displayW = size.x.toFloat()
                displayH = size.y.toFloat()
                displayRotation = disp?.rotation ?: Surface.ROTATION_0
            }
            MotionEvent.ACTION_MOVE -> {
                if (e.pointerCount != 1) {
                    cancel()
                    return
                }
                val interaction = consumer.field("mInteractionHandler") ?: return
                val view = interaction.field("mRecentsView") as? View ?: return
                // Quickstep's gesture monitor receives display coordinates, while
                // SystemUI's preview and both targets live inside the scaled area.
                val w =
                    bounds?.width()
                        ?: displayW.takeIf { it > 0f }
                        ?: view.rootView.width.toFloat()
                val h =
                    bounds?.height()
                        ?: displayH.takeIf { it > 0f }
                        ?: view.rootView.height.toFloat()
                if (w == 0f || h == 0f) return
                val x = e.x - (bounds?.left ?: 0f)
                val y = e.y - (bounds?.top ?: 0f)
                val flyme = flymeSwipe
                val wide = w > h
                if (!armed) {
                    if (downY - y < h * .20f) return
                    handler = interaction
                    val state = consumer.field("mGestureState")!!
                    taskId =
                        background?.taskId
                            ?: state.call("getRunningTask")?.call("getTaskId") as? Int
                            ?: -1
                    if (taskId < 0) return
                    val cornerEdge = if (wide) .38f else .36f
                    val corner =
                        (x > w * (1 - cornerEdge) && x - downX > w * .08f ||
                            x < w * cornerEdge && downX - x > w * .08f) &&
                            y < h * .54f
                    val paused = interaction.field("mHasMotionEverBeenPaused") == true
                    if (flyme) {
                        if (y > h * .40f) return
                        main.removeCallbacks(show)
                        show.run()
                    } else if (corner || paused) {
                        main.removeCallbacks(show)
                        show.run()
                    } else if (
                        y > h * .28f &&
                            (!main.hasCallbacks(show) || kotlin.math.abs(y - anchor) > h * .05f)
                    ) {
                        main.removeCallbacks(show)
                        anchor = y
                        main.postDelayed(show, 165)
                    }
                    if (!armed) return
                }
                // Commit when the finger reaches the preview card, not the status bar.
                val cardHeight = h * .25f
                val commitY = if (flyme) cardHeight + h * .05f else 0f
                val triggerEdge = if (wide) .36f else .30f
                val triggerY = maxOf(h * .25f, 480f * minOf(w, h) / 1200f)
                val next =
                    when {
                        flyme -> if (y <= commitY) 1 else 0
                        y > triggerY -> 0
                        x > w * (1 - triggerEdge) -> 1
                        x < w * triggerEdge -> -1
                        else -> 0
                    }
                val nx = x / w
                val ny = y / h
                if (displayProgress <= 0.02f) split = !flyme && nx < .5f
                val distance = if (split) 1 - nx else nx
                val rampStart = if (wide) .58f else .64f
                val rampSpan = if (wide) .22f else .28f
                // Flyme keeps a scaled live card under the finger until release.
                // No edge destination or split-screen target during the drag.
                val u = if (flyme) {
                    val halfW = w * .125f
                    val halfH = cardHeight * .5f
                    val cx = x.coerceIn(halfW, w - halfW)
                    val top = h * (.10f + ny.coerceIn(0f, .40f) * .25f)
                    mini.set(cx - halfW, top, cx + halfW, top + 2 * halfH)
                    ((h * .40f - y) / (h * .40f - commitY)).coerceIn(0f, 1f)
                }
                    else minOf((distance - rampStart) / rampSpan, (.54f - ny) / .38f).coerceIn(0f, 1f)
                progress = u * u * (3 - 2 * u)
                if (target == next) return
                target = next
                if (next != 0) {
                    entered = true
                    root?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                if (flyme) return
                host.signal(
                    when (next) {
                        1 -> "hover"
                        -1 -> "split"
                        else -> "back"
                    },
                    taskId,
                )
            }
            MotionEvent.ACTION_UP -> {
                if (armed) {
                    if (target == 1)
                        host.signal("land", taskId) {
                            putExtra("rect", RectF(box))
                            putExtra("radius", radius)
                        }
                    else host.signal("cancel", taskId)
                }
                hide()
                chosen = target
                if (chosen != 0) main.postDelayed(expire, 1500)
            }
            MotionEvent.ACTION_CANCEL -> cancel()
        }
    }

    private val expire = Runnable { cancel() }

    fun suppressHomeIcon(interaction: Any) = chosen == 1 && interaction === handler

    fun end(interaction: Any): String? {
        if (interaction !== handler || !entered) return null
        return if (chosen == 1) "HOME" else "RECENTS"
    }

    fun finished(recents: View, end: String?) {
        if (armed || main.hasCallbacks(show)) cancel()
        if (chosen == 1 && end == "HOME") {
            host.signal("mini", taskId)
        } else if (chosen == -1 && end == "RECENTS") {
            val id = taskId
            recents.post {
                val task = recents.call("getTaskViewByTaskId", id) ?: return@post
                task.call("getFirstTaskContainer")?.let { selectSplit(recents, it) }
            }
        } else {
            if (chosen == 0) cancel()
            return
        }
        target = 0
        cancel()
    }

    private fun hide() {
        main.removeCallbacks(show)
        simulator = null
        mini.setEmpty()
        progress = 0f
        displayProgress = 0f
        progressVelocity = 0f
        lastFrameNs = 0L
        lastOutline.setEmpty()
        lastOutlineRadius = -1f
        root = null
        armed = false
    }

    fun cancel() {
        if (armed || target == 1) host.signal("cancel", taskId)
        hide()
        main.removeCallbacks(expire)
        target = 0
        chosen = 0
        covered = false
        entered = false
        background = null
        handler = null
    }
}
