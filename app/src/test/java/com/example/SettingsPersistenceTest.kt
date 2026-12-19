package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.BlurConfig
import com.example.data.PrefsContract
import com.example.data.SettingsRepository
import com.example.ui.MainViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SettingsPersistenceTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        clearAllStores(context)
    }

    private fun clearAllStores(ctx: Context) {
        File(ctx.filesDir, "lockextension_config.json").delete()
        File(ctx.filesDir, "lockextension_config.json.bak").delete()
        File(ctx.noBackupFilesDir, "lockextension_config.json").delete()
        File(ctx.noBackupFilesDir, "lockextension_config.json.bak").delete()
        ctx.getSharedPreferences(PrefsContract.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        ctx.getSharedPreferences("lockextension_local_config", Context.MODE_PRIVATE)
            .edit().clear().commit()
    }

    @Test
    fun allSettingsPersistAcrossNewRepositoryAndViewModel() {
        val repo = SettingsRepository(context)
        val writerVm = MainViewModel(repo)

        writerVm.onToggleClockBlur(false)
        writerVm.onOpacityChange(0.41f)
        writerVm.onClockDateOnTopChange(true)
        writerVm.onToggleWidgetBlur(false)
        writerVm.onWidgetOpacityChange(0.73f)
        writerVm.onToggleMusicBlur(false)
        writerVm.onMusicOpacityChange(0.18f)
        writerVm.onToggleNotificationBlur(false)
        writerVm.onNotificationOpacityChange(0.55f)
        writerVm.onToggleShortcutBlur(false)
        writerVm.onShortcutOpacityChange(0.84f)
        writerVm.flushPendingSave()

        // Simulate LSPosed clearing or redirecting SharedPreferences on reopen.
        context.getSharedPreferences(PrefsContract.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().clear().commit()
        context.getSharedPreferences("lockextension_local_config", Context.MODE_PRIVATE)
            .edit().clear().commit()

        val reopened = SettingsRepository(context).loadConfig()
        assertFalse(reopened.clockBlurEnabled)
        assertEquals(0.41f, reopened.clockBlurOpacity, 0.001f)
        assertTrue(reopened.clockDateOnTop)
        assertFalse(reopened.widgetBlurEnabled)
        assertEquals(0.73f, reopened.widgetBlurOpacity, 0.001f)
        assertFalse(reopened.musicBlurEnabled)
        assertEquals(0.18f, reopened.musicBlurOpacity, 0.001f)
        assertFalse(reopened.notificationBlurEnabled)
        assertEquals(0.55f, reopened.notificationBlurOpacity, 0.001f)
        assertFalse(reopened.shortcutBlurEnabled)
        assertEquals(0.84f, reopened.shortcutBlurOpacity, 0.001f)

        // Switching back to Default must also persist and win over older revision.
        val reopenedVm = MainViewModel(SettingsRepository(context))
        reopenedVm.onClockDateOnTopChange(false)
        assertFalse(SettingsRepository(context).loadConfig().clockDateOnTop)
    }

    @Test
    fun recoversWhenPrimaryJsonCorruptedOrDeleted() {
        val expected = BlurConfig(
            clockBlurEnabled = false,
            clockBlurOpacity = 0.25f,
            widgetBlurEnabled = true,
            widgetBlurOpacity = 0.62f,
            musicBlurEnabled = false,
            musicBlurOpacity = 0.44f,
            notificationBlurEnabled = true,
            notificationBlurOpacity = 0.12f,
            shortcutBlurEnabled = false,
            shortcutBlurOpacity = 0.77f,
            clockDateOnTop = true,
        )
        SettingsRepository(context).saveConfig(expected)

        // Corrupt primary JSON file.
        File(context.filesDir, "lockextension_config.json").writeText("{corrupted-json")

        val recovered = SettingsRepository(context).loadConfig()
        assertEquals(expected, recovered)

        // Confirm loadConfig healed the corrupted primary JSON.
        val afterHeal = File(context.filesDir, "lockextension_config.json").readText()
        assertTrue(afterHeal.contains("\"clock_date_on_top\":true"))
    }

    @Test
    fun newerRevisionInLocalPrefsWinsOverStalePrimaryJson() {
        val oldConfig = BlurConfig(clockBlurOpacity = 0.15f, clockDateOnTop = false)
        SettingsRepository(context).saveConfig(oldConfig)

        val newerConfig = BlurConfig(clockBlurOpacity = 0.91f, clockDateOnTop = true)
        context.getSharedPreferences("lockextension_local_config", Context.MODE_PRIVATE)
            .edit()
            .putLong("config_revision", 999L)
            .putFloat(PrefsContract.KEY_CLOCK_OPACITY, newerConfig.clockBlurOpacity)
            .putBoolean(PrefsContract.KEY_CLOCK_DATE_ON_TOP, newerConfig.clockDateOnTop)
            .commit()

        val loaded = SettingsRepository(context).loadConfig()
        assertTrue(loaded.clockDateOnTop)
        assertEquals(0.91f, loaded.clockBlurOpacity, 0.001f)
    }

    @Test
    fun malformedSingleJsonFieldDoesNotResetOtherSettings() {
        File(context.filesDir, "lockextension_config.json").writeText(
            """
            {
              "config_revision": 10,
              "clock_blur_enabled": false,
              "clock_blur_opacity": "not-a-number",
              "widget_blur_opacity": 0.66,
              "clock_date_on_top": true
            }
            """.trimIndent(),
        )

        val loaded = SettingsRepository(context).loadConfig()
        assertFalse(loaded.clockBlurEnabled)
        assertEquals(PrefsContract.DEFAULT_CLOCK_OPACITY, loaded.clockBlurOpacity, 0.001f)
        assertEquals(0.66f, loaded.widgetBlurOpacity, 0.001f)
        assertTrue(loaded.clockDateOnTop)
    }

    @Test
    fun migratesLegacySharedPrefsIncludingClockStyle() {
        val expected = BlurConfig(
            clockBlurOpacity = 0.42f,
            clockDateOnTop = true,
        )
        context.getSharedPreferences(PrefsContract.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putFloat(PrefsContract.KEY_CLOCK_OPACITY, expected.clockBlurOpacity)
            .putBoolean(PrefsContract.KEY_CLOCK_DATE_ON_TOP, expected.clockDateOnTop)
            .commit()

        val loaded = SettingsRepository(context).loadConfig()
        assertTrue(loaded.clockDateOnTop)
        assertEquals(expected.clockBlurOpacity, loaded.clockBlurOpacity, 0.001f)
    }

    @Test
    fun concurrentReadsAndWritesAcrossInstancesDoNotLoseOrCorrupt() {
        val executor = Executors.newFixedThreadPool(4)
        val failure = AtomicReference<Throwable?>(null)
        val done = CountDownLatch(2)

        executor.submit {
            try {
                val writer = SettingsRepository(context)
                repeat(20) { i ->
                    writer.saveConfig(
                        BlurConfig(
                            clockBlurOpacity = (i + 1) / 25f,
                            clockDateOnTop = (i % 2 == 0),
                        ),
                    )
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        executor.submit {
            try {
                repeat(20) {
                    SettingsRepository(context).loadConfig(healStaleStores = false)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }

        assertTrue(done.await(15, TimeUnit.SECONDS))
        executor.shutdown()
        assertEquals(null, failure.get())

        val finalConfig = SettingsRepository(context).loadConfig()
        assertEquals(20 / 25f, finalConfig.clockBlurOpacity, 0.001f)
        assertFalse(finalConfig.clockDateOnTop)
    }
}
