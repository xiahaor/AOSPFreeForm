package io.github.freeform

import android.content.SharedPreferences

const val PACKAGE = "io.github.freeform"
const val SYSTEM_UI = "com.android.systemui"
const val APP_LIST = "$PACKAGE.LAUNCHERS"
const val OPEN = "$PACKAGE.OPEN"
const val GROUP = "windows"

internal val flymeSizeRange = 60..95
internal const val FLYME_DEFAULT_SIZE = 80
internal val cornerRadiusDpRange = 0..64
internal const val DEFAULT_CORNER_RADIUS_DP = 18
internal val animationSpeedRange = 50..200
internal const val DEFAULT_ANIMATION_SPEED = 100

data class Config(
    val enabled: Boolean = true,
    val density: Int = 100,
    val cornerAuto: Boolean = true,
    val cornerRadiusDp: Int = -1,
    val animationSpeed: Int = DEFAULT_ANIMATION_SPEED,
    val width: Int = 70,
    val height: Int = 112,
    val locked: Boolean = true,
    val edge: Boolean = true,
    val headsUp: Boolean = true,
    val notification: Boolean = true,
    val ongoingNotifications: Boolean = false,
    val openShare: Boolean = false,
    val openLogin: Boolean = false,
    val sidebar: Boolean = true,
    val right: Boolean = true,
    val position: Int = 45,
    val wideRight: Boolean = right,
    val widePosition: Int = position,
    val names: Boolean = true,
    val apps: List<String> = emptyList(),
    val theme: String = "original",
    val flymeCorners: Boolean = true,
    val flymeApps: List<String> = emptyList(),
    val flymeWheelHaptics: Boolean = true,
    val flymeWheelDismissOnRelease: Boolean = false,
    val flymeFullscreenDirect: Boolean = true,
    val flymeRemoveOnClose: Boolean = false,
    val flymeDoubleTapOutside: Boolean = false,
    val flymeSize: Int = FLYME_DEFAULT_SIZE,
    val flymePortraitNotification: Boolean = false,
    val flymeLandscapeNotification: Boolean = true,
    val flymeMultiRing: Boolean = false,
    val flymeRightWindow: Boolean = true,
    val separateNotification: Boolean = true,
) {
    val flyme get() = theme == "flyme"

    fun save(p: SharedPreferences) {
        p.edit()
            .putString("theme", theme)
            .putBoolean("flymeCorners", flymeCorners)
            .putBoolean("flymeMultiRing", flymeMultiRing)
            .putBoolean("flymeRightWindow", flymeRightWindow)
            .putBoolean("flymeWheelHaptics", flymeWheelHaptics)
            .putBoolean("flymeWheelDismissOnRelease", flymeWheelDismissOnRelease)
            .putBoolean("flymeFullscreenDirect", flymeFullscreenDirect)
            .putBoolean("flymeRemoveOnClose", flymeRemoveOnClose)
            .putBoolean("flymeDoubleTapOutside", flymeDoubleTapOutside)
            .putInt("flymeSize", flymeSize)
            .putBoolean("flymePortraitNotification", flymePortraitNotification)
            .putBoolean("flymeLandscapeNotification", flymeLandscapeNotification)
            .putString("flymeMenuItems", flymeApps.joinToString(","))
            .putBoolean("enabled", enabled)
            .putInt("density", density)
            .putBoolean("cornerAuto", cornerAuto)
            .putInt("cornerRadiusDp", cornerRadiusDp)
            .putInt("animationSpeed", animationSpeed)
            .putInt("width", width)
            .putInt("height", height)
            .putBoolean("locked", locked)
            .putBoolean("freeform_edge_pin_enabled", edge)
            .putBoolean("freeform_heads_up_pull_enabled", headsUp)
            .putBoolean("notification", notification)
            .putBoolean("ongoingNotifications", ongoingNotifications)
            .putBoolean("separateNotification", separateNotification)
            .putBoolean("openShare", openShare)
            .putBoolean("openLogin", openLogin)
            .putBoolean("sidebar", sidebar)
            .putBoolean("right", right)
            .putInt("position", position)
            .putBoolean("wideRight", wideRight)
            .putInt("widePosition", widePosition)
            .putBoolean("names", names)
            .putString("apps", apps.joinToString(","))
            .apply()
    }

    companion object {
        fun load(p: SharedPreferences) =
            Config(
                p.getBoolean("enabled", true),
                p.getInt("density", 100),
                p.getBoolean("cornerAuto", true),
                p.getInt("cornerRadiusDp", -1).let { if (it < 0) -1 else it.coerceIn(cornerRadiusDpRange) },
                p.getInt("animationSpeed", DEFAULT_ANIMATION_SPEED).coerceIn(animationSpeedRange),
                p.getInt("width", 70),
                p.getInt("height", 112),
                p.getBoolean("locked", true),
                p.getBoolean("freeform_edge_pin_enabled", true),
                p.getBoolean("freeform_heads_up_pull_enabled", true),
                p.getBoolean("notification", true),
                p.getBoolean("ongoingNotifications", false),
                p.getBoolean("openShare", false),
                p.getBoolean("openLogin", false),
                p.getBoolean("sidebar", true),
                p.getBoolean("right", true),
                p.getInt("position", 45),
                p.getBoolean("wideRight", p.getBoolean("right", true)),
                p.getInt("widePosition", p.getInt("position", 45)),
                p.getBoolean("names", true),
                p.getString("apps", "")!!.split(',').filter(String::isNotEmpty),
                if (p.getString("theme", "original") == "flyme") "flyme" else "original",
                p.getBoolean("flymeCorners", true),
                p.getString("flymeMenuItems", p.getString("apps", ""))!!.split(',').filter(String::isNotEmpty),
                p.getBoolean("flymeWheelHaptics", true),
                p.getBoolean("flymeWheelDismissOnRelease", false),
                p.getBoolean("flymeFullscreenDirect", p.getBoolean("flymeLandscapeDirect", true)),
                p.getBoolean("flymeRemoveOnClose", false),
                p.getBoolean("flymeDoubleTapOutside", false),
                p.getInt("flymeSize", FLYME_DEFAULT_SIZE).coerceIn(flymeSizeRange),
                p.getBoolean("flymePortraitNotification", false),
                p.getBoolean("flymeLandscapeNotification", true),
                p.getBoolean("flymeMultiRing", false),
                p.getBoolean("flymeRightWindow", true),
                p.getBoolean("separateNotification", true),
            )
    }
}
