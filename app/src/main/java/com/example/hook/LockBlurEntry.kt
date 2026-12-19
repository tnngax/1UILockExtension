package com.example.hook

import android.app.Activity
import android.app.AndroidAppHelper
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.example.data.ModuleActivationBridge
import com.example.data.PrefsContract
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XC_MethodReplacement
import de.robv.android.xposed.XSharedPreferences
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import java.util.concurrent.atomic.AtomicBoolean

/**
 * LSPosed entry point referenced by assets/xposed_init.
 *
 * On One UI 6.1, SecKeyguardStatusView, FaceWidgetViewModel, FaceWidgetPage*, ComplicationContainer,
 * and complication/d reside in com.samsung.android.app.clockpack (Kiểu đồng hồ) and are loaded
 * dynamically into com.android.systemui's process, while KeyguardImageWallpaper, SecQpBlurController,
 * BlurUtils, and CapturedBlurContainer live directly in com.android.systemui.
 */
class LockBlurEntry : IXposedHookLoadPackage {

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        val pkg = lpparam.packageName
        if (pkg == PrefsContract.MODULE_PACKAGE_NAME) {
            hookSelfActivation(lpparam.classLoader)
            return
        }
        if (pkg != PrefsContract.SYSTEMUI_PACKAGE && pkg != PrefsContract.CLOCKPACK_PACKAGE) {
            return
        }

        if (pkg == PrefsContract.SYSTEMUI_PACKAGE && lpparam.processName == PrefsContract.SYSTEMUI_PACKAGE) {
            installStatusPingReceiver()
        }

        if (prefsInitialized.compareAndSet(false, true)) {
            runCatching {
                val prefs = XSharedPreferences(
                    PrefsContract.MODULE_PACKAGE_NAME,
                    PrefsContract.PREFS_NAME,
                )
                ClockBlurHook.initPrefs(prefs)
            }.onFailure {
                XposedBridge.log("LockBlur: Unable to initialize XSharedPreferences: ${it.message}")
            }
        }

        // 1. In SystemUI, always install verified SystemUI hooks before checking ClockPack classes.
        if (pkg == PrefsContract.SYSTEMUI_PACKAGE) {
            ClockBlurHook.tryInstallSystemUi(lpparam.classLoader)
        }

        // 2. Try the package's primary ClassLoader (covers direct clockpack load).
        if (ClockBlurHook.tryInstall(lpparam.classLoader)) {
            return
        }

        // 3. Inside SystemUI, watch for dynamic loading of com.samsung.android.app.clockpack.
        if (pkg == PrefsContract.SYSTEMUI_PACKAGE && loaderWatcherInstalled.compareAndSet(false, true)) {
            installPluginClassLoaderWatchers()
        }
    }

    private fun hookSelfActivation(classLoader: ClassLoader) {
        if (!selfHookInstalled.compareAndSet(false, true)) return
        runCatching {
            XposedHelpers.findAndHookMethod(
                ModuleActivationBridge::class.java.name,
                classLoader,
                "isSelfHooked",
                XC_MethodReplacement.returnConstant(true),
            )
        }.onFailure {
            selfHookInstalled.set(false)
            XposedBridge.log("LockBlur: Failed hooking self-activation bridge: ${it.message}")
        }
    }

    private fun installStatusPingReceiver() {
        if (!pingHookInstalled.compareAndSet(false, true)) return
        runCatching {
            AndroidAppHelper.currentApplication()?.let { app ->
                registerStatusPingReceiver(app)
            }
        }
        runCatching {
            XposedHelpers.findAndHookMethod(
                Application::class.java,
                "onCreate",
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val app = param.thisObject as? Application ?: return
                        registerStatusPingReceiver(app)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("LockBlur: Failed hooking Application.onCreate for status ping: ${it.message}")
        }
    }

    private fun registerStatusPingReceiver(context: Context) {
        if (!pingReceiverRegistered.compareAndSet(false, true)) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != PrefsContract.ACTION_STATUS_PING) return
                if (isOrderedBroadcast) {
                    resultCode = Activity.RESULT_OK
                }
            }
        }
        runCatching {
            val targetContext = context.applicationContext ?: context
            targetContext.registerReceiver(
                receiver,
                IntentFilter(PrefsContract.ACTION_STATUS_PING),
                Context.RECEIVER_EXPORTED,
            )
        }.onFailure {
            pingReceiverRegistered.set(false)
            XposedBridge.log("LockBlur: Failed registering status ping receiver: ${it.message}")
        }
    }

    private fun installPluginClassLoaderWatchers() {
        runCatching {
            XposedHelpers.findAndHookMethod(
                ClassLoader::class.java,
                "loadClass",
                String::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val name = param.args.firstOrNull() as? String ?: return
                        if (name != ClockBlurHook.CLASS_STATUS_VIEW &&
                            name != FaceWidgetViewModelHooks.CLASS_VIEW_MODEL &&
                            name != ClockPageAndComplicationHooks.CLASS_CLOCK_PAGE &&
                            name != ClockPageAndComplicationHooks.CLASS_COMPLICATION_CONTAINER &&
                            name != MusicPageHooks.CLASS_MUSIC_PAGE
                        ) {
                            return
                        }
                        val loaded = param.result as? Class<*> ?: return
                        ClockBlurHook.tryInstall(loaded.classLoader)
                    }
                },
            )
        }.onFailure {
            XposedBridge.log("LockBlur: Failed hooking ClassLoader.loadClass(String): ${it.message}")
        }

        val dexLoaderNames = listOf(
            "dalvik.system.PathClassLoader",
            "dalvik.system.DelegateLastClassLoader",
        )
        dexLoaderNames.forEach { loaderClassName ->
            runCatching {
                val loaderClass = Class.forName(loaderClassName)
                XposedBridge.hookAllConstructors(
                    loaderClass,
                    object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            val dexPath = param.args.firstOrNull() as? String ?: return
                            if (!isClockPackPluginPath(dexPath)) return
                            val loader = param.thisObject as? ClassLoader ?: return
                            ClockBlurHook.tryInstall(loader)
                        }
                    },
                )
            }.onFailure {
                XposedBridge.log("LockBlur: Failed hooking $loaderClassName: ${it.message}")
            }
        }
    }

    private fun isClockPackPluginPath(dexPath: String): Boolean {
        return dexPath.contains("clockpack", ignoreCase = true) ||
            dexPath.contains("ClockPack", ignoreCase = false) ||
            dexPath.contains("aodservice", ignoreCase = true) ||
            dexPath.contains("facewidget", ignoreCase = true)
    }

    companion object {
        private val selfHookInstalled = AtomicBoolean(false)
        private val pingHookInstalled = AtomicBoolean(false)
        private val pingReceiverRegistered = AtomicBoolean(false)
        private val prefsInitialized = AtomicBoolean(false)
        private val loaderWatcherInstalled = AtomicBoolean(false)
    }
}
