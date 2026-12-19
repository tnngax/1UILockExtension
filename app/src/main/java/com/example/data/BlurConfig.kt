package com.example.data

import androidx.annotation.Keep
import com.example.BuildConfig
import kotlin.math.roundToInt

object PrefsContract {
    const val MODULE_PACKAGE_NAME = BuildConfig.APPLICATION_ID
    const val PREFS_NAME = "lockblur_prefs"
    const val KEY_CLOCK_ENABLED = "clock_blur_enabled"
    const val KEY_CLOCK_OPACITY = "clock_blur_opacity"
    const val KEY_WIDGET_ENABLED = "widget_blur_enabled"
    const val KEY_WIDGET_OPACITY = "widget_blur_opacity"
    const val KEY_MUSIC_ENABLED = "music_blur_enabled"
    const val KEY_MUSIC_OPACITY = "music_blur_opacity"
    const val KEY_NOTIFICATION_ENABLED = "notification_blur_enabled"
    const val KEY_NOTIFICATION_OPACITY = "notification_blur_opacity"
    const val KEY_SHORTCUT_ENABLED = "shortcut_blur_enabled"
    const val KEY_SHORTCUT_OPACITY = "shortcut_blur_opacity"
    const val KEY_CLOCK_DATE_ON_TOP = "clock_date_on_top"
    const val DEFAULT_CLOCK_ENABLED = true
    const val DEFAULT_CLOCK_OPACITY = 0.65f
    const val DEFAULT_WIDGET_ENABLED = true
    const val DEFAULT_WIDGET_OPACITY = 0.20f
    const val DEFAULT_MUSIC_ENABLED = true
    const val DEFAULT_MUSIC_OPACITY = 0.30f
    const val DEFAULT_NOTIFICATION_ENABLED = true
    const val DEFAULT_NOTIFICATION_OPACITY = 0.30f
    const val DEFAULT_SHORTCUT_ENABLED = true
    const val DEFAULT_SHORTCUT_OPACITY = 0.30f
    const val DEFAULT_CLOCK_DATE_ON_TOP = false
    const val ACTION_PREFS_UPDATED = "com.tn.oneui.lockextension.ACTION_PREFS_UPDATED"
    const val ACTION_STATUS_PING = "com.tn.oneui.lockextension.ACTION_STATUS_PING"
    const val PREFS_PROVIDER_AUTHORITY = "com.tn.oneui.lockextension.prefs"
    const val PREFS_PROVIDER_URI = "content://$PREFS_PROVIDER_AUTHORITY/config"
    const val SYSTEMUI_PACKAGE = "com.android.systemui"
    const val CLOCKPACK_PACKAGE = "com.samsung.android.app.clockpack"
}

@Keep
object ModuleActivationBridge {
    @JvmStatic
    fun isSelfHooked(): Boolean = false
}

data class BlurConfig(
    val clockBlurEnabled: Boolean = PrefsContract.DEFAULT_CLOCK_ENABLED,
    val clockBlurOpacity: Float = PrefsContract.DEFAULT_CLOCK_OPACITY,
    val widgetBlurEnabled: Boolean = PrefsContract.DEFAULT_WIDGET_ENABLED,
    val widgetBlurOpacity: Float = PrefsContract.DEFAULT_WIDGET_OPACITY,
    val musicBlurEnabled: Boolean = PrefsContract.DEFAULT_MUSIC_ENABLED,
    val musicBlurOpacity: Float = PrefsContract.DEFAULT_MUSIC_OPACITY,
    val notificationBlurEnabled: Boolean = PrefsContract.DEFAULT_NOTIFICATION_ENABLED,
    val notificationBlurOpacity: Float = PrefsContract.DEFAULT_NOTIFICATION_OPACITY,
    val shortcutBlurEnabled: Boolean = PrefsContract.DEFAULT_SHORTCUT_ENABLED,
    val shortcutBlurOpacity: Float = PrefsContract.DEFAULT_SHORTCUT_OPACITY,
    val clockDateOnTop: Boolean = PrefsContract.DEFAULT_CLOCK_DATE_ON_TOP,
) {
    val clockOpacityPercent: Int
        get() = (clockBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val widgetOpacityPercent: Int
        get() = (widgetBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val musicOpacityPercent: Int
        get() = (musicBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val notificationOpacityPercent: Int
        get() = (notificationBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()

    val shortcutOpacityPercent: Int
        get() = (shortcutBlurOpacity.coerceIn(0f, 1f) * 100f).roundToInt()
}
