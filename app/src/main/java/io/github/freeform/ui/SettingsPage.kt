package io.github.freeform.ui

import android.view.RoundedCorner
import android.view.WindowManager
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import io.github.freeform.Config
import io.github.freeform.DEFAULT_CORNER_RADIUS_DP
import io.github.freeform.animationSpeedRange
import io.github.freeform.cornerRadiusDpRange
import kotlin.math.roundToInt
import top.yukonga.miuix.kmp.basic.SmallTitle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SliderPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference

internal const val FOREGROUND_NOTIFICATION = "前台应用的通知"
internal val notificationModes = listOf("全屏打开", "独立小窗")
internal val Config.notificationSummary: String
    get() = if (separateNotification) "保留当前页面，另开小窗查看" else "在当前全屏窗口中查看"

@Composable
fun SettingsPage(
    config: Config,
    edit: (Config) -> Unit,
    onShowTutorial: () -> Unit,
    onShowAbout: () -> Unit,
    bottomPadding: Dp,
) {
    val context = LocalContext.current
    val density = LocalDensity.current.density
    val displayRadiusPx = remember(context) {
        context.getSystemService(WindowManager::class.java)
            ?.currentWindowMetrics?.windowInsets?.let { insets ->
                maxOf(
                    insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT)?.radius ?: 0,
                    insets.getRoundedCorner(RoundedCorner.POSITION_TOP_RIGHT)?.radius ?: 0,
                    insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_LEFT)?.radius ?: 0,
                    insets.getRoundedCorner(RoundedCorner.POSITION_BOTTOM_RIGHT)?.radius ?: 0,
                )
            } ?: 0
    }
    val displayRadiusDp = (displayRadiusPx / density).roundToInt()
    val autoSummary = if (displayRadiusPx > 0) {
        "当前动态读取：屏幕圆角 ${displayRadiusDp}dp"
    } else {
        "当前动态读取：直角屏幕，默认 ${DEFAULT_CORNER_RADIUS_DP}dp"
    }
    val defaultCustomDp = if (displayRadiusPx > 0) {
        (displayRadiusPx * 0.7f / density).roundToInt().coerceIn(cornerRadiusDpRange)
    } else {
        DEFAULT_CORNER_RADIUS_DP
    }
    val currentRadiusDp = if (config.cornerRadiusDp >= 0) config.cornerRadiusDp else defaultCustomDp
    MiuixPage(
        title = "设置",
        bottomPadding = bottomPadding,
    ) {
        sectionTitle("window", "窗口")
        groupedCardItems(
            keyPrefix = "window",
            items = listOf(
                CardItem("theme") {
                    GlassDropdownPreference(
                        title = "小窗主题",
                        items = listOf("HyperOS", "Flyme"),
                        selectedIndex = if (config.flyme) 1 else 0,
                        onSelectedIndexChange = {
                            edit(config.copy(theme = if (it == 1) "flyme" else "original"))
                        },
                        backdrop = LocalPageBackdrop.current,
                    )
                },
                CardItem("flymeCorners") {
                    if (config.flyme) SwitchPreference(
                        title = "底角滑动呼出轮盘",
                        summary = "替换左右底角的语音助手手势，关闭后恢复系统处理",
                        checked = config.flymeCorners,
                        onCheckedChange = { edit(config.copy(flymeCorners = it)) },
                    )
                },
                CardItem("flymeWheelHaptics") {
                    if (config.flyme) SwitchPreference(
                        title = "轮盘独立振动",
                        summary = "命中轮盘应用时振动，系统触摸振动关闭时仍生效",
                        checked = config.flymeWheelHaptics,
                        onCheckedChange = { edit(config.copy(flymeWheelHaptics = it)) },
                    )
                },
                CardItem("flymeWheelDismissOnRelease") {
                    if (config.flyme) SwitchPreference(
                        title = "松手未选择时关闭轮盘",
                        summary = "开启后，松手时未选中应用或更多应用入口便收起轮盘",
                        checked = config.flymeWheelDismissOnRelease,
                        onCheckedChange = { edit(config.copy(flymeWheelDismissOnRelease = it)) },
                    )
                },
                CardItem("flymeFullscreenDirect") {
                    if (config.flyme) SwitchPreference(
                        title = "全屏直接呼出轮盘",
                        summary = "全屏播放等沉浸场景下无需再次滑动确认",
                        checked = config.flymeFullscreenDirect,
                        onCheckedChange = { edit(config.copy(flymeFullscreenDirect = it)) },
                    )
                },
                CardItem("flymeRemoveOnClose") {
                    if (config.flyme) SwitchPreference(
                        title = "关闭小窗时结束任务",
                        summary = "关闭后从最近任务移除，不影响应用的其他任务",
                        checked = config.flymeRemoveOnClose,
                        onCheckedChange = { edit(config.copy(flymeRemoveOnClose = it)) },
                    )
                },
                CardItem("density") {
                    AdjustPreference("窗内显示大小", config.density, 70..140) {
                        edit(config.copy(density = it))
                    }
                },
                CardItem("cornerAuto") {
                    SwitchPreference(
                        title = "跟随屏幕圆角",
                        summary = autoSummary,
                        checked = config.cornerAuto,
                        onCheckedChange = { checked ->
                            val nextDp = if (!checked && config.cornerRadiusDp < 0) defaultCustomDp else config.cornerRadiusDp
                            edit(config.copy(cornerAuto = checked, cornerRadiusDp = nextDp))
                        },
                    )
                },
                CardItem("cornerRadiusDp") {
                    if (!config.cornerAuto) {
                        AdjustPreference("圆角大小", currentRadiusDp, cornerRadiusDpRange, unit = "dp") {
                            edit(config.copy(cornerRadiusDp = it))
                        }
                    }
                },
                CardItem("animationSpeed") {
                    AdjustPreference("缩放动画速度", config.animationSpeed, animationSpeedRange) {
                        edit(config.copy(animationSpeed = it))
                    }
                },
                CardItem("locked") {
                    SwitchPreference(
                        title = "锁定宽高比",
                        checked = config.locked,
                        onCheckedChange = { edit(config.copy(locked = it)) },
                    )
                },
                *if (config.flyme) emptyArray() else arrayOf(
                CardItem("width") {
                    val ratio = remember(config.locked) { config.width.toFloat() / config.height }
                    AdjustPreference("宽度", config.width, 40..96) { width ->
                        if (!config.locked) {
                            edit(config.copy(width = width))
                        } else {
                            val height = (width / ratio).roundToInt().coerceIn(52, 180)
                            edit(
                                config.copy(
                                    width = (height * ratio).roundToInt().coerceIn(40, 96),
                                    height = height,
                                ),
                            )
                        }
                    }
                },
                CardItem("height") {
                    val ratio = remember(config.locked) { config.width.toFloat() / config.height }
                    AdjustPreference("高度", config.height, 52..180) { height ->
                        if (!config.locked) {
                            edit(config.copy(height = height))
                        } else {
                            val width = (height * ratio).roundToInt().coerceIn(40, 96)
                            edit(
                                config.copy(
                                    width = width,
                                    height = (width / ratio).roundToInt().coerceIn(52, 180),
                                ),
                            )
                        }
                    }
                },
                ),
            ),
        )

        sectionTitle("actions", "操作")
        groupedCardItems(
            keyPrefix = "actions",
            items = listOf(
                CardItem("edge") {
                    TogglePreference("边缘收纳", config.edge) { edit(config.copy(edge = it)) }
                },
                CardItem("openShare") {
                    TogglePreference("分享时使用小窗打开", config.openShare) {
                        edit(config.copy(openShare = it))
                    }
                },
                CardItem("openLogin") {
                    TogglePreference("调用其他应用登录时使用小窗打开", config.openLogin) {
                        edit(config.copy(openLogin = it))
                    }
                },
            ),
        )

        sectionTitle("notifications", "通知")
        groupedCardItems(
            keyPrefix = "notifications",
            items = listOf(
                CardItem("notification") {
                    TogglePreference("通知中显示小窗打开按钮", config.notification) {
                        edit(config.copy(notification = it))
                    }
                },
                CardItem("headsUp") {
                    TogglePreference("下拉悬浮通知打开小窗", config.headsUp) {
                        edit(config.copy(headsUp = it))
                    }
                },
                CardItem("foregroundNotification") {
                    GlassDropdownPreference(
                        title = FOREGROUND_NOTIFICATION,
                        summary = config.notificationSummary,
                        items = notificationModes,
                        selectedIndex = if (config.separateNotification) 1 else 0,
                        onSelectedIndexChange = { edit(config.copy(separateNotification = it == 1)) },
                        backdrop = LocalPageBackdrop.current,
                    )
                },
                CardItem("ongoingNotifications") {
                    TogglePreference("允许在常驻通知中显示小窗打开按钮", config.ongoingNotifications) {
                        edit(config.copy(ongoingNotifications = it))
                    }
                },
            ),
        )

        if (!config.flyme) {
        sectionTitle("sidebar", "侧边栏")
        groupedCardItems(
            keyPrefix = "sidebar",
            outerBottomPadding = 12.dp,
            items = listOf(
                CardItem("enabled") {
                    TogglePreference("边缘滑动呼出侧边栏", config.sidebar) {
                        edit(config.copy(sidebar = it))
                    }
                },
                CardItem("side") {
                    GlassDropdownPreference(
                        title = "竖屏侧边栏位置",
                        items = listOf("左侧", "右侧"),
                        selectedIndex = if (config.right) 1 else 0,
                        onSelectedIndexChange = { edit(config.copy(right = it == 1)) },
                        backdrop = LocalPageBackdrop.current,
                    )
                },
                CardItem("position") {
                    AdjustPreference("竖屏垂直位置", config.position, 0..100) {
                        edit(config.copy(position = it))
                    }
                },
                CardItem("wideSide") {
                    GlassDropdownPreference(
                        title = "横屏侧边栏位置",
                        items = listOf("左侧", "右侧"),
                        selectedIndex = if (config.wideRight) 1 else 0,
                        onSelectedIndexChange = { edit(config.copy(wideRight = it == 1)) },
                        backdrop = LocalPageBackdrop.current,
                    )
                },
                CardItem("widePosition") {
                    AdjustPreference("横屏垂直位置", config.widePosition, 0..100) {
                        edit(config.copy(widePosition = it))
                    }
                },
                CardItem("names") {
                    TogglePreference("显示应用名称", config.names) {
                        edit(config.copy(names = it))
                    }
                },
            ),
        )

        }

        sectionTitle("tutorial", "使用教程")
        groupedCardItems(
            keyPrefix = "tutorial",
            outerBottomPadding = 12.dp,
            items = listOf(
                CardItem("freeform") {
                    ArrowPreference(
                        title = "自由窗口",
                        summary = "小窗操作教程与动画演示",
                        onClick = onShowTutorial,
                    )
                },
            ),
        )

        sectionTitle("about", "其他")
        groupedCardItems(
            keyPrefix = "about",
            outerBottomPadding = 12.dp,
            items = listOf(
                CardItem("about") {
                    ArrowPreference(
                        title = "关于",
                        summary = "版本、项目与开源组件",
                        onClick = onShowAbout,
                    )
                },
            ),
        )
    }
}

private fun LazyListScope.sectionTitle(key: String, title: String) {
    item(key = "title:$key", contentType = "section_title") {
        SmallTitle(title)
    }
}

@Composable
private fun TogglePreference(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    SwitchPreference(title = title, checked = checked, onCheckedChange = onChange)
}

@Composable
private fun AdjustPreference(
    title: String,
    value: Int,
    range: IntRange,
    unit: String = "%",
    onChange: (Int) -> Unit,
) {
    SliderPreference(
        title = title,
        value = value.toFloat(),
        valueText = "$value$unit",
        valueRange = range.first.toFloat()..range.last.toFloat(),
        steps = range.last - range.first - 1,
        onValueChange = { onChange(it.roundToInt()) },
    )
}
