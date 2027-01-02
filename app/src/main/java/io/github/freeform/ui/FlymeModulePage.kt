package io.github.freeform.ui

import android.graphics.Color as AndroidColor
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.*
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.background
import androidx.compose.ui.res.colorResource
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.platform.ComposeView
import androidx.activity.findViewTreeOnBackPressedDispatcherOwner
import io.github.freeform.Config
import io.github.freeform.DEFAULT_CORNER_RADIUS_DP
import io.github.freeform.animationSpeedRange
import io.github.freeform.cornerRadiusDpRange
import io.github.freeform.flymeSizeRange
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import io.github.freeform.R

/** Theme-scoped module settings using Flyme's flat sections and controls. */
@Composable
fun FlymeModulePage(config: Config, edit: (Config) -> Unit) {
    val menu = rememberFlymeMenu(config.flymeApps)
    var tutorial by remember { mutableIntStateOf(-1) }
    var page by remember { mutableIntStateOf(0) }
    val night = isSystemInDarkTheme()
    var choosingTheme by remember { mutableStateOf(false) }
    if (choosingTheme) FlymeChoiceDialog(
        title = "小窗主题",
        items = listOf("Flyme", "HyperOS"),
        selectedIndex = 0,
        dismiss = { choosingTheme = false },
        onSelect = { edit(config.copy(theme = "original")) },
    )
    val current by rememberUpdatedState(config)
    val update by rememberUpdatedState(edit)
    BackHandler(page != 0) { page = 0 }
    // SystemUITools mz_activity_to_next_{open,close}, including the background parallax.
    AnimatedContent(page, transitionSpec = {
        val dim = CubicBezierEasing(.42f, 0f, .58f, 1f)
        if (targetState != 0) {
            val open = CubicBezierEasing(.2f, .8f, .4f, 1f)
            slideInHorizontally(tween(350, easing = open)) { it } togetherWith
                (slideOutHorizontally(tween(350, easing = open)) { -it / 4 } + fadeOut(tween(218, easing = dim), .9f))
        } else {
            val close = CubicBezierEasing(.2f, .8f, .65f, 1f)
            ((slideInHorizontally(tween(350, easing = close)) { -it / 4 } + fadeIn(tween(300, easing = dim), .96f)) togetherWith
                slideOutHorizontally(tween(350, easing = close)) { it }).apply { targetContentZIndex = -1f }
        }
    }, label = "Flyme settings") { screen ->
        when (screen) {
            1 -> FlymeMenuPage(menu.value, config, edit) { page = 0 }
            2 -> FlymeScenes(config, edit) { page = 0 }
            3 -> FlymeTutorialPage(tutorial) { page = 0 }
            else -> key(night) {
                AndroidView(modifier = Modifier.fillMaxSize().background(colorResource(R.color.fd_sys_color_surface_default)).systemBarsPadding(), factory = { ctx ->
                    val density = ctx.resources.displayMetrics.density
                    fun dp(n: Int) = (n * density).toInt()
                    val foreground = ctx.getColor(R.color.fd_sys_color_on_surface_default)
                    val surface = ctx.getColor(R.color.fd_sys_color_surface_default)
                    fun text(value: String, size: Float = 16f) = TextView(ctx).apply {
                        text = value
                        textSize = size
                        setTextColor(foreground)
                        gravity = Gravity.CENTER_VERTICAL
                    }
                    val root = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        setBackgroundColor(surface)
                    }
                    val toolbar = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
                    toolbar.addView(ImageView(ctx).apply {
                        setImageResource(R.drawable.mz_titlebar_ic_back_state_drawable)
                        scaleType = ImageView.ScaleType.CENTER
                        contentDescription = "返回"
                        setOnClickListener { findViewTreeOnBackPressedDispatcherOwner()!!.onBackPressedDispatcher.onBackPressed() }
                    }, dp(52), -1)
                    toolbar.addView(text("应用小窗", 20f).apply {
                        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        setPadding(dp(6), 0, 0, 0)
                    }, -1, -1)
                    root.addView(toolbar, -1, dp(64))
                    val scroll = ScrollView(ctx)
                    val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), 0, dp(16), dp(16)) }
                    scroll.addView(body)
                    root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
                    var group: LinearLayout? = null
                    fun section(title: String) {
                        group = null
                        body.addView(text(title, 13f).apply { setTextColor(0xff999999.toInt()); setPadding(dp(12), dp(18), 0, dp(8)) }, -1, dp(48))
                    }
                    val cardColor = ctx.getColor(R.color.fd_sys_color_surface_container_lowest_default)
                    val gray = ctx.getColor(R.color.fd_sys_color_on_surface_variant_default)
                    fun card() = group ?: LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        background = GradientDrawable().apply { setColor(cardColor); cornerRadius = dp(16).toFloat() }
                        clipToOutline = true
                        body.addView(this, -1, -2)
                        group = this
                    }
                    fun row(title: String, summary: String, control: View, click: () -> Unit) {
                        val line = LinearLayout(ctx).apply {
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(16), 0, dp(16), 0)
                            setBackgroundColor(cardColor)
                            setOnClickListener { click() }
                        }
                        val labels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                        labels.addView(text(title, 17f).apply { typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) })
                        if (summary.isNotEmpty()) labels.addView(text(summary, 14f).apply { setTextColor(gray) })
                        line.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
                        line.addView(control)
                        card().addView(line, -1, dp(if (summary.isEmpty()) 60 else 76))
                    }
                    fun action(title: String, summary: String = "", click: () -> Unit) {
                        row(title, summary, ImageView(ctx).apply { setImageResource(R.drawable.mz_arrow_next_right) }, click)
                    }
                    fun toggle(title: String, summary: String, checked: Boolean, change: (Boolean) -> Unit) {
                        val switch = FlymeSwitch(ctx, night).apply {
                            isChecked = checked
                            contentDescription = title
                            setOnCheckedChangeListener { _, value -> change(value) }
                        }
                        row(title, summary, switch) { switch.toggle() }
                    }
                    body.addView(ComposeView(ctx).apply { setContent { FlymeDemo(night) { tutorial = it; page = 3 } } })
                    toggle("手势呼出", "通过手势用小窗打开应用", current.flymeCorners) { update(current.copy(flymeCorners = it)) }
                    action("菜单管理", "自定义呼出菜单中的应用") { page = 1 }
                    action("轻量打开", "管理使用小窗打开的场景") { page = 2 }
                    toggle("双击退出轻量小窗", "双击轻量小窗以外的区域关闭小窗", current.flymeDoubleTapOutside) { update(current.copy(flymeDoubleTapOutside = it)) }
                    section("小窗设置")
                    toggle("启用小窗", "", current.enabled) { update(current.copy(enabled = it)) }
                    toggle("允许显示多层轮盘", "外圈最多显示 5 项和更多，内圈显示第 6 至 9 项", current.flymeMultiRing) { update(current.copy(flymeMultiRing = it)) }
                    toggle("轮盘独立振动", "系统触摸振动关闭时仍生效", current.flymeWheelHaptics) { update(current.copy(flymeWheelHaptics = it)) }
                    toggle("松手未选择时关闭轮盘", "未选中应用或更多应用入口时收起", current.flymeWheelDismissOnRelease) { update(current.copy(flymeWheelDismissOnRelease = it)) }
                    toggle("全屏直接呼出轮盘", "全屏播放等沉浸场景下无需再次滑动确认", current.flymeFullscreenDirect) { update(current.copy(flymeFullscreenDirect = it)) }
                    section("窗口")
                    toggle("横屏右侧小窗", "关闭后，横屏小窗和“更多应用”固定在左侧", current.flymeRightWindow) { update(current.copy(flymeRightWindow = it)) }
                    toggle("关闭小窗时结束任务", "关闭后从最近任务移除", current.flymeRemoveOnClose) { update(current.copy(flymeRemoveOnClose = it)) }
                    section("显示大小")
                    fun slider(title: String, range: IntRange, value: Int, unit: String = "%", save: (Int) -> Unit): LinearLayout {
                        val panel = LinearLayout(ctx).apply {
                            orientation = LinearLayout.VERTICAL
                            setPadding(dp(16), dp(14), dp(16), dp(4))
                        }
                        val label = text("", 13f).apply { setTextColor(gray) }
                        panel.addView(label)
                        panel.addView(FlymeSizeSlider(ctx, title, range, value, label, save, unit), -1, dp(48))
                        card().addView(panel)
                        return panel
                    }
                    val displayRadiusPx = ctx.getSystemService(android.view.WindowManager::class.java)
                        ?.currentWindowMetrics?.windowInsets?.let { insets ->
                            maxOf(
                                insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
                                insets.getRoundedCorner(android.view.RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
                                insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                                insets.getRoundedCorner(android.view.RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
                            )
                        } ?: 0
                    val displayRadiusDp = kotlin.math.round(displayRadiusPx / density).toInt()
                    val autoSummary = if (displayRadiusPx > 0) {
                        "当前动态读取：屏幕圆角 ${displayRadiusDp}dp"
                    } else {
                        "当前动态读取：直角屏幕，默认 ${DEFAULT_CORNER_RADIUS_DP}dp"
                    }
                    val defaultCustomDp = if (displayRadiusPx > 0) {
                        kotlin.math.round(displayRadiusPx * 0.7f / density).toInt().coerceIn(cornerRadiusDpRange)
                    } else {
                        DEFAULT_CORNER_RADIUS_DP
                    }
                    slider("小窗大小", flymeSizeRange, current.flymeSize) { update(current.copy(flymeSize = it)) }
                    slider("窗内显示大小", 70..140, current.density) { update(current.copy(density = it)) }
                    slider("缩放动画速度", animationSpeedRange, current.animationSpeed) { update(current.copy(animationSpeed = it)) }
                    toggle("跟随屏幕圆角", autoSummary, current.cornerAuto) { checked ->
                        val nextDp = if (!checked && current.cornerRadiusDp < 0) defaultCustomDp else current.cornerRadiusDp
                        update(current.copy(cornerAuto = checked, cornerRadiusDp = nextDp))
                    }
                    val customRadiusPanel = slider(
                        "圆角大小",
                        cornerRadiusDpRange,
                        if (current.cornerRadiusDp >= 0) current.cornerRadiusDp else defaultCustomDp,
                        unit = "dp",
                    ) { update(current.copy(cornerRadiusDp = it)) }
                    customRadiusPanel.tag = "cornerRadiusPanel"
                    customRadiusPanel.visibility = if (current.cornerAuto) View.GONE else View.VISIBLE
                    section("入口")
                    toggle("贴边隐藏", "", current.edge) { update(current.copy(edge = it)) }
                    toggle("持续通知小窗入口", "", current.ongoingNotifications) { update(current.copy(ongoingNotifications = it)) }
                    group = null
                    body.addView(Space(ctx), -1, dp(16))
                    row("小窗主题", "Flyme", ImageView(ctx).apply { setImageResource(R.drawable.mz_preference_dropdown) }) { choosingTheme = true }
                    root
                }, update = { root ->
                    root.findViewWithTag<FlymeSizeSlider>("小窗大小").progress = config.flymeSize
                    root.findViewWithTag<FlymeSizeSlider>("窗内显示大小").progress = config.density
                    root.findViewWithTag<FlymeSizeSlider>("缩放动画速度").progress = config.animationSpeed
                    root.findViewWithTag<View>("cornerRadiusPanel")?.visibility =
                        if (config.cornerAuto) View.GONE else View.VISIBLE
                    if (config.cornerRadiusDp >= 0) {
                        root.findViewWithTag<FlymeSizeSlider>("圆角大小")?.progress = config.cornerRadiusDp
                    }
                })
            }
        }
    }
}

private class FlymeSwitch(ctx: android.content.Context, night: Boolean) : CompoundButton(ctx, null, 0) {
    private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    private val unit = resources.displayMetrics.density
    private val onColor = ctx.getColor(R.color.fd_sys_color_primary_blue)
    private val offColor = if (night) 0xff404040.toInt() else 0xffcfcfcf.toInt()
    private var fraction = 0f
    private var motion: android.animation.ValueAnimator? = null

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension((40 * unit).toInt(), (22 * unit).toInt())
    }

    override fun setChecked(checked: Boolean) {
        super.setChecked(checked)
        val end = if (checked) 1f else 0f
        motion?.cancel()
        if (!isLaidOut) fraction = end else {
            motion = android.animation.ValueAnimator.ofFloat(fraction, end).apply {
                duration = 200
                addUpdateListener { fraction = it.animatedValue as Float; invalidate() }
                start()
            }
        }
    }

    override fun onDraw(canvas: android.graphics.Canvas) {
        val r = height / 2f
        paint.color = androidx.core.graphics.ColorUtils.blendARGB(offColor, onColor, fraction)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, paint)
        paint.color = AndroidColor.WHITE
        canvas.drawCircle(r + (width - height) * fraction, r, 7 * unit, paint)
    }
}
