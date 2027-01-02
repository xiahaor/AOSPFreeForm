package io.github.freeform

import android.content.*
import android.content.pm.ApplicationInfo
import android.content.res.Configuration
import android.graphics.*
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.*
import android.view.*
import android.view.WindowManager.LayoutParams
import android.view.inputmethod.InputMethodManager
import android.widget.*
import java.text.Collator
import java.util.concurrent.ForkJoinPool
import kotlin.math.*

fun Windows.layout(name: String, width: Int, height: Int, x: Int = 0, y: Int = 0): LayoutParams {
    return LayoutParams(
            width,
            height,
            LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or
                LayoutParams.FLAG_NOT_TOUCH_MODAL or
                LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        )
        .apply {
            gravity = Gravity.TOP or Gravity.LEFT
            this.x = x
            this.y = y
            title = "Freeform-$name"
            fitInsetsTypes = 0
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            call("setTrustedOverlay")
        }
}

private class SidebarColors(val night: Boolean) {
    val glass = if (night) 0xd426272b.toInt() else 0xbaffffff.toInt()
    val surface = if (night) 0xfa26272b.toInt() else 0xf5f5f5f5.toInt()
    val control = if (night) 0x20ffffff else 0x16000000
    val more = if (night) 0x36ffffff else 0x49232225
    val content = if (night) 0xfff1f1f4.toInt() else 0xff282828.toInt()
    val hint = if (night) 0xabffffff.toInt() else 0x77000000
    val handle = if (night) 0xccaeb0b6.toInt() else 0xcc858585.toInt()
}

private class Symbol(ctx: Context, var kind: String, private val tint: Int) : View(ctx) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }

    override fun onDraw(c: Canvas) {
        c.translate(width / 2f, height / 2f)
        val d = resources.displayMetrics.density
        c.scale(d, d)
        pen.color = tint
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 1.8f
        when (kind) {
            "grid" ->
                for (i in -1..1 step 2) for (j in -1..1 step 2) {
                    val x = i * 5f
                    val y = j * 5f
                    c.drawRoundRect(x - 3, y - 3, x + 3, y + 3, 1.5f, 1.5f, pen)
                }
            "right",
            "left" -> {
                if (kind == "left") c.scale(-1f, 1f)
                c.drawLine(-4f, -8f, 4f, 0f, pen)
                c.drawLine(-4f, 8f, 4f, 0f, pen)
            }
            "edit" -> {
                c.drawRoundRect(-7f, -6f, 6f, 7f, 2f, 2f, pen)
                c.drawLine(-1f, 1f, 8f, -8f, pen)
            }
            "done" -> {
                c.drawLine(-8f, 0f, -3f, 5f, pen)
                c.drawLine(-3f, 5f, 8f, -6f, pen)
            }
            "search" -> {
                c.drawCircle(-2f, -2f, 5.7f, pen)
                c.drawLine(2.5f, 2.5f, 8f, 8f, pen)
            }
        }
    }
}

class Sidebar(private val host: Windows) {
    private val ctx = host.app
    private var colors = SidebarColors(ctx.resources.configuration.isNightModeActive)
    private val wm = host.wm
    private val pm = ctx.packageManager
    private val transform = Motion()
    private val expand = Motion()
    private val pull = Motion()
    private var handle: FrameLayout? = null
    private var panel: FrameLayout? = null
    val handleRect = RectF()
    private var line: View? = null
    private var returning = false
    private val railBox = RectF()
    private lateinit var morphLine: View
    private var right = true
    private var position = 45
    private var draft = mutableListOf<String>()
    private var editing = false
    private var gridOpen = false
    private lateinit var rail: LinearLayout
    private lateinit var list: LinearLayout
    private lateinit var drawer: LinearLayout
    private lateinit var more: Symbol
    private lateinit var pencil: Symbol
    private lateinit var grid: GridView
    private lateinit var search: EditText

    private data class App(val info: ApplicationInfo, val label: String) {
        val pkg
            get() = info.packageName
    }

    private var apps = emptyList<App>()
    private var results = emptyList<App>()
    private var drag: View? = null
    private val iconCache =
        object : android.util.LruCache<String, Bitmap>(8 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
        }
    private val railIcons = ArrayDeque<App>()
    private val gridIcons = ArrayDeque<App>()
    private val loading = mutableSetOf<String>()
    private var firstVisible = -1
    private var lastVisible = -1

    private fun dp(n: Int) = host.dp(n)

    private val scale
        get() = host.viewport?.let { it.height() / host.screen.height() } ?: 1f

    private fun MotionEvent.logicalX() = (rawX - (host.viewport?.left ?: 0f)) / scale

    private fun MotionEvent.logicalY() = (rawY - (host.viewport?.top ?: 0f)) / scale

    private fun shape(color: Int, r: Int) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(r).toFloat()
        }

    private fun glass(view: View) {
        val root = view.call("getViewRootImpl")!!
        val blur = root.call("createBackgroundBlurDrawable") as Drawable
        blur.call("setBlurRadius", blurRadius(view.alpha))
        blur.call("setCornerRadius", dp(20).toFloat())
        blur.call("setColor", if (wm.isCrossWindowBlurEnabled) colors.glass else colors.surface)
        view.background = blur
    }

    // Cross-window blur is composited separately. Reduce its radius faster
    // than opacity so even the last faint frame has a sharp background.
    private fun blurRadius(alpha: Float) = (dp(42) * alpha * alpha).roundToInt()

    private fun View.fadeTo(value: Float) {
        alpha = value.coerceIn(0f, 1f)
        if (background !is GradientDrawable) background?.call("setBlurRadius", blurRadius(alpha))
    }

    private fun drawerProgress(value: Float) {
        drawer.fadeTo(value)
        drawer.scaleX = .82f + .18f * drawer.alpha
        drawer.scaleY = .94f + .06f * drawer.alpha
    }

    private val travel
        get() = host.screen.height() - dp(62)

    private val lineCenter
        get() = travel * position / 100 + dp(62) / 2f

    private fun place() {
        val x = if (right) host.screen.width() - dp(30) else 0
        val y = (lineCenter - dp(105) / 2f).roundToInt().coerceIn(0, host.screen.height() - dp(105))
        handleRect.set(x.toFloat(), y.toFloat(), x + dp(30).toFloat(), y + dp(105).toFloat())
    }

    private fun positionHandle(lp: LayoutParams) {
        val area = host.viewport
        lp.width = (handleRect.width() * scale).roundToInt()
        lp.height = (handleRect.height() * scale).roundToInt()
        lp.x =
            if (right) (area?.right?.roundToInt() ?: host.screen.width()) - lp.width
            else area?.left?.roundToInt() ?: 0
        lp.y = ((area?.top ?: 0f) + handleRect.top * scale).roundToInt()
    }

    fun resizeHandle() {
        val bar = handle ?: return
        val lp = bar.layoutParams as LayoutParams
        positionHandle(lp)
        val content = bar.getChildAt(0)
        content.scaleX = scale
        content.scaleY = scale
        wm.updateViewLayout(bar, lp)
        bar.systemGestureExclusionRects = listOf(Rect(0, 0, lp.width, lp.height))
    }

    private fun align(stroke: View) {
        val half = stroke.layoutParams.height / 2f
        stroke.translationY =
            lineCenter.coerceIn(half, host.screen.height() - half) - handleRect.centerY()
    }

    fun ensure() {
        if (handle == null && host.config.sidebar && !host.config.flyme && host.active()) refresh()
    }

    private fun updateColors(config: Configuration) {
        if (colors.night == config.isNightModeActive) return
        colors = SidebarColors(config.isNightModeActive)
        iconCache.evictAll()
        (line?.background as? GradientDrawable)?.setColor(colors.handle)
    }

    fun refresh() {
        hide()
        val cfg = host.config
        if (!host.active() || !cfg.sidebar || cfg.flyme) return
        updateColors(ctx.resources.configuration)
        val wide = host.wideScreen
        right = host.dockRight
        position = if (wide) cfg.widePosition else cfg.position
        place()
        // The configuration broadcast can precede the SystemUI resource update.
        val bar =
            object : FrameLayout(ctx) {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    super.onConfigurationChanged(newConfig)
                    updateColors(newConfig)
                }
            }
        val stroke = View(ctx)
        val fill = shape(colors.handle, 2)
        stroke.background = fill
        // WMS computes back-gesture exclusion before the one-handed transform.
        // Place just the handle in display space so its input and exclusion
        // share one rectangle. The drawer stays in the scaled display area.
        val viewport = host.viewport
        val content =
            if (viewport == null) bar
            else
                FrameLayout(ctx).apply {
                    pivotX = 0f
                    pivotY = 0f
                    scaleX = this@Sidebar.scale
                    scaleY = this@Sidebar.scale
                    bar.addView(this, dp(30), dp(105))
                }
        content.addView(
            stroke,
            FrameLayout.LayoutParams(dp(3), dp(62), Gravity.CENTER_VERTICAL or Gravity.LEFT),
        )
        line = stroke
        align(stroke)
        stroke.translationX = dp(if (right) 22 else 5).toFloat()
        val lp = host.layout("Sidebar", dp(30), dp(105))
        lp.type = NAVIGATION_PANEL
        positionHandle(lp)
        var x = 0f
        var y = 0f
        var moved = false
        var opened = false
        fun morph(wide: Boolean) {
            val fromW = stroke.layoutParams.width.toFloat()
            val fromH = stroke.layoutParams.height * stroke.scaleY
            val fromX = stroke.translationX
            val fromA = stroke.alpha
            val toW = if (wide) 28.31f * host.density else dp(3).toFloat()
            val toH = if (wide) 72.59f * host.density else dp(62).toFloat()
            val toX =
                if (wide) (handleRect.width() - toW) / 2 else dp(if (right) 22 else 5).toFloat()
            stroke.scaleY = 1f
            pull.play(320) { s, end ->
                val f = if (end) 1f else spring(s, .9f, if (wide) .2f else .3f)
                val w = mix(fromW, toW, f)
                stroke.translationX = mix(fromX, toX, f)
                stroke.layoutParams =
                    stroke.layoutParams.apply {
                        width = w.roundToInt()
                        height = mix(fromH, toH, f).roundToInt()
                    }
                align(stroke)
                fill.cornerRadius = min(w / 2, dp(12).toFloat())
                stroke.alpha = mix(fromA, if (wide) .45f else 1f, f)
            }
        }
        val hold = Runnable {
            moved = true
            morph(true)
            bar.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        bar.contentDescription = "侧边栏"
        bar.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (panel != null) return@setOnTouchListener false
                    x = e.logicalX()
                    y = e.logicalY()
                    moved = false
                    opened = false
                    pull.stop()
                    stroke.layoutParams =
                        stroke.layoutParams.apply {
                            width = dp(3)
                            height = dp(62)
                        }
                    align(stroke)
                    fill.cornerRadius = dp(3) / 2f
                    stroke.scaleY = 1f
                    stroke.alpha = 1f
                    stroke.translationX = dp(if (right) 22 else 5).toFloat()
                    bar.postDelayed(hold, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val px = e.logicalX()
                    val py = e.logicalY()
                    val dx = (px - x) * (if (right) -1 else 1)
                    if (moved) {
                        right = px >= host.screen.centerX()
                        position = ((py - dp(62) / 2f) * 100 / travel).roundToInt().coerceIn(0, 100)
                        place()
                        align(stroke)
                        positionHandle(lp)
                        wm.updateViewLayout(bar, lp)
                    } else if (!opened) {
                        if (hypot(dx, py - y) > ViewConfiguration.get(ctx).scaledTouchSlop)
                            bar.removeCallbacks(hold)
                        val f = (dx / dp(26)).coerceIn(0f, 1f)
                        stroke.translationX =
                            dp(if (right) 22 else 5) + dp(8) * f * (if (right) -1 else 1)
                        stroke.scaleY = 1 + .036f * f
                        if (f >= 1 && dx > abs(py - y)) {
                            opened = true
                            show()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL,
                MotionEvent.ACTION_UP -> {
                    bar.removeCallbacks(hold)
                    if (moved)
                        host.saveDock(
                            if (wide) host.config.copy(wideRight = right, widePosition = position)
                            else host.config.copy(right = right, position = position)
                        )
                    if (!opened) morph(false)
                }
            }
            true
        }
        wm.addView(bar, lp)
        bar.systemGestureExclusionRects = listOf(Rect(0, 0, lp.width, lp.height))
        handle = bar
    }

    private val railWidth
        get() = dp(68)

    private val railHeight
        get() = min(dp(479), host.safe.height())

    private val railX
        get() = if (right) host.screen.width() - dp(11) - railWidth else dp(11)

    private val railY
        get() = handleRect.top.toInt().coerceIn(host.safe.top, host.safe.bottom - railHeight)

    private val drawerWidth
        get() = min(dp(268), host.screen.width() - railWidth - dp(33))

    private fun transform(open: Boolean) {
        val stroke = line ?: return
        val width = dp(3).toFloat()
        val height = dp(62) * if (open) stroke.scaleY else 1f
        val x =
            handleRect.left + if (open) stroke.translationX else dp(if (right) 22 else 5).toFloat()
        val y = lineCenter - height / 2
        val handleBox = RectF(x, y, x + width, y + height)
        val from = if (open) handleBox else RectF(railBox).apply { offsetTo(left, rail.y) }
        val to =
            if (open)
                RectF(
                    railX.toFloat(),
                    railY.toFloat(),
                    (railX + railWidth).toFloat(),
                    (railY + railHeight).toFloat(),
                )
            else handleBox
        val start = rail.alpha
        val drawerStart = drawer.alpha
        val fill = morphLine.background as GradientDrawable
        stroke.alpha = 0f
        transform.play(if (open) 635 else 313, { if (!open) removePanel() }) { s, done ->
            val p = if (done) 1f else spring(s, .9f, .30f)
            val size = if (done) 1f else spring(s, .9f, if (open) .35f else .25f)
            // Anchor the outside edge. Both the handle and the icons occupy the same
            // animated rectangle, including when an opening is reversed mid-frame.
            val w = mix(from.width(), to.width(), size)
            val h = mix(from.height(), to.height(), size)
            val left = if (right) mix(from.right, to.right, p) - w else mix(from.left, to.left, p)
            val top = mix(from.top, to.top, p)
            railBox.set(left, top, left + w, top + h)
            rail.x = if (right) railBox.right - railWidth else left
            rail.y = top
            rail.scaleX = w / railWidth
            rail.scaleY = h / railHeight
            val a = if (done) 1f else spring(s, .9f, .20f).coerceIn(0f, 1f)
            rail.fadeTo(mix(start, if (open) 1f else 0f, a))
            morphLine.x = left
            morphLine.y = top
            morphLine.alpha = 1 - rail.alpha
            morphLine.layoutParams =
                morphLine.layoutParams.apply {
                    this.width = w.roundToInt()
                    this.height = h.roundToInt()
                }
            fill.cornerRadius = min(w / 2, dp(20).toFloat())
            if (!open && drawerStart > 0f) drawerProgress(drawerStart * (1 - a))
        }
    }

    private fun show() {
        if (panel != null || !host.active()) return
        updateColors(ctx.resources.configuration)
        val root = FrameLayout(ctx)
        panel = root
        returning = false
        draft = host.config.apps.toMutableList()
        editing = false
        gridOpen = false
        rail =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                pivotX = if (this@Sidebar.right) railWidth.toFloat() else 0f
                pivotY = 0f
                setPadding(0, dp(6), 0, dp(10))
                alpha = 0f
                background = shape(colors.surface, 20)
                clipToOutline = true
            }
        list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val scroller =
            ScrollView(ctx).apply {
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(18))
                addView(list, FrameLayout.LayoutParams(-1, -2))
            }
        rail.addView(scroller, LinearLayout.LayoutParams(-1, 0, 1f))
        more =
            Symbol(ctx, "grid", Color.WHITE).apply {
                contentDescription = "全部应用"
                background = shape(colors.more, 13)
                setOnClickListener { toggleGrid(!gridOpen) }
            }
        rail.addView(more, dp(45), dp(45))
        buildList()
        drawer = buildDrawer()
        morphLine = View(ctx).apply { background = shape(colors.handle, 2) }
        root.addView(morphLine, dp(3), dp(62))
        root.addView(rail, railWidth, railHeight)
        root.addView(drawer, drawerWidth, railHeight)
        drawer.x =
            if (right) (railX - dp(7) - drawerWidth).toFloat()
            else (railX + railWidth + dp(7)).toFloat()
        drawer.y = railY.toFloat()
        root.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_DOWN) dismiss()
            true
        }
        root.setOnApplyWindowInsetsListener { _, insets ->
            val ime = insets.getInsets(WindowInsets.Type.ime()).bottom
            val y = min(railY, host.screen.height() - ime - railHeight - dp(8))
            drawer.y = max(host.safe.top, y).toFloat()
            if (!returning && gridOpen) rail.y = drawer.y
            insets
        }
        val lp = host.layout("Apps", -1, -1)
        lp.softInputMode = LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        wm.addView(root, lp)
        // The unscaled handle sits above the scaled application overlays.
        if (host.viewport != null) handle?.visibility = View.INVISIBLE
        root.post {
            if (root !== panel) return@post
            glass(rail)
            glass(drawer)
        }
        transform(true)
    }

    private fun buildList() {
        list.removeAllViews()
        railIcons.clear()
        for (pkg in draft) {
            val info =
                try {
                    pm.getApplicationInfo(pkg, 0)
                } catch (_: android.content.pm.PackageManager.NameNotFoundException) {
                    continue
                }
            val app = App(info, info.loadLabel(pm).toString())
            val cell = AppCell(false)
            cell.bind(app)
            list.addView(cell, -1, dp(if (host.config.names) 72 else 57))
            if (iconCache.get(pkg) == null) railIcons.addLast(app)
        }
        loadIcons()
    }

    private fun buildDrawer(): LinearLayout {
        val column =
            LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                visibility = View.INVISIBLE
                alpha = 0f
                isClickable = true
                setPadding(dp(10), dp(18), dp(10), 0)
            }
        val top = LinearLayout(ctx).apply { setPadding(dp(8), 0, dp(8), 0) }
        val field =
            LinearLayout(ctx).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = shape(colors.control, 22)
                setPadding(dp(7), 0, dp(6), 0)
            }
        field.addView(Symbol(ctx, "search", colors.content), dp(34), dp(42))
        search =
            EditText(ctx).apply {
                background = null
                hint = "搜索应用"
                textSize = 14f
                setTextColor(colors.content)
                setHintTextColor(colors.hint)
                setSingleLine()
                setPadding(0, 0, 0, 0)
                setOnTouchListener { _, e ->
                    if (e.actionMasked == MotionEvent.ACTION_DOWN) {
                        val root = panel!!
                        val lp = root.layoutParams as LayoutParams
                        lp.flags = lp.flags and LayoutParams.FLAG_NOT_FOCUSABLE.inv()
                        wm.updateViewLayout(root, lp)
                        requestFocus()
                        postDelayed(
                            {
                                ctx.getSystemService(InputMethodManager::class.java)
                                    .showSoftInput(this, 0)
                            },
                            110,
                        )
                    }
                    false
                }
                addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(
                            s: CharSequence?,
                            start: Int,
                            count: Int,
                            after: Int,
                        ) {}

                        override fun onTextChanged(
                            s: CharSequence?,
                            start: Int,
                            before: Int,
                            count: Int,
                        ) {}

                        override fun afterTextChanged(s: Editable?) {
                            filter()
                        }
                    }
                )
            }
        field.addView(search, -1, -1)
        top.addView(field, LinearLayout.LayoutParams(0, -1, 1f))
        pencil =
            Symbol(ctx, "edit", colors.content).apply {
                background = shape(colors.control, 22)
                contentDescription = "编辑"
                setOnClickListener {
                    editing = !editing
                    kind = if (editing) "done" else "edit"
                    contentDescription = if (editing) "完成" else "编辑"
                    if (!editing) host.saveDock(host.config.copy(apps = draft.toList()))
                    invalidate()
                    buildList()
                    (grid.adapter as BaseAdapter).notifyDataSetChanged()
                }
            }
        top.addView(pencil, LinearLayout.LayoutParams(dp(42), dp(42)).apply { leftMargin = dp(10) })
        column.addView(top, -1, dp(42))
        column.addView(
            TextView(ctx).apply {
                text = "全部小窗应用"
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), 0, 0, 0)
                setTextColor(colors.content)
            },
            -1,
            dp(36),
        )
        grid =
            GridView(ctx).apply {
                numColumns = 3
                isVerticalScrollBarEnabled = false
                isVerticalFadingEdgeEnabled = true
                setFadingEdgeLength(dp(20))
                adapter =
                    object : BaseAdapter() {
                        override fun getCount() = results.size

                        override fun getItem(i: Int) = results[i]

                        override fun getItemId(i: Int) = i.toLong()

                        override fun getView(i: Int, v: View?, parent: ViewGroup) =
                            (v as? AppCell ?: AppCell(true)).apply { bind(results[i]) }
                    }
                setOnScrollListener(
                    object : AbsListView.OnScrollListener {
                        override fun onScrollStateChanged(view: AbsListView, state: Int) {}

                        override fun onScroll(
                            view: AbsListView,
                            first: Int,
                            count: Int,
                            total: Int,
                        ) {
                            if (count > 0) prioritize(first, first + count - 1)
                        }
                    }
                )
            }
        column.addView(grid, -1, -1)
        return column
    }

    // Replace stale work after a fling. Visible cells precede four rows on either side.
    private fun prioritize(first: Int, last: Int) {
        if (first == firstVisible && last == lastVisible) return
        val down = first >= firstVisible
        firstVisible = first
        lastVisible = last
        gridIcons.clear()
        fun add(i: Int) {
            val app = results.getOrNull(i) ?: return
            if (app.pkg !in loading && iconCache.get(app.pkg) == null) gridIcons.addLast(app)
        }
        for (i in first..last) add(i)
        for (offset in 1..12) {
            add(if (down) last + offset else first - offset)
            add(if (down) first - offset else last + offset)
        }
        loadIcons()
    }

    private fun loadIcons() {
        while (loading.size < 2) {
            val app = gridIcons.removeFirstOrNull() ?: railIcons.removeFirstOrNull() ?: return
            val pkg = app.pkg
            if (iconCache.get(pkg) != null || !loading.add(pkg)) continue
            val size = dp(47)
            ForkJoinPool.commonPool().execute {
                val drawable = app.info.loadIcon(pm).launcherIcon()
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                drawable.setBounds(0, 0, size, size)
                drawable.draw(Canvas(bitmap))
                bitmap.prepareToDraw()
                host.main.post {
                    loading.remove(pkg)
                    iconCache.put(pkg, bitmap)
                    if (panel != null) {
                        grid.showIcon(pkg, bitmap)
                        list.showIcon(pkg, bitmap)
                        loadIcons()
                    }
                }
            }
        }
    }

    private fun ViewGroup.showIcon(pkg: String, bitmap: Bitmap) {
        for (i in 0 until childCount) {
            val cell = getChildAt(i) as AppCell
            if (cell.pkg == pkg) {
                cell.showIcon(bitmap)
                return
            }
        }
    }

    private fun filter() {
        val q = search.text.toString()
        results =
            if (q.isEmpty()) apps
            else
                apps.filter {
                    it.pkg.contains(q, true) || it.label.contains(q, true)
                }
        firstVisible = -1
        gridIcons.clear()
        (grid.adapter as BaseAdapter).notifyDataSetChanged()
    }

    private fun toggleGrid(open: Boolean) {
        gridOpen = open
        if (open) {
            val owner = panel
            if (apps.isEmpty())
                host.catalog.load { entries ->
                    if (owner === panel) {
                        apps = entries.map { App(it.info.activityInfo.applicationInfo, it.label) }
                        filter()
                    }
                }
            else filter()
            drawer.visibility = View.VISIBLE
        } else {
            search.clearFocus()
            ctx.getSystemService(InputMethodManager::class.java)
                .hideSoftInputFromWindow(search.windowToken, 0)
            rail.y = railY.toFloat()
        }
        more.kind = if (!open) "grid" else if (right) "right" else "left"
        more.invalidate()
        drawer.pivotX = if (right) drawerWidth.toFloat() else 0f
        val a = drawer.alpha
        expand.play(360, { if (!open) drawer.visibility = View.INVISIBLE }) { s, end ->
            val f = if (end) 1f else spring(s, .95f, .31f)
            drawerProgress(mix(a, if (open) 1f else 0f, f))
        }
    }

    private inner class AppCell(secondary: Boolean) : LinearLayout(ctx) {
        var pkg = ""
            private set

        private val size = dp(if (secondary) 47 else 45)
        private val icon = ImageView(ctx)
        private val label =
            TextView(ctx).apply {
                textSize = 11f
                setSingleLine()
                setPadding(dp(3), 0, dp(3), 0)
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
                setTextColor(colors.content)
            }
        private val badge =
            TextView(ctx).apply {
                textSize = 15f
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
            }

        fun showIcon(bitmap: Bitmap?) {
            icon.setImageBitmap(bitmap)
        }

        fun bind(app: App) {
            if (pkg != app.pkg) {
                pkg = app.pkg
                contentDescription = app.label
                label.text = app.label
                showIcon(iconCache.get(pkg))
            } else if (icon.drawable == null) {
                iconCache.get(pkg)?.let(::showIcon)
            }
            badge.visibility = if (editing) VISIBLE else GONE
            if (editing) {
                val added = pkg in draft
                badge.text = if (added) "−" else "+"
                badge.background = shape(if (added) 0xfffa5256.toInt() else 0xff397bf7.toInt(), 10)
            }
        }

        private fun rect(): RectF {
            val xy = IntArray(2)
            icon.getLocationOnScreen(xy)
            return RectF(
                xy[0].toFloat(),
                xy[1].toFloat(),
                xy[0] + size.toFloat(),
                xy[1] + size.toFloat(),
            )
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP
            if (secondary) layoutParams = AbsListView.LayoutParams(-1, dp(82))
            val stack = FrameLayout(ctx)
            stack.addView(icon, FrameLayout.LayoutParams(size, size, Gravity.CENTER))
            stack.addView(
                badge,
                FrameLayout.LayoutParams(dp(18), dp(18), Gravity.RIGHT or Gravity.TOP),
            )
            addView(stack, dp(58), dp(57))
            if (secondary || host.config.names) addView(label, -1, dp(15))
            setOnClickListener {
                if (editing) {
                    if (!draft.remove(pkg)) draft.add(pkg)
                    buildList()
                    (grid.adapter as BaseAdapter).notifyDataSetChanged()
                } else {
                    val src = rect()
                    dismiss()
                    host.launch(pkg, src)
                }
            }
            setOnLongClickListener {
                if (editing) return@setOnLongClickListener false
                parent.requestDisallowInterceptTouchEvent(true)
                val card =
                    LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = shape(colors.surface, 18)
                        gravity = Gravity.CENTER
                        elevation = dp(10).toFloat()
                        addView(
                            ImageView(ctx).apply {
                                setImageDrawable(icon.drawable?.constantState?.newDrawable())
                            },
                            dp(36),
                            dp(36),
                        )
                        addView(
                            TextView(ctx).apply {
                                text = "小窗"
                                textSize = 13f
                                setTextColor(colors.content)
                                gravity = Gravity.CENTER
                            },
                            -1,
                            dp(28),
                        )
                    }
                val src = rect()
                card.x = src.centerX() - dp(48)
                card.y = src.centerY() - dp(65)
                panel!!.addView(card, dp(96), dp(130))
                drag = card
                val start = drawer.alpha
                expand.play(150) { s, end ->
                    val f = if (end) 1f else sine(s / .15f)
                    rail.fadeTo(mix(1f, .25f, f))
                    drawerProgress(start * (1 - f))
                }
                true
            }
            setOnTouchListener { _, e ->
                val card = drag ?: return@setOnTouchListener false
                val x = e.logicalX()
                val y = e.logicalY()
                card.x = x - dp(48)
                card.y = y - dp(65)
                if (
                    e.actionMasked == MotionEvent.ACTION_UP ||
                        e.actionMasked == MotionEvent.ACTION_CANCEL
                ) {
                    val src = RectF(card.x, card.y, card.x + dp(96), card.y + dp(130))
                    if (e.actionMasked == MotionEvent.ACTION_UP) host.launch(pkg, src, PointF(x, y))
                    host.main.post { removePanel() }
                }
                true
            }
        }
    }

    fun dismiss() {
        if (panel == null || returning) return
        returning = true
        expand.stop()
        transform(false)
    }

    private fun removePanel() {
        val root = panel ?: return
        transform.stop()
        expand.stop()
        panel = null
        drag = null
        line?.apply {
            translationX = dp(if (this@Sidebar.right) 22 else 5).toFloat()
            scaleY = 1f
            alpha = 1f
        }
        handle?.visibility = View.VISIBLE
        wm.removeViewImmediate(root)
        root.removeAllViews()
        list.removeAllViews()
        grid.adapter = null
        results = emptyList()
        apps = emptyList()
        railIcons.clear()
        gridIcons.clear()
        firstVisible = -1
    }

    fun hide() {
        transform.stop()
        expand.stop()
        pull.stop()
        removePanel()
        handle?.let { wm.removeViewImmediate(it) }
        handle = null
        line = null
        handleRect.setEmpty()
    }
}
