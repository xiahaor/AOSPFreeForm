package io.github.freeform

import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityOptions
import android.app.Application
import android.app.Instrumentation
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Rect
import android.os.*
import android.util.Log
import android.view.SurfaceControl
import android.view.WindowManager.LayoutParams
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.*
import java.lang.ref.WeakReference
import java.util.IdentityHashMap
import java.util.concurrent.FutureTask

private fun <T> onMain(action: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return action()
    val work = FutureTask { action() }
    Handler(Looper.getMainLooper()).post(work)
    return work.get()
}

class Entry : XposedModule() {
    private lateinit var loader: ClassLoader
    private var shell: Windows? = null
    private var launcher: Quickstep? = null

    private var process = ""

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        process = param.processName
    }

    override fun onPackageReady(param: PackageReadyParam) {
        if ((process != SYSTEM_UI && process !in LAUNCHERS) || !param.isFirstPackage) return
        loader = param.classLoader
        val create =
            Instrumentation::class
                .java
                .getDeclaredMethod("callApplicationOnCreate", Application::class.java)
        hook(create).intercept { chain ->
            val app = chain.getArg(0) as Application
            if (app.packageName == SYSTEM_UI && shell == null) install(app, null)
            val result = chain.proceed()
            if (process in LAUNCHERS && app.packageName == app.recentsPackage && launcher == null)
                installDesktop(app, null)
            result
        }
    }

    private fun installDesktop(app: Application, saved: Bundle?) {
        launcher =
            Quickstep(app, getRemotePreferences(GROUP), loader).also { it.install(this, saved) }
    }

    private fun install(app: Application, saved: ArrayList<Bundle>?, split: IntArray? = null) {
        val windows = Windows(app, getRemotePreferences(GROUP), loader)
        shell = windows
        val prefix = "com.android.wm.shell."
        // The non-focusable controls overlay does not receive the app's IME insets.
        val displayIme = loader.loadClass(prefix + "common.DisplayImeController\$PerDisplay")
        val imeId = Class.forName("android.view.InsetsSource").getField("ID_IME").getInt(null)
        hook(
                displayIme.declaredMethods.first {
                    it.name == "insetsChanged" && it.parameterCount == 1
                }
            )
            .intercept { chain ->
                if (chain.thisObject!!.field("mDisplayId") == 0) {
                    val source = chain.getArg(0)!!.call("peekSource", imeId)
                    val frame = if (source?.call("isVisible") == true) source.call("getFrame") as Rect else null
                    val top = frame?.takeUnless { it.isEmpty }?.top ?: 0
                    windows.main.post { windows.keyboard(top) }
                }
                chain.proceed()
            }
        // A launcher tap can reuse a task without creating an OPEN transition.
        val stack = loader.loadClass(prefix + "common.TaskStackListenerImpl")
        hook(
                stack.getDeclaredMethod(
                    "onActivityRequestedOrientationChanged",
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                )
            )
            .intercept { chain ->
                val id = chain.getArg(0) as Int
                val orientation = chain.getArg(1) as Int
                windows.main.post { windows.tasks[id]?.orientation(orientation) }
                chain.proceed()
            }
        val restart =
            stack.getDeclaredMethod(
                "onActivityRestartAttempt",
                RunningTaskInfo::class.java,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
                Boolean::class.javaPrimitiveType,
            )
        hook(restart).intercept { chain ->
            val info = chain.getArg(0) as RunningTaskInfo
            val homeVisible = chain.getArg(1) as Boolean
            val result = chain.proceed()
            windows.main.post {
                val task = windows.tasks[info.taskId]
                if (
                    task != null &&
                        task.token == info.tokenHandle &&
                        task.settled() &&
                        !task.exiting &&
                        !task.closing
                ) {
                    if (task.mode == Mode.MINI && homeVisible) task.exit(false)
                    else if (task.mode == Mode.NORMAL) windows.raise(task)
                    else task.restore()
                }
            }
            result
        }
        // Clear All / swipe-dismiss removes tasks from RecentTasks immediately,
        // while slow processes may take up to 10s (destroyTimeout) before firing
        // onTaskVanished. Drop their bubbles/overlays as soon as removal begins.
        val hookedRemoved = mutableSetOf<String>()
        fun hookRemovalMethods(cls: Class<*>?) {
            cls?.declaredMethods?.filter {
                (it.name == "onTaskRemoved" && it.parameterCount == 1 && it.parameterTypes[0] == Int::class.javaPrimitiveType) ||
                    (it.name == "onTaskRemovalStarted" && it.parameterCount == 1 &&
                        (it.parameterTypes[0] == RunningTaskInfo::class.java || it.parameterTypes[0] == Int::class.javaPrimitiveType))
            }?.forEach { m ->
                val sig = "${m.name}(${m.parameterTypes.joinToString(",") { it.name }})"
                if (!hookedRemoved.add(sig)) return@forEach
                val checkAlive = m.name == "onTaskRemovalStarted"
                hook(m).intercept { chain ->
                    if (chain.thisObject?.javaClass == stack) {
                        val arg = chain.getArg(0)
                        val id = if (arg is RunningTaskInfo) arg.taskId else arg as Int
                        if (!checkAlive) {
                            windows.closingIds.add(id)
                            windows.pendingOpenTransitions.remove(id)
                        }
                        windows.main.post { windows.removed(id, checkAlive) }
                    }
                    chain.proceed()
                }
            }
        }
        hookRemovalMethods(stack)
        hookRemovalMethods(stack.superclass)
        // Android may leave an always-on-top root visible even after it accepted
        // moveTaskToBack. Its TO_BACK request still identifies the departing task.
        val player = loader.loadClass(prefix + "transition.Transitions\$TransitionPlayerImpl")
        hook(player.declaredMethods.first { it.name == "requestStartTransition" }).intercept { chain
            ->
            val request = chain.getArg(1)
            val reqType = request?.call("getType") as? Int
            val target = request?.call("getTriggerTask")
            if (target != null && reqType in listOf(1, 3)) {
                val id = target.field("taskId") as Int
                val now = SystemClock.uptimeMillis()
                windows.pendingOpenTransitions[id] = now
                windows.main.postDelayed({ windows.pendingOpenTransitions.remove(id, now) }, 500L)
            } else if (target != null && reqType == 2) {
                windows.pendingOpenTransitions.remove(target.field("taskId") as Int)
            }
            if (windows.transforms.isNotEmpty() && reqType == 4) {
                if (target != null) {
                    val id = target.field("taskId") as Int
                    val token = target.field("token")
                    windows.main.post {
                        val task = windows.tasks[id]
                        if (
                            task != null &&
                                task.token == token &&
                                task.visible &&
                                task.mode == Mode.NORMAL &&
                                !task.exiting &&
                                !task.closing
                        ) {
                            Log.i(TAG, "task $id moved to back")
                            task.exit(true)
                        }
                    }
                }
            }
            chain.proceed()
        }
        if (Build.VERSION.SDK_INT >= 37) windows.split.installPairSwitch(this, loader)
        val recents = loader.loadClass(prefix + "recents.RecentsTransitionHandler")
        for (method in recents.declaredMethods.filter { it.name == "startRecentsTransition" }) {
            hook(method).intercept { chain ->
                // Recents builds its animation targets from the currently focused task.
                if (windows.transforms.isNotEmpty()) onMain { windows.recents.prepare() }
                chain.proceed()
            }
        }
        installBackAnimation(windows)
        val listener = loader.loadClass(prefix + "freeform.FreeformTaskListener")
        for (method in listener.declaredMethods) when (method.name) {
            "onTaskAppeared" ->
                hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val task = chain.getArg(0) as RunningTaskInfo
                    val leash = chain.getArg(1) as SurfaceControl
                    if (windows.accepts(task) && leash.isValid) {
                        val copy = leash.copyForTask()
                        windows.main.post { windows.appear(task, copy) }
                    }
                    result
                }
            "onTaskInfoChanged",
            "onTaskVanished" ->
                hook(method).intercept { chain ->
                    val task = chain.getArg(0) as RunningTaskInfo
                    if (method.name == "onTaskVanished" &&
                        !windows.hasPendingOpen(task.taskId) &&
                        !windows.vanishedPinning.containsKey(task.taskId) &&
                        task.taskId !in windows.vanishedAnimating &&
                        task.taskId !in windows.closingIds
                    ) {
                        val floating = windows.tasks[task.taskId]
                        if (floating != null &&
                            !floating.shellFullscreen &&
                            !floating.exiting &&
                            !floating.closing &&
                            !floating.isPinning &&
                            floating.mode != Mode.PINNED
                        ) {
                            val sc = windows.transforms[task.taskId]?.sc
                            if (sc != null) runCatching {
                                if (sc.isValid) SurfaceControl.Transaction().use {
                                    it.setLayer(sc, 0)
                                        .setScale(sc, 1f, 1f)
                                        .setAlpha(sc, 1f)
                                        .setCrop(sc, null)
                                        .setPosition(sc, 0f, 0f)
                                    it.call("setCornerRadius", sc, 0f)
                                    it.call("setShadowRadius", sc, 0f)
                                    it.apply()
                                }
                            }
                        }
                    }
                    val result = chain.proceed()
                    windows.main.post {
                        if (method.name == "onTaskVanished") windows.vanish(task)
                        else windows.update(task)
                    }
                    result
                }
        }
        val caption = loader.loadClass(prefix + "windowdecor.CaptionWindowDecorViewModel")
        for (method in caption.declaredMethods) when (method.name) {
            "onTaskOpening",
            "onTaskChanging",
            "onTaskInfoChanged",
            "onTaskClosing" ->
                hook(method).intercept { chain ->
                    val task = chain.getArg(0) as RunningTaskInfo
                    if (!windows.accepts(task)) chain.proceed()
                    else {
                        if (method.parameterCount == 4) {
                            val start = chain.getArg(2) as SurfaceControl.Transaction
                            val finish = chain.getArg(3) as SurfaceControl.Transaction
                            val t = windows.tasks[task.taskId]
                            if (t == null || (!t.closing && !t.exiting)) {
                                windows.transforms[task.taskId]?.let {
                                    it.applyTo(start)
                                    it.applyTo(finish)
                                }
                            }
                            windows.main.post {
                                windows.transition(task, method.name == "onTaskOpening")
                            }
                        }
                        if (method.returnType == Boolean::class.javaPrimitiveType) true else null
                    }
                }
        }
        // A temporary panel can open together with a translucent caller activity
        // or the exit of the system chooser. Only the panel has a task spring.
        val fillsTask = 1 shl 10 // FLAG_FILLS_TASK
        val translucentActivity = (1 shl 2) or fillsTask // FLAG_TRANSLUCENT | FLAG_FILLS_TASK
        val systemWindowFlag = runCatching {
            Class.forName("android.window.TransitionInfo")
                .getField("FLAG_IS_SYSTEM_WINDOW").getInt(null)
        }.getOrDefault(0)
        val ignoredOverlayFlags = 2 or systemWindowFlag
        val remote = loader.loadClass(prefix + "transition.RemoteTransitionHandler")
        val defaultHandler = runCatching {
            loader.loadClass(prefix + "transition.DefaultTransitionHandler")
        }.getOrNull()
        val mixedHandler = runCatching {
            loader.loadClass(prefix + "transition.DefaultMixedHandler")
        }.getOrNull()
        class StationaryEntry(val taskId: Int, val taskPrefix: String, val activitySuffix: String, val frame: Transform)
        val stationaryGuard = ThreadLocal<List<StationaryEntry>>()
        val inStationaryFixup = ThreadLocal<Boolean>()
        val txClass = SurfaceControl.Transaction::class.java
        for (mName in listOf("setPosition", "setWindowCrop", "setCrop", "reparent")) {
            txClass.declaredMethods.filter {
                it.name == mName && it.parameterTypes.firstOrNull() == SurfaceControl::class.java
            }.forEach { m ->
                hook(m).intercept { chain ->
                    val entries = stationaryGuard.get()
                    if (entries == null || inStationaryFixup.get() == true) return@intercept chain.proceed()
                    val sc = chain.getArg(0) as? SurfaceControl ?: return@intercept chain.proceed()
                    val name = sc.toString()
                    when (m.name) {
                        "setPosition" -> if (m.parameterCount == 3 &&
                            m.parameterTypes[1] == Float::class.javaPrimitiveType &&
                            m.parameterTypes[2] == Float::class.javaPrimitiveType
                        ) {
                            entries.firstOrNull { name.startsWith(it.taskPrefix) }?.let { entry ->
                                val args = chain.args.toTypedArray()
                                args[1] = entry.frame.x
                                args[2] = entry.frame.y
                                return@intercept chain.proceed(args)
                            }
                        }
                        "setWindowCrop" -> if (m.parameterCount == 3 &&
                            m.parameterTypes[1] == Int::class.javaPrimitiveType &&
                            m.parameterTypes[2] == Int::class.javaPrimitiveType
                        ) {
                            entries.firstOrNull { name.startsWith(it.taskPrefix) }?.let { entry ->
                                val args = chain.args.toTypedArray()
                                args[1] = entry.frame.crop.width()
                                args[2] = entry.frame.crop.height()
                                return@intercept chain.proceed(args)
                            }
                        }
                        "setCrop" -> if (m.parameterCount == 2) {
                            entries.firstOrNull { name.startsWith(it.taskPrefix) }?.let { entry ->
                                val args = chain.args.toTypedArray()
                                args[1] = entry.frame.crop
                                return@intercept chain.proceed(args)
                            }
                        }
                        "reparent" -> if (m.parameterCount == 2 && name.startsWith("Surface(name=ActivityRecord{")) {
                            val newParent = chain.getArg(1) as? SurfaceControl
                            val parentName = newParent?.toString()
                            if (newParent != null && newParent.isValid &&
                                parentName?.startsWith("Surface(name=Transition ActivityWrap:") == true
                            ) {
                                entries.firstOrNull { name.contains(it.activitySuffix) }?.let { entry ->
                                    val tx = chain.thisObject as SurfaceControl.Transaction
                                    inStationaryFixup.set(true)
                                    try {
                                        if (entry.frame.sc.isValid) {
                                            tx.reparent(newParent, entry.frame.sc)
                                            tx.setPosition(newParent, 0f, 0f)
                                        }
                                        return@intercept chain.proceed()
                                    } finally {
                                        inStationaryFixup.remove()
                                    }
                                }
                            }
                        }
                    }
                    chain.proceed()
                }
            }
        }
        val startAnimationHook: (io.github.libxposed.api.XposedInterface.Chain) -> Any? = handler@{ chain ->
            val infoObj = chain.getArg(1)!!
            val transitionType = infoObj.call("getType") as Int
            val changes = infoObj.call("getChanges") as List<*>
            fun proceedWithStationary(): Any? {
                val startTx = chain.getArg(2) as SurfaceControl.Transaction
                val endTx = chain.getArg(3) as SurfaceControl.Transaction
                val entries = mutableListOf<StationaryEntry>()
                for (item in changes) {
                    val task = item?.call("getTaskInfo") as? RunningTaskInfo ?: continue
                    if (task.mode != FREEFORM || item.call("getMode") != 6) continue
                    if (item.call("getStartAbsBounds") != item.call("getEndAbsBounds") ||
                        item.call("getStartRotation") != item.call("getEndRotation")
                    ) continue
                    if (task.taskId in windows.closingIds || task.taskId in windows.vanishedAnimating) continue
                    val floating = windows.tasks[task.taskId] ?: continue
                    if (floating.closing || floating.exiting || floating.shellFullscreen) continue
                    val frame = windows.transforms[task.taskId]?.takeIf { it.visible } ?: continue
                    val leash = item.call("getLeash") as? SurfaceControl
                    val target = if (leash != null && leash.isValid) frame.copy(sc = leash) else frame
                    target.applyTo(startTx)
                    target.applyTo(endTx)
                    entries += StationaryEntry(
                        taskId = task.taskId,
                        taskPrefix = "Surface(name=Task=${task.taskId}#",
                        activitySuffix = " t${task.taskId}}#",
                        frame = target,
                    )
                }
                if (entries.isEmpty()) return chain.proceed()
                val prev = stationaryGuard.get()
                stationaryGuard.set(entries)
                return try {
                    chain.proceed()
                } finally {
                    if (prev == null) stationaryGuard.remove() else stationaryGuard.set(prev)
                }
            }
            fun rewriteChangeToFront(change: Any, id: Int, startTx: SurfaceControl.Transaction, endTx: SurfaceControl.Transaction) {
                (change.call("getSnapshot") as? SurfaceControl)?.takeIf { it.isValid }?.let { snap ->
                    startTx.setVisibility(snap, false).setAlpha(snap, 0f)
                    endTx.setVisibility(snap, false).setAlpha(snap, 0f)
                }
                (change.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                    for (tx in listOf(startTx, endTx)) {
                        tx.setScale(leash, 1f, 1f)
                            .setPosition(leash, 0f, 0f)
                            .setCrop(leash, null)
                            .setAlpha(leash, 1f)
                            .setVisibility(leash, true)
                        tx.call("setCornerRadius", leash, 0f)
                        tx.call("setShadowRadius", leash, 0f)
                    }
                }
                if (change.call("getMode") == 6) {
                    runCatching {
                        val endBounds = change.call("getEndAbsBounds") as? Rect
                        change.call("setMode", 3) // TRANSIT_TO_FRONT
                        change.javaClass.declaredMethods
                            .firstOrNull { it.name == "setSnapshot" }
                            ?.apply { isAccessible = true }
                            ?.let { m ->
                                when (m.parameterCount) {
                                    2 -> m.invoke(change, null, 0f)
                                    1 -> m.invoke(change, null)
                                }
                            }
                        if (endBounds != null && !endBounds.isEmpty) {
                            change.call("setStartAbsBounds", endBounds)
                        }
                        runCatching { change.call("setEndRelOffset", 0, 0) }
                    }.onFailure { Log.w(TAG, "rewrite CHANGE->TO_FRONT failed for $id", it) }
                }
            }
            if (transitionType in listOf(1, 3)) {
                val startTx = chain.getArg(2) as SurfaceControl.Transaction
                val endTx = chain.getArg(3) as SurfaceControl.Transaction
                for (item in changes) {
                    val task = item?.call("getTaskInfo") as? RunningTaskInfo ?: continue
                    if (task.mode != 1 || item.call("getMode") !in listOf(1, 3, 6)) continue
                    val hadPending = windows.pendingCloseResets.containsKey(task.taskId)
                    val hadExited = windows.recentlyExited.containsKey(task.taskId)
                    val hadDirty = task.taskId in windows.dirtyCorners
                    if ((hadPending || hadExited || hadDirty) &&
                        task.taskId !in windows.tasks &&
                        task.taskId !in windows.vanishedAnimating &&
                        !windows.vanishedPinning.containsKey(task.taskId)
                    ) {
                        val qTime = android.os.SystemClock.uptimeMillis()
                        windows.recentQuickstep[task.taskId] = qTime
                        windows.main.postDelayed({ windows.recentQuickstep.remove(task.taskId, qTime) }, 800L)
                        if (hadPending || hadExited) {
                            windows.cancelPendingCloseReset(task.taskId)
                            windows.recentlyExited.remove(task.taskId)
                            rewriteChangeToFront(item, task.taskId, startTx, endTx)
                            windows.dirtyCorners.remove(task.taskId)
                        } else if (hadDirty) {
                            (item.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                                for (tx in listOf(startTx, endTx)) {
                                    tx.call("setCornerRadius", leash, 0f)
                                    tx.call("setShadowRadius", leash, 0f)
                                }
                            }
                            windows.dirtyCorners.remove(task.taskId)
                        }
                    }
                }
            }
            val pinningChange = if (transitionType in listOf(1, 3)) {
                changes.firstOrNull { item ->
                    val task = item!!.call("getTaskInfo") as? RunningTaskInfo ?: return@firstOrNull false
                    task.mode == 1 &&
                        item.call("getMode") in listOf(1, 3, 6) &&
                        (windows.vanishedPinning.containsKey(task.taskId) ||
                            windows.tasks[task.taskId]?.let { it.isPinning || it.mode == Mode.PINNED } == true)
                }
            } else null
            if (pinningChange != null) {
                val info = pinningChange.call("getTaskInfo") as RunningTaskInfo
                windows.vanishedPinning.remove(info.taskId)
                windows.dirtyCorners.remove(info.taskId)
                val qTime = android.os.SystemClock.uptimeMillis()
                windows.recentQuickstep[info.taskId] = qTime
                windows.main.postDelayed({ windows.recentQuickstep.remove(info.taskId, qTime) }, 800L)
                val start = chain.getArg(2) as SurfaceControl.Transaction
                val end = chain.getArg(3) as SurfaceControl.Transaction
                rewriteChangeToFront(pinningChange, info.taskId, start, end)
                return@handler chain.proceed()
            }
            val launchChange = if (transitionType in listOf(1, 3)) {
                changes.firstOrNull { item ->
                    val task = item!!.call("getTaskInfo") as? RunningTaskInfo ?: return@firstOrNull false
                    task.mode == 1 &&
                        item.call("getMode") in listOf(1, 3, 6) &&
                        !windows.vanishedPinning.containsKey(task.taskId) &&
                        windows.tasks[task.taskId]?.isPinning != true &&
                        (windows.hasRecentFullscreen(task.taskId, task.tokenHandle) ||
                            (windows.tasks[task.taskId]?.let { !it.shellFullscreen && !it.closing && !it.exiting } == true &&
                                windows.transforms[task.taskId]?.let { it.visible && it.alpha > 0.01f } == true))
                }
            } else null
            if (launchChange != null) {
                val info = launchChange.call("getTaskInfo") as RunningTaskInfo
                val saved = windows.takeRecentFullscreen(info.taskId, info.tokenHandle)
                    ?: windows.transforms[info.taskId]?.takeIf { it.visible && it.alpha > 0.01f }?.let { source ->
                        VanishedFullscreen(
                            source = source,
                            token = info.tokenHandle,
                            insets = windows.fullscreenInsets,
                            move = if (windows.config.flyme) FlymeMove.MINI_FULLSCREEN else null,
                            time = android.os.SystemClock.uptimeMillis(),
                        )
                    }
                if (saved != null) {
                    windows.pendingOpenTransitions.remove(info.taskId)
                    val start = chain.getArg(2) as SurfaceControl.Transaction
                    val end = chain.getArg(3) as SurfaceControl.Transaction
                    val finish = chain.getArg(4)!!
                    val shellThread = Handler(Looper.myLooper()!!)
                    val handled = try {
                        val token = chain.getArg(0) as IBinder
                        runCatching {
                            startVanishedFullscreen(
                                windows, info.taskId, saved, token, infoObj, start, end,
                            ) { layer ->
                                shellThread.post {
                                    try {
                                        finish.call("onTransitionFinished", null)
                                    } finally {
                                        layer.release()
                                    }
                                }
                            }
                        }.getOrElse {
                            Log.w(TAG, "vanished fullscreen animation failed for ${info.taskId}", it)
                            false
                        }
                    } finally {
                        saved.leash?.release()
                    }
                    if (handled) {
                        windows.dirtyCorners.remove(info.taskId)
                        return@handler true
                    }
                    windows.vanishedAnimating.remove(info.taskId)
                    windows.dirtyCorners.remove(info.taskId)
                    (launchChange.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                        for (tx in listOf(start, end)) {
                            tx.setScale(leash, 1f, 1f)
                                .setPosition(leash, 0f, 0f)
                                .setCrop(leash, null)
                                .setAlpha(leash, 1f)
                                .setVisibility(leash, true)
                            tx.call("setCornerRadius", leash, 0f)
                            tx.call("setShadowRadius", leash, 0f)
                        }
                    }
                }
            }
            val supersededClose = if (changes.size == 1) changes[0]?.let { item ->
                val task = item.call("getTaskInfo") as? RunningTaskInfo
                item.takeIf {
                    task != null &&
                        it.call("getMode") == 2 &&
                        task.mode == FREEFORM &&
                        task.taskId in windows.supersededIds
                }
            } else null
            if (supersededClose != null) {
                val info = supersededClose.call("getTaskInfo") as RunningTaskInfo
                val start = chain.getArg(2) as SurfaceControl.Transaction
                val end = chain.getArg(3) as SurfaceControl.Transaction
                val finish = chain.getArg(4)!!
                val leash = supersededClose.call("getLeash") as? SurfaceControl
                if (leash != null && leash.isValid) {
                    start.setVisibility(leash, false).setAlpha(leash, 0f)
                    end.setVisibility(leash, false).setAlpha(leash, 0f)
                }
                start.apply()
                windows.supersededIds.remove(info.taskId)
                Handler(Looper.myLooper()!!).post { finish.call("onTransitionFinished", null) }
                return@handler true
            }
            val closingPanel = changes.singleOrNull { item ->
                val task = item!!.call("getTaskInfo") as? RunningTaskInfo
                task != null &&
                    item.call("getMode") == 2 &&
                    (task.baseIntent.temporaryWindow || windows.config.flyme) &&
                    windows.accepts(task)
            }
            if (
                closingPanel != null &&
                    changes.all { item ->
                        item === closingPanel ||
                            when (item!!.call("getMode")) {
                                2,
                                4 ->
                                    item.call("getTaskInfo") == null &&
                                        (item.call("getFlags") as Int) and
                                            translucentActivity == translucentActivity
                                3 -> {
                                    val revealed = item.call("getTaskInfo") as? RunningTaskInfo
                                    windows.config.flyme && revealed?.mode == FREEFORM &&
                                        windows.transforms[revealed.taskId]?.visible == true
                                }
                                6 ->
                                    item.call("getStartAbsBounds") ==
                                        item.call("getEndAbsBounds") &&
                                        item.call("getStartRotation") ==
                                            item.call("getEndRotation")
                                else -> false
                            }
                    }
            ) {
                val info = closingPanel.call("getTaskInfo") as RunningTaskInfo
                val start = chain.getArg(2) as SurfaceControl.Transaction
                val end = chain.getArg(3) as SurfaceControl.Transaction
                val finish = chain.getArg(4)!!
                val shellThread = Handler(Looper.myLooper()!!)
                val leash = closingPanel.call("getLeash") as SurfaceControl
                val frame = windows.transforms[info.taskId]
                val revealed = mutableListOf<Int>()
                for (item in changes) {
                    if (item === closingPanel) continue
                    if (item!!.call("getMode") in listOf(2, 4)) {
                        start.setVisibility(item.call("getLeash") as SurfaceControl, false)
                    } else if (windows.config.flyme) {
                        val other = item.call("getTaskInfo") as? RunningTaskInfo ?: continue
                        if (other.mode != FREEFORM) continue
                        if (windows.tasks[other.taskId]?.let { it.closing || it.exiting } == true) continue
                        revealed += other.taskId
                        windows.transforms[other.taskId]?.applyTo(start)
                    }
                }
                // Shell owns removal after a result. Animate from the on-screen geometry,
                // and never restore the full-size task in the finish transaction.
                if (frame != null && windows.tasks[info.taskId]?.closing != true) frame.applyTo(start)
                else start.setVisibility(leash, false)
                end.setVisibility(leash, false)
                start.apply()
                fun done() {
                    shellThread.post {
                        // Shell can reset the exposed task to its unscaled bounds on finish.
                        for (id in revealed) {
                            if (windows.tasks[id]?.let { it.closing || it.exiting } != true)
                                windows.transforms[id]?.applyTo(end)
                        }
                        finish.call("onTransitionFinished", null)
                    }
                }
                onMain {
                    val task = windows.tasks[info.taskId]
                    if (task == null || task.exiting || frame?.visible != true) done()
                    else task.closeFromShell(::done)
                }
                return@handler true
            }
            // Shell can group an activity handoff as a CLOSE, leaving the
            // incoming page transparent until the finish transaction.
            // A concurrent bounds configure() on the freeform task or a MOVE_TO_TOP
            // on the underlying fullscreen app can add extra task CHANGE entries.
            if (changes.size >= 2 && (windows.relays.isNotEmpty() || windows.transforms.isNotEmpty())) {
                val outgoing = changes.firstOrNull { it!!.call("getTaskInfo") == null && it.call("getMode") in listOf(2, 4) }
                val incoming = changes.firstOrNull { it!!.call("getTaskInfo") == null && it.call("getMode") in listOf(1, 3) }
                if (outgoing != null && incoming != null) {
                    val relayTaskId =
                        if (Build.VERSION.SDK_INT >= 37)
                            (outgoing.call("getActivityTransitionInfo")?.call("getTaskId") as? Int)
                                ?.takeIf { it == incoming.call("getActivityTransitionInfo")?.call("getTaskId") }
                        else null
                    val freeformChanges = mutableListOf<SurfaceControl>()
                    val extrasOk = changes.all { item ->
                        item === outgoing || item === incoming || run {
                            val other = item?.call("getTaskInfo") as? RunningTaskInfo ?: return@run false
                            if (item.call("getMode") != 6) return@run false
                            when (other.mode) {
                                1 -> true
                                FREEFORM -> {
                                    if (relayTaskId != null && other.taskId != relayTaskId) return@run false
                                    (item.call("getLeash") as? SurfaceControl)?.let { freeformChanges += it }
                                    true
                                }
                                else -> false
                            }
                        }
                    }
                    if (extrasOk) {
                        val relay = if (windows.relays.isEmpty()) null else windows.takeRelay(outgoing, incoming)
                        if (relay != null || isLinkHandoff(windows, outgoing, incoming)) {
                            val t = chain.getArg(2) as SurfaceControl.Transaction
                            val end = chain.getArg(3) as SurfaceControl.Transaction
                            val page = incoming.call("getLeash") as SurfaceControl
                            val outLeash = outgoing.call("getLeash") as SurfaceControl
                            t.setVisibility(outLeash, false)
                                .setVisibility(page, true)
                                .setAlpha(page, 1f)
                            end.setVisibility(outLeash, false)
                                .setVisibility(page, true)
                                .setAlpha(page, 1f)
                            fun protectTask(tx: SurfaceControl.Transaction) {
                                relay?.coverShare(tx)
                                if (relayTaskId != null) {
                                    val frame = windows.transforms[relayTaskId]
                                    if (frame != null) {
                                        if (relay == null) frame.applyTo(tx)
                                        for (sc in freeformChanges) if (sc.isValid) frame.copy(sc = sc).applyTo(tx)
                                    } else {
                                        for (sc in freeformChanges) if (sc.isValid) tx.setAlpha(sc, 0f)
                                    }
                                }
                            }
                            protectTask(t)
                            protectTask(end)
                            t.apply()
                            val finish = chain.getArg(4)!!
                            Handler(Looper.myLooper()!!).post {
                                protectTask(end)
                                finish.call("onTransitionFinished", null)
                                if (relay != null) windows.main.post { relay.revealShare() }
                            }
                            return@handler true
                        }
                    }
                }
            }
            val change =
                changes.singleOrNull { item ->
                    val task =
                        item!!.call("getTaskInfo") as? RunningTaskInfo
                            ?: return@singleOrNull false
                    if (!windows.accepts(task)) return@singleOrNull false
                    when (item.call("getMode")) {
                        1,
                        3 -> true
                        // A late splash replacement or system-window overlay can submit
                        // a CHANGE that resets the crop even though the app bounds did not change.
                        6 ->
                            windows.transforms[task.taskId]?.visible == true &&
                                item.call("getStartAbsBounds") ==
                                    item.call("getEndAbsBounds") &&
                                item.call("getStartRotation") == item.call("getEndRotation") &&
                                changes.all { other ->
                                    other === item ||
                                        (other!!.call("getTaskInfo") == null &&
                                            (other.call("getFlags") as Int) and ignoredOverlayFlags != 0)
                                }
                        else -> false
                    }
                } ?: return@handler proceedWithStationary()
            val info = change.call("getTaskInfo") as RunningTaskInfo
            val share = info.baseIntent.shareRequest
            val link = info.baseIntent.isAppLink && change.call("getMode") in listOf(1, 3)
            val managedOpen =
                change.call("getMode") in listOf(1, 3) &&
                    windows.tasks[info.taskId]?.let {
                        !it.exiting && !it.closing && !it.shellFullscreen
                    } == true &&
                    windows.transforms.containsKey(info.taskId)
            if (
                change.call("getMode") != 6 &&
                    !windows.iconLaunch(info) &&
                    !managedOpen &&
                    info.baseIntent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION == 0 &&
                    !link &&
                    !share
            )
                return@handler proceedWithStationary()
            val closing = mutableListOf<SurfaceControl>()
            val relays = mutableListOf<SurfaceControl>()
            val stationary = mutableListOf<Int>()
            for (item in changes) {
                if (item === change) continue
                val other = item!!.call("getTaskInfo") as? RunningTaskInfo
                val flags = item.call("getFlags") as Int
                if (other == null && flags and ignoredOverlayFlags != 0) continue
                val mode = item.call("getMode")
                // A transparent proxy has no TaskInfo. Letting Shell animate the
                // whole group gives the desktop animator a second writer on the panel.
                if (
                    (link || info.baseIntent.temporaryWindow) &&
                        other == null &&
                        mode in listOf(1, 3) &&
                        flags and translucentActivity == translucentActivity &&
                        item.call("getActivityComponent") != null
                ) {
                    relays += item.call("getLeash") as SurfaceControl
                    continue
                }
                if (
                    mode == 6 &&
                        item.call("getStartAbsBounds") == item.call("getEndAbsBounds") &&
                        item.call("getStartRotation") == item.call("getEndRotation")
                ) {
                    if (other?.mode == 1) continue
                    if (link && other?.mode == FREEFORM && windows.transforms[other.taskId]?.visible == true) {
                        stationary += other.taskId
                        continue
                    }
                }
                // The chooser can also be an opaque or translucent activity inside
                // the caller's task (e.g. Photos SharouselActivity closing to reveal
                // HomeActivity). Hide the chooser and keep the caller activity visible.
                if (
                    (share || info.baseIntent.temporaryWindow) &&
                        mode in listOf(2, 4) &&
                        (other?.mode == 1 ||
                            share &&
                                other == null &&
                                (flags and translucentActivity == translucentActivity ||
                                    flags and fillsTask != 0 &&
                                        item.call("getActivityComponent") != null))
                ) {
                    closing += item.call("getLeash") as SurfaceControl
                    continue
                }
                if (
                    share &&
                        other == null &&
                        mode in listOf(1, 3) &&
                        flags and fillsTask != 0 &&
                        item.call("getActivityComponent") != null
                ) {
                    relays += item.call("getLeash") as SurfaceControl
                    continue
                }
                return@handler proceedWithStationary()
            }
            val start = chain.getArg(2) as SurfaceControl.Transaction
            val end = chain.getArg(3) as SurfaceControl.Transaction
            val leash = change.call("getLeash") as SurfaceControl
            (change.call("getSnapshot") as? SurfaceControl)?.let {
                start.setVisibility(it, false)
            }
            fun compose(t: SurfaceControl.Transaction) {
                for (id in stationary) windows.transforms[id]?.applyTo(t)
                val frame = windows.transforms[info.taskId]
                if (frame == null) t.setAlpha(leash, 0f)
                else (if (leash.isValid) frame.copy(sc = leash) else frame).applyTo(t)
            }
            // The chooser owns a separate dim surface. Remove both in the
            // opening transaction so the dim cannot outlive its window.
            for (layer in closing) start.setVisibility(layer, false)
            // setupStartState can leave the incoming activity at zero alpha.
            for (layer in relays) start.setVisibility(layer, true).setAlpha(layer, 1f)
            compose(start)
            start.apply()
            val finish = chain.getArg(4)!!
            Handler(Looper.myLooper()!!).post {
                // The first app frame can land between OPEN and finish.
                compose(end)
                finish.call("onTransitionFinished", null)
            }
            true
        }
        hook(remote.declaredMethods.first { it.name == "startAnimation" && it.parameterCount == 5 })
            .intercept(startAnimationHook)
        // When a warm app with a splash/trampoline activity (e.g. SplashActivity -> GameActivity)
        // launches from the desktop, the trampoline immediately finishes inside the task while
        // QuickstepLaunch is still animating. Forwarding that intra-task merge to QuickstepLaunch
        // causes Pixel Launcher to abort the launch animation in ~80ms.
        remote.declaredMethods.filter { it.name == "mergeAnimation" && it.parameterCount in 5..6 }
            .forEach { mergeMethod ->
                val pTypes = mergeMethod.parameterTypes
                hook(mergeMethod).intercept { chain ->
                    val binderIndices = pTypes.indices.filter { pTypes[it] == IBinder::class.java }
                    val mergeTarget = binderIndices.getOrNull(1)?.let { chain.getArg(it) as? IBinder }
                    if (mergeTarget != null) {
                        windows.activeVanished.remove(mergeTarget)?.invoke()
                    }
                    val handled = runCatching {
                        val infoObj = chain.getArg(1) ?: return@runCatching false
                        if (infoObj.call("getType") !in listOf(1, 3)) return@runCatching false
                        val changes = infoObj.call("getChanges") as? List<*> ?: return@runCatching false
                        if (changes.size != 2) return@runCatching false
                        val first = changes[0] ?: return@runCatching false
                        val second = changes[1] ?: return@runCatching false
                        if (first.call("getTaskInfo") != null || second.call("getTaskInfo") != null)
                            return@runCatching false
                        val firstAct = first.call("getActivityTransitionInfo") ?: return@runCatching false
                        val secondAct = second.call("getActivityTransitionInfo") ?: return@runCatching false
                        val taskId = firstAct.call("getTaskId") as? Int ?: return@runCatching false
                        if (secondAct.call("getTaskId") != taskId) return@runCatching false
                        val closing = changes.firstOrNull { it!!.call("getMode") in listOf(2, 4) }
                            ?: return@runCatching false
                        val opening = changes.firstOrNull { it!!.call("getMode") in listOf(1, 3) }
                            ?: return@runCatching false
                        val txClass = SurfaceControl.Transaction::class.java
                        val txIndices = pTypes.indices.filter { pTypes[it] == txClass }
                        val binderIndices = pTypes.indices.filter { pTypes[it] == IBinder::class.java }
                        if (txIndices.isEmpty() || binderIndices.size < 2) return@runCatching false
                        val mergeTarget = chain.getArg(binderIndices[1]) as? IBinder ?: return@runCatching false
                        val activeRemote = runCatching {
                            val map = chain.thisObject!!.javaClass.declaredFields
                                .firstOrNull { Map::class.java.isAssignableFrom(it.type) }
                                ?.apply { isAccessible = true }
                                ?.get(chain.thisObject) as? Map<*, *>
                            map?.get(mergeTarget)
                        }.getOrNull()
                        if (activeRemote != null && !activeRemote.toString().contains("QuickstepLaunch"))
                            return@runCatching false
                        val startT = chain.getArg(txIndices[0]) as SurfaceControl.Transaction
                        val finishT = txIndices.getOrNull(1)?.let { chain.getArg(it) as? SurfaceControl.Transaction }
                        val finishCb = chain.getArg(pTypes.lastIndex)!!
                        val closeLeash = closing.call("getLeash") as SurfaceControl
                        val openLeash = opening.call("getLeash") as SurfaceControl
                        if (closeLeash.isValid) startT.setVisibility(closeLeash, false)
                        if (openLeash.isValid) startT.setVisibility(openLeash, true).setAlpha(openLeash, 1f)
                        startT.apply()
                        finishT?.let {
                            if (closeLeash.isValid) it.setVisibility(closeLeash, false)
                            if (openLeash.isValid) it.setVisibility(openLeash, true).setAlpha(openLeash, 1f)
                        }
                        finishCb.call("onTransitionFinished", null)
                        Log.i(TAG, "absorbed intra-task splash merge for task=$taskId")
                        true
                    }.getOrElse {
                        Log.w(TAG, "mergeAnimation guard failed", it)
                        false
                    }
                    if (handled) null else chain.proceed()
                }
            }
        defaultHandler?.declaredMethods?.firstOrNull {
            it.name == "startAnimation" && it.parameterCount == 5
        }?.let { hook(it).intercept(startAnimationHook) }
        mixedHandler?.declaredMethods?.firstOrNull {
            it.name == "startAnimation" && it.parameterCount == 5
        }?.let { hook(it).intercept(startAnimationHook) }
        listOfNotNull(defaultHandler, mixedHandler).forEach { cls ->
            cls.declaredMethods.filter { it.name == "mergeAnimation" && it.parameterCount in 5..6 }
                .forEach { mergeMethod ->
                    val binderIndices = mergeMethod.parameterTypes.indices.filter {
                        mergeMethod.parameterTypes[it] == IBinder::class.java
                    }
                    if (binderIndices.size >= 2) {
                        hook(mergeMethod).intercept { chain ->
                            val mergeTarget = chain.getArg(binderIndices[1]) as? IBinder
                            if (mergeTarget != null) {
                                windows.activeVanished.remove(mergeTarget)?.invoke()
                            }
                            chain.proceed()
                        }
                    }
                }
        }
        // Shell restores the original task transform when it reparents the recents
        // leash. Reapply the latest frame in that same transaction, before it is shown.
        val recentsFinish = mutableMapOf<IBinder, SurfaceControl.Transaction>()
        val rotationFinish = mutableMapOf<IBinder, Triple<SurfaceControl.Transaction, List<Int>, Int>>()
        val clearFreeformActivityBg: (Any) -> Unit = { info ->
            runCatching {
                val changes = info.call("getChanges") as? List<*> ?: return@runCatching
                for (item in changes) {
                    if (item == null || item.call("getTaskInfo") != null) continue
                    val actInfo = item.call("getActivityTransitionInfo") ?: continue
                    val taskId = actInfo.call("getTaskId") as? Int ?: continue
                    if (taskId !in windows.tasks) continue
                    val cls = item.javaClass
                    val setter = cls.declaredMethods.firstOrNull {
                        it.name == "setBackgroundColor" && it.parameterCount == 1
                    }
                    if (setter != null) {
                        setter.isAccessible = true
                        setter.invoke(item, 0)
                    } else {
                        cls.getDeclaredField("mBackgroundColor")
                            .apply { isAccessible = true }
                            .setInt(item, 0)
                    }
                }
            }
        }
        val observer = loader.loadClass(prefix + "freeform.FreeformTaskTransitionObserver")
        for (method in observer.declaredMethods) when (method.name) {
            "onTransitionReady" ->
                hook(method).intercept { chain ->
                    val info = chain.getArg(1)!!
                    clearFreeformActivityBg(info)
                    val result = chain.proceed()
                    val token = chain.getArg(0) as IBinder
                    // TRANSIT_START_RECENTS_TRANSITION and TRANSIT_END_RECENTS_TRANSITION.
                    // A fullscreen task can enter mini mode after this transition starts.
                    val type = info.call("getType") as Int
                    val startTx = chain.getArg(2) as SurfaceControl.Transaction
                    val finishTx = chain.getArg(3) as SurfaceControl.Transaction
                    if (type in 1021..1022) {
                        recentsFinish[token] = finishTx
                        if (type == 1021 && windows.transforms.isNotEmpty())
                            windows.main.post { windows.recents.warm() }
                    }
                    val changes = info.call("getChanges") as List<*>
                    val rotatedIds = mutableListOf<Int>()
                    var rotatedWidth = 0
                    for (change in changes) {
                        val task = change!!.call("getTaskInfo") as? RunningTaskInfo ?: continue
                        if (task.mode == 1 &&
                            task.taskId in windows.dirtyCorners &&
                            task.taskId !in windows.tasks &&
                            task.taskId !in windows.vanishedAnimating
                        ) {
                            windows.pendingOpenTransitions.remove(task.taskId)
                            (change.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                                for (tx in listOf(startTx, finishTx)) {
                                    tx.call("setCornerRadius", leash, 0f)
                                    tx.call("setShadowRadius", leash, 0f)
                                }
                            }
                            windows.dirtyCorners.remove(task.taskId)
                        }
                        if (task.mode != FREEFORM) continue
                        val startRot = change.call("getStartRotation") as Int
                        val endRot = change.call("getEndRotation") as Int
                        if (type == 6 && startRot != endRot) {
                            val floating = windows.tasks[task.taskId]
                            if (floating != null && floating.mode == Mode.MINI && floating.visible && !floating.exiting && !floating.closing) {
                                val leash = change.call("getLeash") as SurfaceControl
                                if (leash.isValid) {
                                    startTx.setAlpha(leash, 0f)
                                    finishTx.setAlpha(leash, 0f)
                                    rotatedIds += task.taskId
                                    val epz = runCatching { change.call("getEndParentSize") as? android.graphics.Point }.getOrNull()
                                    if (epz != null && epz.x > 0) rotatedWidth = epz.x
                                }
                            }
                        }
                        val mode = change.call("getMode")
                        if (mode == 6 && change.call("getStartAbsBounds") == change.call("getEndAbsBounds")) {
                            val floating = windows.tasks[task.taskId]
                            if (floating != null && !floating.closing && !floating.exiting && !floating.shellFullscreen &&
                                task.taskId !in windows.closingIds && task.taskId !in windows.vanishedAnimating
                            ) {
                                windows.transforms[task.taskId]?.takeIf { it.visible }?.let {
                                    val leash = change.call("getLeash") as? SurfaceControl
                                    val target = if (leash != null && leash.isValid) it.copy(sc = leash) else it
                                    target.applyTo(startTx)
                                    target.applyTo(finishTx)
                                }
                            }
                        }
                        if (mode == 2) {
                            if (task.taskId in windows.supersededIds) {
                                (change.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                                    startTx.setVisibility(leash, false).setAlpha(leash, 0f)
                                    finishTx.setVisibility(leash, false).setAlpha(leash, 0f)
                                }
                                continue
                            }
                            val floating = windows.tasks[task.taskId]
                            if (floating != null && !floating.exiting && !floating.closing && !floating.shellFullscreen) {
                                floating.closing = true
                                windows.closingIds.add(task.taskId)
                                windows.pendingOpenTransitions.remove(task.taskId)
                                (change.call("getLeash") as? SurfaceControl)?.takeIf { it.isValid }?.let { leash ->
                                    startTx.setVisibility(leash, false).setAlpha(leash, 0f)
                                    finishTx.setVisibility(leash, false).setAlpha(leash, 0f)
                                }
                                windows.main.post { windows.removed(task.taskId) }
                                continue
                            }
                        }
                        windows.main.post { windows.transition(task, mode == 1 || mode == 3) }
                    }
                    if (rotatedIds.isNotEmpty()) {
                        rotationFinish[token] = Triple(finishTx, rotatedIds, rotatedWidth)
                    }
                    result
                }
            "onTransitionMerged" ->
                hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val token = chain.getArg(0) as IBinder
                    recentsFinish.remove(token)?.let { finish ->
                        for ((id, frame) in windows.transforms) {
                            if (frame.visible && id !in windows.closingIds &&
                                windows.tasks[id]?.let { it.closing || it.exiting } != true
                            ) frame.applyTo(finish)
                        }
                    }
                    rotationFinish.remove(token)?.let { (finish, ids, endW) ->
                        if (endW > 0 && kotlin.math.abs(windows.screen.width() - endW) < 2) {
                            for (id in ids) {
                                if (id !in windows.closingIds &&
                                    windows.tasks[id]?.let { it.closing || it.exiting } != true
                                ) windows.transforms[id]?.takeIf { it.visible }?.applyTo(finish)
                            }
                        }
                    }
                    windows.main.post { windows.afterTransition() }
                    result
                }
            "onTransitionFinished" ->
                hook(method).intercept { chain ->
                    val result = chain.proceed()
                    val token = chain.getArg(0) as IBinder
                    recentsFinish.remove(token)?.let { finish ->
                        for ((id, frame) in windows.transforms) {
                            if (frame.visible && id !in windows.closingIds &&
                                windows.tasks[id]?.let { it.closing || it.exiting } != true
                            ) frame.applyTo(finish)
                        }
                    }
                    rotationFinish.remove(token)?.let { (finish, ids, endW) ->
                        if (endW > 0 && kotlin.math.abs(windows.screen.width() - endW) < 2) {
                            for (id in ids) {
                                if (id !in windows.closingIds &&
                                    windows.tasks[id]?.let { it.closing || it.exiting } != true
                                ) windows.transforms[id]?.takeIf { it.visible }?.applyTo(finish)
                            }
                        }
                    }
                    windows.main.post { windows.afterTransition() }
                    result
                }
        }
        val tile = loader.loadClass("com.android.systemui.qs.external.CustomTile")
        hook(tile.declaredMethods.first { it.name == "handleClick" }).intercept { chain ->
            val component = chain.thisObject!!.call("getComponent") as android.content.ComponentName
            if (
                component.packageName == PACKAGE &&
                    component.className == "$PACKAGE.MiniTile" &&
                    windows.active()
            ) {
                windows.main.post { windows.shrink() }
                null
            } else chain.proceed()
        }
        windows.observeViewport(this)
        windows.notifications.install(this, loader)
        windows.start(saved)
        if (split != null) windows.main.post { windows.split.resume(split) }
        Log.i(TAG, "SystemUI ready, restored=${saved?.size ?: 0}")
    }

    private fun isLinkHandoff(windows: Windows, outgoing: Any, incoming: Any): Boolean {
        val noAnimation = 1 shl 18 // TransitionInfo.FLAG_NO_ANIMATION
        if ((incoming.call("getFlags") as Int) and noAnimation == 0) return false
        val from = outgoing.call("getActivityComponent") as? android.content.ComponentName ?: return false
        val to = incoming.call("getActivityComponent") as? android.content.ComponentName ?: return false
        if (from.packageName == to.packageName) return false
        if (Build.VERSION.SDK_INT >= 37) {
            val id = incoming.call("getActivityTransitionInfo")!!.call("getTaskId") as Int
            return outgoing.call("getActivityTransitionInfo")!!.call("getTaskId") == id &&
                windows.transforms[id]?.visible == true
        }
        // Android 16 exposes the parent bounds instead of an activity's task id.
        val bounds = incoming.call("getEndAbsBounds")
        return onMain {
            windows.tasks.values.any { task ->
                task.visible && task.logical == bounds &&
                    (task.info.topActivity == from || task.info.topActivity == to)
            }
        }
    }

    private fun installBackAnimation(windows: Windows) {
        val animation = runCatching {
            loader.loadClass("com.android.wm.shell.back.CrossActivityBackAnimation")
        }.getOrNull() ?: return
        val apply = animation.declaredMethods.firstOrNull {
            it.name == "applyTransaction" && it.parameterCount == 0
        } ?: return
        val scrim = animation.declaredFields.firstOrNull { it.name == "scrimLayer" }
            ?.apply { isAccessible = true } ?: return
        val radius = animation.declaredFields.firstOrNull { it.name == "cornerRadius" }
            ?.apply { isAccessible = true }
        // Shell can inline the first apply into startBackAnimation.
        animation.declaredMethods.filter { it.name == "startBackAnimation" }.forEach { deoptimize(it) }
        var last = WeakReference<SurfaceControl>(null)
        hook(apply).intercept { chain ->
            val owner = chain.thisObject!!
            val layer = scrim.get(owner) as? SurfaceControl
            if (layer != null && layer !== last.get()) {
                last = WeakReference(layer)
                if (windows.transforms.isNotEmpty()) runCatching {
                    val closing = owner.field("closingTarget") ?: return@runCatching
                    val info = closing.field("taskInfo") as? RunningTaskInfo ?: return@runCatching
                    if (owner.field("enteringTarget")?.field("taskId") != info.taskId) return@runCatching
                    val frame = backAnimationFrame(windows, info) ?: return@runCatching
                    val bounds = closing.field("windowConfiguration")!!.call("getBounds") as Rect
                    attachBackLayers(owner, layer, frame.sc, bounds)
                    // Shell reapplies these to both moving pages on every frame.
                    // Round the visible client, excluding Flyme's system bar area.
                    val crop = owner.field("cropRect") as Rect
                    if (crop.intersect(frame.crop)) radius?.setFloat(owner, frame.localRadius)
                }.onFailure { Log.w(TAG, "Cannot attach back animation layers", it) }
            }
            chain.proceed()
        }
    }

    private fun backAnimationFrame(windows: Windows, info: RunningTaskInfo): Transform? {
        if (!windows.accepts(info)) return null
        return onMain {
            val task = windows.tasks[info.taskId] ?: return@onMain null
            windows.transforms[info.taskId]?.takeIf {
                task.token == info.tokenHandle && task.mode == Mode.NORMAL &&
                    task.visible && !task.exiting && !task.closing && it.sc === task.leash && it.sc.isValid
            }
        }
    }

    private fun attachBackLayers(animation: Any, scrim: SurfaceControl, parent: SurfaceControl, bounds: Rect) {
        // The activity leashes already inherit the task transform. Shell creates
        // its color layers on the display area, with crops in display coordinates.
        val t = animation.field("transaction") as SurfaceControl.Transaction
        fun attach(layer: SurfaceControl?) {
            if (layer == null || !layer.isValid) return
            t.reparent(layer, parent)
            // The stationary background and scrim inherit the task's rounded crop.
            t.call("setCornerRadius", layer, 0f)
            if (bounds.left != 0 || bounds.top != 0)
                t.setPosition(layer, -bounds.left.toFloat(), -bounds.top.toFloat())
        }
        attach(animation.field("background")?.field("mBackgroundSurface") as? SurfaceControl)
        attach(scrim)
        attach(animation.field("leftLetterboxLayer") as? SurfaceControl)
        attach(animation.field("rightLetterboxLayer") as? SurfaceControl)
    }

    override fun onSystemServerStarting(param: SystemServerStartingParam) {
        loader = param.classLoader
        installServer()
    }

    private fun installServer() {
        val prefs = getRemotePreferences(GROUP)
        installSplitTasks(prefs)
        installTemporaryWindows(prefs)
        installWindowBars(loader, prefs)
        installMiniLifecycle(loader, prefs)
        installFlymeCornerInput(loader, prefs)
        installTaskRemovalBridge(loader, prefs)
        val wm = loader.loadClass("com.android.server.wm.WindowManagerService")
        installTaskState(wm)
        // BackNavigationController cancels a pending outside tap when it takes the
        // gesture. AOSP normally defers only taps *into* a freeform task.
        hook(wm.declaredMethods.first { it.name == "shouldDelayTouchOutside" }).intercept { chain ->
            if (chain.proceed() == true) return@intercept true
            val current = chain.thisObject!!.field("mFocusedInputTarget") ?: return@intercept false
            val touched = chain.getArg(0)!!
            if (current === touched || touched.call("getDisplayId") != 0) return@intercept false
            val task = current.call("getActivityRecord")?.call("getTask") ?: return@intercept false
            task.call("inFreeformWindowingMode") == true &&
                task.call("getDisplayId") == 0 &&
                prefs.getBoolean("enabled", true)
        }
        // Display.getRealMetrics reads maxBounds. Fullscreen children of floating
        // tasks must see their own viewport when sizing controls from that API.
        val activity = loader.loadClass("com.android.server.wm.ActivityRecord")
        // A freeform snapshot cannot cover a fullscreen task. For a warm resume
        // WM otherwise inserts a splash over the already running activity.
        activity.declaredMethods.firstOrNull {
            it.name == "getStartingWindowType" && it.parameterCount == 7 &&
                it.parameterTypes.last().name == "android.window.TaskSnapshot"
        }?.let { startingType ->
            hook(startingType).intercept { chain ->
                val type = chain.proceed()
                val snapshot = chain.getArg(6)
                // newTask, taskSwitch, processRunning, allowTaskSnapshot, activityCreated
                if (type == 2 && snapshot != null &&
                    chain.getArg(0) == false && chain.getArg(1) == true &&
                    chain.getArg(2) == true && chain.getArg(3) == true && chain.getArg(4) == true &&
                    snapshot.call("getWindowingMode") == FREEFORM &&
                    chain.thisObject!!.call("getTask")?.call("getWindowingMode") == 1 &&
                    prefs.getBoolean("enabled", true)
                ) 0 else type
            }
        }
        // Camera compat compares the old activity mode with the new parent mode.
        // A fullscreen child in a freeform task would report a change on every
        // recomputation, including the one requested by camera compat itself.
        activity.declaredMethods.firstOrNull {
            it.name == "notifyCameraCompatPolicyConfigurationChangedIfNeeded" && it.parameterCount == 4
        }?.let { notify ->
            hook(notify).intercept { chain ->
                val parentMode = chain.getArg(3)
                if ((parentMode == FREEFORM || parentMode == 6) && prefs.getBoolean("enabled", true)) {
                    val args = chain.args.toTypedArray()
                    args[3] = chain.thisObject!!.call("getWindowingMode")
                    chain.proceed(args)
                } else chain.proceed()
            }
        }
        hook(activity.getDeclaredMethod("resolveOverrideConfiguration", Configuration::class.java))
            .intercept { chain ->
                val result = chain.proceed()
                val parent = chain.getArg(0)!!.field("windowConfiguration")!!
                val mode = parent.call("getWindowingMode")
                if ((mode == FREEFORM || mode == 6) && prefs.getBoolean("enabled", true)) {
                    val record = chain.thisObject!!
                    val config = record.call("getResolvedOverrideConfiguration") as Configuration
                    val window = config.field("windowConfiguration")!!
                    // Resolve the first client configuration before Shell's task callback.
                    // Delivering freeform followed by fullscreen can relaunch a cold activity.
                    if (
                        mode == FREEFORM &&
                            window.call("getWindowingMode") == 0 &&
                            record.call("getDisplayId") == 0 &&
                            record.call("isActivityTypeStandardOrUndefined") == true
                    )
                        window.call("setWindowingMode", 1)
                    if (window.call("getWindowingMode") == 1) {
                        val bounds = window.call("getBounds") as Rect
                        // A fullscreen child can be clipped to the physical display even
                        // though the freeform task scales its whole logical viewport.
                        // Inherit the task's geometry together when the child fills it.
                        if (mode == FREEFORM && bounds.isEmpty) {
                            window.call("setAppBounds", null)
                            config.screenWidthDp = Configuration.SCREEN_WIDTH_DP_UNDEFINED
                            config.screenHeightDp = Configuration.SCREEN_HEIGHT_DP_UNDEFINED
                            config.orientation = Configuration.ORIENTATION_UNDEFINED
                        }
                        window.call(
                            "setMaxBounds",
                            if (bounds.isEmpty) parent.call("getBounds") else bounds,
                        )
                    }
                }
                result
            }
    }

    private fun installSplitTasks(prefs: SharedPreferences) {
        val taskClass = loader.loadClass("com.android.server.wm.Task")
        val container = loader.loadClass("com.android.server.wm.ConfigurationContainer")

        fun Any.standardLeaf() = call("getDisplayId") == 0 && call("getActivityType") == 1 &&
            call("isLeafTask") == true

        fun Any.inSplitStage(): Boolean {
            val stage = call("getParent")?.call("asTask") ?: return false
            if (stage.call("getWindowingMode") != 6 || stage.field("mCreatedByOrganizer") != true)
                return false
            val root = stage.call("getParent")?.call("asTask") ?: return false
            return root.call("getWindowingMode") == 1 && root.field("mCreatedByOrganizer") == true
        }

        // WCT may apply fullscreen before setAlwaysOnTop(false). In fullscreen
        // isAlwaysOnTop() is already false, but the requested ON survives into split.
        fun clearStaleTop(task: Any) {
            val requested = task.call("getRequestedOverrideConfiguration") as Configuration
            if (requested.field("windowConfiguration")!!.field("mAlwaysOnTop") != 1) return
            if (!task.standardLeaf()) return
            val fullscreen = task.call("getWindowingMode") == 1 && task.call("isRootTask") == true
            if (!fullscreen && !task.inSplitStage()) return
            val updated = Configuration(requested)
            updated.field("windowConfiguration")!!.call("unsetAlwaysOnTop")
            task.call("onRequestedOverrideConfigurationChanged", updated)
        }

        hook(taskClass.getDeclaredMethod("onParentChanged", container, container)).intercept { chain ->
            val result = chain.proceed()
            if (chain.getArg(0) != null && prefs.getBoolean("enabled", true))
                clearStaleTop(chain.thisObject!!)
            result
        }
        hook(taskClass.getDeclaredMethod("setAlwaysOnTop", Boolean::class.javaPrimitiveType))
            .intercept { chain ->
                if (!prefs.getBoolean("enabled", true)) return@intercept chain.proceed()
                val task = chain.thisObject!!
                if (chain.getArg(0) == true) {
                    if (task.standardLeaf() && task.inSplitStage()) null else chain.proceed()
                } else {
                    // Let Task perform its normal z-order update first.
                    val result = chain.proceed()
                    clearStaleTop(task)
                    result
                }
            }

        // After hot reload, repair existing tasks once and leave Recents policy to WM.
        val wm = Class.forName("android.os.ServiceManager").call("checkService", Context.WINDOW_SERVICE)
        if (wm != null && prefs.getBoolean("enabled", true)) synchronized(wm.field("mGlobalLock")!!) {
            wm.field("mRoot")!!.call("forAllLeafTasks", java.util.function.Consumer<Any>(::clearStaleTop), true)
        }
    }

    private fun installTemporaryWindows(prefs: SharedPreferences) {
        // A translucent share trampoline may show several progress dialogs while
        // resolving the destination. They have no panel content to dim yet.
        val displayPolicy = loader.loadClass("com.android.server.wm.DisplayPolicy")
        hook(displayPolicy.declaredMethods.first { it.name == "adjustWindowParamsLw" }).intercept {
            chain ->
            val result = chain.proceed()
            val attrs = chain.getArg(1) as LayoutParams
            if (attrs.flags and LayoutParams.FLAG_DIM_BEHIND == 0) return@intercept result
            val activity = chain.getArg(0)!!.call("getActivityRecord") ?: return@intercept result
            if (activity.call("fillsParent") == true) return@intercept result
            val base =
                activity.call("getTask")?.call("getBaseIntent") as? Intent
                    ?: return@intercept result
            if (
                base.temporaryWindow &&
                    base.shareRequest &&
                    base.component == (activity.field("intent") as Intent).component
            )
                attrs.flags = attrs.flags and LayoutParams.FLAG_DIM_BEHIND.inv()
            result
        }
        val starter = loader.loadClass("com.android.server.wm.ActivityStarter")
        class Panel(val target: Any, val notification: Boolean)
        val separate = ThreadLocal<Panel>()
        fun launchPanel(panel: Panel, launch: () -> Any?): Any? {
            val previous = separate.get()
            separate.set(panel)
            try {
                return launch()
            } finally {
                if (previous == null) separate.remove() else separate.set(previous)
            }
        }
        for (method in starter.declaredMethods) {
            val deliver = method.name == "deliverToCurrentTopIfNeeded"
            if (!deliver && method.name != "computeTargetTask" && method.name != "resolveReusableTask")
                continue
            hook(method).intercept { chain ->
                val panel = separate.get() ?: return@intercept chain.proceed()
                if (chain.thisObject!!.field("mStartActivity") !== panel.target)
                    return@intercept chain.proceed()
                // Even with a new task, singleTop can send the notification to the
                // fullscreen instance. START_SUCCESS continues creating the new page.
                if (!deliver) null else if (panel.notification) 0 else chain.proceed()
            }
        }
        val taskClass = loader.loadClass("com.android.server.wm.Task")
        // Some singleTask activities finish the previous instance from onCreate.
        // Protect only that fullscreen instance until its notification window draws.
        // All three callbacks and startActivityLocked run under the WM lock.
        val starting = IdentityHashMap<Any, Any>()
        val activity = loader.loadClass("com.android.server.wm.ActivityRecord")
        for (method in activity.declaredMethods) when (method.name) {
            "onFirstWindowDrawn", "onRemovedFromDisplay" -> hook(method).intercept { chain ->
                starting.remove(chain.thisObject)
                chain.proceed()
            }
            "finishIfPossible" -> if (method.parameterTypes.first() == Int::class.javaPrimitiveType)
                hook(method).intercept { chain ->
                    if (starting.containsValue(chain.thisObject) && chain.getArg(3) == "app-request" &&
                        chain.getArg(0) == 0 && chain.getArg(1) == null)
                        0 // FINISH_RESULT_CANCELLED
                    else chain.proceed()
                }
        }
        // The destination task is known here. Suppress only Shell's second
        // animation, without changing the link's task selection or back stack.
        hook(taskClass.declaredMethods.first { it.name == "startActivityLocked" }).intercept { chain ->
            val target = chain.getArg(0)!!
            val panel = separate.get()
            if (panel?.notification == true && panel.target === target) {
                val previous = chain.getArg(1)
                if (previous?.call("getWindowingMode") == 1) {
                    val old = previous.call("topRunningActivity")
                    if (old?.field("launchMode") == ActivityInfo.LAUNCH_SINGLE_TASK &&
                        old.field("mUserId") == target.field("mUserId") &&
                        old.field("packageName") == target.field("packageName"))
                        starting[target] = old
                }
            }
            val source = chain.getArg(5) ?: return@intercept chain.proceed()
            val intent = target.field("intent") as Intent
            if (!intent.isAppLink || intent.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0 ||
                source.field("packageName") == target.field("packageName") ||
                chain.thisObject!!.call("getWindowingMode") != FREEFORM ||
                !prefs.getBoolean("enabled", true)) return@intercept chain.proceed()
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            try {
                chain.proceed()
            } finally {
                intent.removeFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            }
        }
        // Only alter the task identity of the isolated launch. ActivityStarter
        // has already decided to create a new task, so normal app cards stay intact.
        hook(taskClass.getDeclaredMethod("setIntent", Intent::class.java, ActivityInfo::class.java))
            .intercept { chain ->
                val intent = chain.getArg(0) as? Intent ?: return@intercept chain.proceed()
                val panel = separate.get() ?: return@intercept chain.proceed()
                val target = panel.target
                if (target.field("intent") !== intent) return@intercept chain.proceed()
                // A child can already cover the transparent entry when Shell
                // first sees the task. Record the entry's own window type here.
                val entry = chain.getArg(1) as ActivityInfo
                val id = when {
                    panel.notification && entry.embeddedDocument -> CONVERSATION_ID
                    intent.shareRequest && target.call("fillsParent") == false -> SHARE_RELAY_ID
                    else -> PANEL_ID
                }
                val identity = Intent(intent).setIdentifier(id)
                val info =
                    ActivityInfo(entry).apply {
                        flags =
                            (flags or ActivityInfo.FLAG_AUTO_REMOVE_FROM_RECENTS) and
                                ActivityInfo.FLAG_RELINQUISH_TASK_IDENTITY.inv()
                        taskAffinity = null
                    }
                chain.proceed(arrayOf(identity, info))
            }
        hook(starter.declaredMethods.first { it.name == "startActivityInner" }).intercept { chain ->
            val target = chain.getArg(0)!!
            val intent = target.field("intent") as Intent
            val launchOptions = chain.getArg(5) as? ActivityOptions
            if (launchOptions?.call("getPendingIntentLaunchFlags") == NEW_NOTIFICATION_TASK &&
                launchOptions.call("getLaunchWindowingMode") == FREEFORM &&
                launchOptions.call("getSourceInfo")?.field("type") == NOTIFICATION_SOURCE &&
                target.field("mLaunchCookie") != null
            ) {
                intent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
                return@intercept launchPanel(Panel(target, notification = true)) { chain.proceed() }
            }
            val origin = chain.getArg(1)
            if (origin != null && origin.field("packageName") == target.field("packageName")) {
                val originTask = origin.call("getTask")
                if (origin.call("fillsParent") == false) {
                    val base = originTask?.call("getBaseIntent") as? Intent
                    // Share relays can forward the launch flags we added to isolate
                    // the panel. Only the first launch should create a task.
                    if (
                        base?.temporaryWindow == true &&
                            (base.shareRequest ||
                                intent.flags and Intent.FLAG_ACTIVITY_MULTIPLE_TASK == 0)
                    ) {
                        intent.removeFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK
                        )
                        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                    }
                } else if (
                    originTask?.call("getWindowingMode") == FREEFORM &&
                        intent.action == Intent.ACTION_MAIN &&
                        intent.hasCategory(Intent.CATEGORY_LAUNCHER) &&
                        chain.getArg(6) == null &&
                        chain.getArg(7) == null &&
                        target.call("isActivityTypeStandardOrUndefined") == true &&
                        target.call("isNoDisplay") != true &&
                        intent.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT == 0 &&
                        prefs.getBoolean("enabled", true)
                ) {
                    // Apps with a trampoline launcher (e.g. WPS PreStartActivity -> HomeRootActivity)
                    // open a second freeform task; inherit the launcher task bounds so the new task
                    // doesn't flash at WM's default portrait size before SystemUI repositions it.
                    val originBounds = originTask.call("getBounds") as? Rect
                    val options = launchOptions ?: ActivityOptions.makeBasic()
                    if (
                        originBounds != null && !originBounds.isEmpty &&
                            (options.launchBounds == null || options.launchBounds!!.isEmpty) &&
                            options.call("getLaunchWindowingMode") == 0 &&
                            options.launchDisplayId <= 0 &&
                            options.call("getLaunchRootTask") == null &&
                            options.call("getLaunchTaskId") == -1
                    ) {
                        intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
                        options.launchBounds = Rect(originBounds)
                        val args = chain.args.toTypedArray()
                        args[5] = options
                        return@intercept chain.proceed(args)
                    }
                }
                return@intercept chain.proceed()
            }
            val share = intent.shareRequest
            val key = if (share) "openShare" else "openLogin"
            if (!prefs.getBoolean(key, false) || !prefs.getBoolean("enabled", true))
                return@intercept chain.proceed()
            val info = target.field("info") as ActivityInfo
            val needsResult = target.field("resultTo") != null
            if (
                origin == null &&
                    (share ||
                        intent.action == Intent.ACTION_MAIN ||
                        target.field("launchedFromUid") == info.applicationInfo.uid)
            )
                return@intercept chain.proceed()
            if (!share && !intent.isLoginRequest(info, needsResult))
                return@intercept chain.proceed()
            // Context.startActivity has no source record. Use the focused page
            // only as a display reference for its own UID, never as resultTo.
            val source =
                origin
                    ?: chain.thisObject!!
                        .field("mRootWindowContainer")!!
                        .call("getTopDisplayFocusedRootTask")
                        ?.call("topRunningActivity")
                        ?.takeIf { it.call("getUid") == target.field("launchedFromUid") }
                    ?: return@intercept chain.proceed()
            if (
                chain.getArg(6) != null ||
                    chain.getArg(7) != null ||
                    source.field("mUserId") != target.field("mUserId") ||
                    source.call("getDisplayId") != 0 ||
                    source.call("getActivityType") != 1 ||
                    source.call("isVisibleRequested") != true &&
                        source.call("getTask")?.call("isVisible") != true ||
                    target.call("isActivityTypeStandardOrUndefined") != true ||
                    target.call("isResolverOrDelegateActivity") == true ||
                    target.call("isNoDisplay") == true ||
                    intent.flags and Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT != 0
            )
                return@intercept chain.proceed()

            val options = launchOptions ?: ActivityOptions.makeBasic()
            if (
                options.call("getLaunchWindowingMode") != 0 ||
                    options.launchDisplayId > 0 ||
                    options.call("getLaunchRootTask") != null ||
                    options.call("getLaunchTaskId") != -1
            )
                return@intercept chain.proceed()
            // Preserve the resolved component, data, extras and URI grants of this launch.
            intent.addFlags(
                Intent.FLAG_ACTIVITY_NO_ANIMATION or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
            // NEW_TASK would cancel resultTo for a result-bearing login or share.
            if (!needsResult)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
            val display = source.call("getDisplayContent")!!
            val screen = display.call("getBounds") as Rect
            val landscape = requestedDirection(info.screenOrientation) == 2
            val context = display.call("getDisplayPolicy")!!.call("getSystemUiContext") as Context
            val ratio = intent.flymeUnResize() || context.packageManager.screenRatio(info.packageName, info)
            val frame = if (prefs.getString("theme", "original") == "flyme") {
                flymeLogical(landscape, screen.width(), screen.height(), ratio, intent.flymeSpecialSize())
            } else
                launchFrame(
                    screen,
                    prefs.getInt("width", 70),
                    prefs.getInt("height", 112),
                    landscape,
                    ratio,
                )
            options.launchBounds = frame
            options.call("setLaunchWindowingMode", FREEFORM)
            val args = chain.args.toTypedArray()
            args[5] = options
            launchPanel(Panel(target, notification = false)) { chain.proceed(args) }
        }
    }

    private fun installTaskRemovalBridge(loader: ClassLoader, prefs: SharedPreferences) {
        runCatching {
            val supervisorCls = loader.loadClass("com.android.server.wm.ActivityTaskSupervisor")
            val taskCls = loader.loadClass("com.android.server.wm.Task")
            fun notifyRemoved(supervisor: Any, task: Any) {
                if (!prefs.getBoolean("enabled", true)) return
                if (task.call("getWindowingMode") != FREEFORM) return
                val id = task.field("mTaskId") as? Int ?: return
                if (id < 0) return
                val service = supervisor.field("mService") ?: return
                val context = service.field("mContext") as? android.content.Context ?: return
                val handler = service.field("mH") as? Handler ?: return
                handler.post {
                    runCatching {
                        context.sendBroadcast(
                            Intent(TASK_REMOVED).apply {
                                setPackage(SYSTEM_UI)
                                addFlags(
                                    Intent.FLAG_RECEIVER_FOREGROUND or
                                        Intent.FLAG_RECEIVER_REGISTERED_ONLY
                                )
                                putExtra("task", id)
                            },
                            "android.permission.STATUS_BAR_SERVICE",
                            android.app.BroadcastOptions.makeBasic()
                                .setShareIdentityEnabled(true)
                                .toBundle(),
                        )
                    }.onFailure { Log.w(TAG, "TASK_REMOVED broadcast failed for $id", it) }
                }
            }
            supervisorCls.declaredMethods.filter {
                it.name == "onRecentTaskRemoved" &&
                    it.parameterCount in 3..4 &&
                    it.parameterTypes[0] == taskCls &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType
            }.forEach { method ->
                hook(method).intercept { chain ->
                    val task = chain.getArg(0)
                    val wasTrimmed = chain.getArg(1) == true
                    val killProcess = chain.getArg(2) == true
                    val result = chain.proceed()
                    if (task != null && (wasTrimmed || killProcess)) {
                        runCatching { notifyRemoved(chain.thisObject!!, task) }
                            .onFailure { Log.w(TAG, "onRecentTaskRemoved bridge failed", it) }
                    }
                    result
                }
            }
            supervisorCls.declaredMethods.filter {
                it.name == "removeTask" &&
                    it.parameterCount == 7 &&
                    it.parameterTypes[0] == taskCls &&
                    it.parameterTypes[1] == Boolean::class.javaPrimitiveType &&
                    it.parameterTypes[2] == Boolean::class.javaPrimitiveType
            }.forEach { method ->
                hook(method).intercept { chain ->
                    val task = chain.getArg(0)
                    val killProcess = chain.getArg(1) == true
                    val removeFromRecents = chain.getArg(2) == true
                    if (task != null && (killProcess || removeFromRecents)) {
                        runCatching { notifyRemoved(chain.thisObject!!, task) }
                            .onFailure { Log.w(TAG, "removeTask bridge failed", it) }
                    }
                    chain.proceed()
                }
            }
        }.onFailure { Log.w(TAG, "installTaskRemovalBridge failed", it) }
    }

    override fun onHotReloading(param: HotReloadingParam): Boolean {
        val state = Bundle()
        detachTaskState()
        detachFlymeCornerInput()
        shell?.let { windows ->
            onMain {
                state.putIntArray("split", windows.split.panes.map { it.id }.toIntArray())
                state.putParcelableArrayList("windows", windows.detach())
            }
        }
        launcher?.let { onMain { it.detach(state) } }
        param.setSavedInstanceState(
            arrayOf(
                if (::loader.isInitialized) loader else null,
                shell?.app ?: launcher?.app,
                state,
            )
        )
        shell = null
        launcher = null

        return true
    }

    override fun onHotReloaded(param: HotReloadedParam) {
        process = param.processName
        val old = param.savedInstanceState as Array<*>
        param.oldHookHandles.forEach { it.unhook() }
        loader = old[0] as? ClassLoader ?: return
        if (param.isSystemServer) installServer()
        else if (process in LAUNCHERS && old[1] != null)
            onMain { installDesktop(old[1] as Application, old[2] as Bundle) }
        else if (process == SYSTEM_UI) {
            val app = old[1] as Application
            val state = old[2] as Bundle
            val saved = state.getParcelableArrayList("windows", Bundle::class.java)
            onMain { install(app, saved, state.getIntArray("split")) }
        }
        Log.i(TAG, "Hot reload complete $process")
    }
}
