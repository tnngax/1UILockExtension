package com.example.data

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Process

/**
 * Read-only ContentProvider exposing the 11 LockBlur UI configuration values to SystemUI and
 * ClockPack as a fallback when LSPosed's XSharedPreferences (MODE_WORLD_READABLE) is unavailable
 * or blocked by SELinux/storage policies.
 *
 * Strictly restricts access to our own UID, SYSTEM_UID, SystemUI, and ClockPack.
 */
class LockBlurPrefsProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        val ctx = context?.applicationContext ?: context ?: return null
        if (!isCallerAllowed(ctx)) return null

        val config = SettingsRepository(ctx).loadConfig(healStaleStores = false)
        val cursor = MatrixCursor(COLUMNS, 1)
        cursor.addRow(
            arrayOf<Any>(
                if (config.clockBlurEnabled) 1 else 0,
                config.clockBlurOpacity,
                if (config.widgetBlurEnabled) 1 else 0,
                config.widgetBlurOpacity,
                if (config.musicBlurEnabled) 1 else 0,
                config.musicBlurOpacity,
                if (config.notificationBlurEnabled) 1 else 0,
                config.notificationBlurOpacity,
                if (config.shortcutBlurEnabled) 1 else 0,
                config.shortcutBlurOpacity,
                if (config.clockDateOnTop) 1 else 0,
            ),
        )
        return cursor
    }

    private fun isCallerAllowed(ctx: Context): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid == Process.myUid() || callingUid == Process.SYSTEM_UID) {
            return true
        }
        val packages = ctx.packageManager.getPackagesForUid(callingUid) ?: return false
        return packages.any { pkg ->
            pkg == PrefsContract.SYSTEMUI_PACKAGE ||
                pkg == PrefsContract.CLOCKPACK_PACKAGE ||
                pkg == PrefsContract.MODULE_PACKAGE_NAME
        }
    }

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        throw UnsupportedOperationException("LockBlurPrefsProvider is read-only")
    }

    companion object {
        val COLUMNS = arrayOf(
            PrefsContract.KEY_CLOCK_ENABLED,
            PrefsContract.KEY_CLOCK_OPACITY,
            PrefsContract.KEY_WIDGET_ENABLED,
            PrefsContract.KEY_WIDGET_OPACITY,
            PrefsContract.KEY_MUSIC_ENABLED,
            PrefsContract.KEY_MUSIC_OPACITY,
            PrefsContract.KEY_NOTIFICATION_ENABLED,
            PrefsContract.KEY_NOTIFICATION_OPACITY,
            PrefsContract.KEY_SHORTCUT_ENABLED,
            PrefsContract.KEY_SHORTCUT_OPACITY,
            PrefsContract.KEY_CLOCK_DATE_ON_TOP,
        )
    }
}
