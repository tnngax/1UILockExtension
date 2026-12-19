package com.example.ui

import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.BlurConfig
import com.example.data.EnvironmentInfo
import com.example.data.SettingsRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ModuleStatus {
    Checking,
    Active,
    NeedsRoot,
    NeedsXposed,
    Inactive,
}

enum class SystemUiRestartResult {
    Success,
    Failed,
}

data class MainUiState(
    val config: BlurConfig = BlurConfig(),
    val isModuleActive: Boolean = false,
    val envInfo: EnvironmentInfo? = null,
    val isProbingEnv: Boolean = true,
    val pendingStatusMessage: ModuleStatus? = null,
    val isRestartingSystemUi: Boolean = false,
    val pendingRestartResult: SystemUiRestartResult? = null,
) {
    val moduleStatus: ModuleStatus
        get() {
            if (envInfo == null && isProbingEnv) return ModuleStatus.Checking
            val hasRoot = envInfo?.hasRoot == true
            return when {
                hasRoot && isModuleActive -> ModuleStatus.Active
                !hasRoot && isModuleActive -> ModuleStatus.NeedsRoot
                hasRoot && !isModuleActive -> ModuleStatus.NeedsXposed
                else -> ModuleStatus.Inactive
            }
        }
}

class MainViewModel(
    private val repository: SettingsRepository,
) : ViewModel() {

    private var probeJob: Job? = null
    private var restartJob: Job? = null
    private var saveJob: Job? = null
    private var lastProbeFinishedAtMs: Long = 0L
    private var notifyOnProbeComplete: Boolean = false

    private val _uiState = MutableStateFlow(
        MainUiState(
            config = repository.loadConfig(),
            isModuleActive = repository.isModuleActive(),
            isProbingEnv = true,
        ),
    )
    val uiState: StateFlow<MainUiState> = _uiState.asStateFlow()

    init {
        probeEnvironmentAsync(forceShowLoading = true)
    }

    fun refreshModuleStatus() {
        flushPendingSave()
        val config = repository.loadConfig()
        _uiState.update { current ->
            current.copy(config = config)
        }
        val cooldownElapsed = SystemClock.elapsedRealtime() - lastProbeFinishedAtMs >= AUTO_REPROBE_COOLDOWN_MS
        if (lastProbeFinishedAtMs == 0L || cooldownElapsed) {
            probeEnvironmentAsync(forceShowLoading = false)
        }
    }

    fun recheckModuleStatus() {
        flushPendingSave()
        val config = repository.loadConfig()
        _uiState.update { current ->
            current.copy(config = config)
        }
        notifyOnProbeComplete = true
        if (probeJob?.isActive == true) {
            _uiState.update { it.copy(isProbingEnv = true) }
            return
        }
        probeEnvironmentAsync(forceShowLoading = true)
    }

    fun flushPendingSave() {
        val pending = saveJob
        if (pending?.isActive == true) {
            pending.cancel()
            saveJob = null
            repository.saveConfig(_uiState.value.config)
        }
    }

    fun consumeStatusMessage() {
        _uiState.update { it.copy(pendingStatusMessage = null) }
    }

    fun restartSystemUi() {
        if (restartJob?.isActive == true) return
        _uiState.update { it.copy(isRestartingSystemUi = true) }
        restartJob = viewModelScope.launch {
            val success = repository.restartSystemUi()
            _uiState.update { current ->
                current.copy(
                    isRestartingSystemUi = false,
                    pendingRestartResult = if (success) {
                        SystemUiRestartResult.Success
                    } else {
                        SystemUiRestartResult.Failed
                    },
                )
            }
            if (success && _uiState.value.envInfo?.hasRoot != true) {
                probeEnvironmentAsync(forceShowLoading = false)
            }
        }
    }

    fun consumeRestartResult() {
        _uiState.update { it.copy(pendingRestartResult = null) }
    }

    private fun probeEnvironmentAsync(forceShowLoading: Boolean) {
        if (probeJob?.isActive == true) return
        _uiState.update { current ->
            if (forceShowLoading || current.envInfo == null) {
                current.copy(isProbingEnv = true)
            } else {
                current
            }
        }
        probeJob = viewModelScope.launch {
            val (info, rootlessActive) = coroutineScope {
                val envDeferred = async { repository.detectEnvironment() }
                val pingDeferred = async { repository.probeModuleActiveWithoutRoot() }
                envDeferred.await() to pingDeferred.await()
            }
            val active = info.moduleEnabledFromRoot ?: rootlessActive
            lastProbeFinishedAtMs = SystemClock.elapsedRealtime()
            val shouldNotify = notifyOnProbeComplete
            notifyOnProbeComplete = false
            _uiState.update { current ->
                val updated = current.copy(
                    isModuleActive = active,
                    envInfo = info,
                    isProbingEnv = false,
                )
                if (shouldNotify) {
                    updated.copy(pendingStatusMessage = updated.moduleStatus)
                } else {
                    updated
                }
            }
        }
    }

    fun onToggleClockBlur(enabled: Boolean) {
        saveJob?.cancel()
        saveJob = null
        val updated = _uiState.value.config.copy(clockBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(clockBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onClockDateOnTopChange(dateOnTop: Boolean) {
        saveJob?.cancel()
        val updated = _uiState.value.config.copy(clockDateOnTop = dateOnTop)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onToggleWidgetBlur(enabled: Boolean) {
        saveJob?.cancel()
        val updated = _uiState.value.config.copy(widgetBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onWidgetOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(widgetBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleMusicBlur(enabled: Boolean) {
        saveJob?.cancel()
        val updated = _uiState.value.config.copy(musicBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onMusicOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(musicBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleNotificationBlur(enabled: Boolean) {
        saveJob?.cancel()
        val updated = _uiState.value.config.copy(notificationBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onNotificationOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(notificationBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onToggleShortcutBlur(enabled: Boolean) {
        saveJob?.cancel()
        val updated = _uiState.value.config.copy(shortcutBlurEnabled = enabled)
        _uiState.update { it.copy(config = updated) }
        repository.saveConfig(updated)
    }

    fun onShortcutOpacityChange(opacity: Float) {
        val clamped = opacity.coerceIn(0f, 1f)
        _uiState.update { current ->
            current.copy(config = current.config.copy(shortcutBlurOpacity = clamped))
        }
        scheduleDebouncedSave()
    }

    fun onOpacityChangeFinished() {
        saveJob?.cancel()
        saveJob = null
        repository.saveConfig(_uiState.value.config)
    }

    private fun scheduleDebouncedSave() {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            delay(OPACITY_SAVE_DEBOUNCE_MS)
            saveJob = null
            repository.saveConfig(_uiState.value.config)
        }
    }

    override fun onCleared() {
        flushPendingSave()
        super.onCleared()
    }

    companion object {
        private const val AUTO_REPROBE_COOLDOWN_MS = 3_000L
        private const val OPACITY_SAVE_DEBOUNCE_MS = 180L

        fun factory(context: Context): ViewModelProvider.Factory {
            val appContext = context.applicationContext
            return object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return MainViewModel(SettingsRepository(appContext)) as T
                }
            }
        }
    }
}
