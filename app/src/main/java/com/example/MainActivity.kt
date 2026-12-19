package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.LockBlurScreen
import com.example.ui.MainViewModel
import com.example.ui.theme.LockBlurTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            LockBlurTheme {
                val viewModel: MainViewModel = viewModel(
                    factory = MainViewModel.factory(applicationContext),
                )
                val uiState by viewModel.uiState.collectAsStateWithLifecycle()
                val lifecycleOwner = LocalLifecycleOwner.current

                DisposableEffect(lifecycleOwner, viewModel) {
                    val observer = LifecycleEventObserver { _, event ->
                        when (event) {
                            Lifecycle.Event.ON_RESUME -> viewModel.refreshModuleStatus()
                            Lifecycle.Event.ON_PAUSE,
                            Lifecycle.Event.ON_STOP,
                            -> viewModel.flushPendingSave()
                            else -> Unit
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
                }

                LockBlurScreen(
                    uiState = uiState,
                    onToggleClockBlur = viewModel::onToggleClockBlur,
                    onOpacityChange = viewModel::onOpacityChange,
                    onClockDateOnTopChange = viewModel::onClockDateOnTopChange,
                    onToggleWidgetBlur = viewModel::onToggleWidgetBlur,
                    onWidgetOpacityChange = viewModel::onWidgetOpacityChange,
                    onToggleMusicBlur = viewModel::onToggleMusicBlur,
                    onMusicOpacityChange = viewModel::onMusicOpacityChange,
                    onToggleNotificationBlur = viewModel::onToggleNotificationBlur,
                    onNotificationOpacityChange = viewModel::onNotificationOpacityChange,
                    onToggleShortcutBlur = viewModel::onToggleShortcutBlur,
                    onShortcutOpacityChange = viewModel::onShortcutOpacityChange,
                    onOpacityChangeFinished = viewModel::onOpacityChangeFinished,
                    onRecheckModuleStatus = viewModel::recheckModuleStatus,
                    onConsumeStatusMessage = viewModel::consumeStatusMessage,
                    onRestartSystemUi = viewModel::restartSystemUi,
                    onConsumeRestartResult = viewModel::consumeRestartResult,
                )
            }
        }
    }
}
