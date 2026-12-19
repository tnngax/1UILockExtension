package com.example.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GppBad
import androidx.compose.material.icons.rounded.GppMaybe
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.RestartAlt
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.EnvironmentInfo

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LockBlurScreen(
    uiState: MainUiState,
    onToggleClockBlur: (Boolean) -> Unit,
    onOpacityChange: (Float) -> Unit,
    onClockDateOnTopChange: (Boolean) -> Unit,
    onToggleWidgetBlur: (Boolean) -> Unit,
    onWidgetOpacityChange: (Float) -> Unit,
    onToggleMusicBlur: (Boolean) -> Unit,
    onMusicOpacityChange: (Float) -> Unit,
    onToggleNotificationBlur: (Boolean) -> Unit,
    onNotificationOpacityChange: (Float) -> Unit,
    onToggleShortcutBlur: (Boolean) -> Unit,
    onShortcutOpacityChange: (Float) -> Unit,
    onOpacityChangeFinished: () -> Unit,
    onRecheckModuleStatus: () -> Unit,
    onConsumeStatusMessage: () -> Unit,
    onRestartSystemUi: () -> Unit,
    onConsumeRestartResult: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val snackbarHostState = remember { SnackbarHostState() }
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    var showRestartDialog by remember { mutableStateOf(false) }

    val activeMessage = stringResource(R.string.status_recheck_active_toast)
    val needsRootMessage = stringResource(R.string.status_recheck_needs_root_toast)
    val needsXposedMessage = stringResource(R.string.status_recheck_needs_xposed_toast)
    val inactiveMessage = stringResource(R.string.status_recheck_inactive_toast)

    val pendingStatus = uiState.pendingStatusMessage
    LaunchedEffect(pendingStatus) {
        if (pendingStatus == null || pendingStatus == ModuleStatus.Checking) return@LaunchedEffect
        val message = when (pendingStatus) {
            ModuleStatus.Active -> activeMessage
            ModuleStatus.NeedsRoot -> needsRootMessage
            ModuleStatus.NeedsXposed -> needsXposedMessage
            ModuleStatus.Inactive -> inactiveMessage
            ModuleStatus.Checking -> return@LaunchedEffect
        }
        onConsumeStatusMessage()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            duration = SnackbarDuration.Short,
        )
    }

    val restartSuccessMessage = stringResource(R.string.restart_systemui_success)
    val restartFailedMessage = stringResource(R.string.restart_systemui_failed)
    val pendingRestart = uiState.pendingRestartResult
    LaunchedEffect(pendingRestart) {
        if (pendingRestart == null) return@LaunchedEffect
        val message = when (pendingRestart) {
            SystemUiRestartResult.Success -> restartSuccessMessage
            SystemUiRestartResult.Failed -> restartFailedMessage
        }
        onConsumeRestartResult()
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            duration = SnackbarDuration.Short,
        )
    }

    if (showRestartDialog) {
        AlertDialog(
            onDismissRequest = { showRestartDialog = false },
            icon = {
                Icon(
                    imageVector = Icons.Rounded.RestartAlt,
                    contentDescription = null,
                )
            },
            title = {
                Text(text = stringResource(R.string.restart_systemui_dialog_title))
            },
            text = {
                Text(text = stringResource(R.string.restart_systemui_dialog_message))
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showRestartDialog = false
                        onRestartSystemUi()
                    },
                    modifier = Modifier.testTag("confirm_restart_systemui_button"),
                ) {
                    Text(text = stringResource(R.string.restart_systemui_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRestartDialog = false },
                    modifier = Modifier.testTag("cancel_restart_systemui_button"),
                ) {
                    Text(text = stringResource(R.string.action_cancel))
                }
            },
        )
    }

    val isModuleFullyActive = uiState.moduleStatus == ModuleStatus.Active

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            LargeTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        maxLines = 1,
                    )
                },
                actions = {
                    IconButton(
                        onClick = { showRestartDialog = true },
                        enabled = isModuleFullyActive && !uiState.isRestartingSystemUi,
                        colors = IconButtonDefaults.iconButtonColors(
                            contentColor = MaterialTheme.colorScheme.onSurface,
                            disabledContentColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
                        ),
                        modifier = Modifier.testTag("restart_systemui_button"),
                    ) {
                        if (uiState.isRestartingSystemUi) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.RestartAlt,
                                contentDescription = stringResource(R.string.cd_restart_systemui),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                    }
                },
                colors = TopAppBarDefaults.largeTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    scrolledContainerColor = MaterialTheme.colorScheme.surfaceContainer,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                ),
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
            contentPadding = PaddingValues(
                start = 20.dp,
                end = 20.dp,
                top = 8.dp,
                bottom = 32.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            item(key = "status") {
                ModuleStatusCard(
                    status = uiState.moduleStatus,
                    envInfo = uiState.envInfo,
                    isProbingEnv = uiState.isProbingEnv,
                    onRecheck = onRecheckModuleStatus,
                    modifier = Modifier.widthIn(max = 600.dp),
                )
            }
            item(key = "active_hooks") {
                ActiveHooksSection(
                    config = uiState.config,
                    enabled = isModuleFullyActive,
                    onToggleClockBlur = onToggleClockBlur,
                    onClockOpacityChange = onOpacityChange,
                    onClockDateOnTopChange = onClockDateOnTopChange,
                    onToggleWidgetBlur = onToggleWidgetBlur,
                    onWidgetOpacityChange = onWidgetOpacityChange,
                    onToggleMusicBlur = onToggleMusicBlur,
                    onMusicOpacityChange = onMusicOpacityChange,
                    onToggleNotificationBlur = onToggleNotificationBlur,
                    onNotificationOpacityChange = onNotificationOpacityChange,
                    onToggleShortcutBlur = onToggleShortcutBlur,
                    onShortcutOpacityChange = onShortcutOpacityChange,
                    onOpacityChangeFinished = onOpacityChangeFinished,
                    modifier = Modifier.widthIn(max = 600.dp),
                )
            }
        }
    }
}

@Composable
private fun ModuleStatusCard(
    status: ModuleStatus,
    envInfo: EnvironmentInfo?,
    isProbingEnv: Boolean,
    onRecheck: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val targetContainerColor = when (status) {
        ModuleStatus.Checking -> MaterialTheme.colorScheme.surfaceContainerHigh
        ModuleStatus.Active -> MaterialTheme.colorScheme.primaryContainer
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> MaterialTheme.colorScheme.tertiaryContainer
        ModuleStatus.Inactive -> MaterialTheme.colorScheme.errorContainer
    }
    val targetContentColor = when (status) {
        ModuleStatus.Checking -> MaterialTheme.colorScheme.onSurface
        ModuleStatus.Active -> MaterialTheme.colorScheme.onPrimaryContainer
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> MaterialTheme.colorScheme.onTertiaryContainer
        ModuleStatus.Inactive -> MaterialTheme.colorScheme.onErrorContainer
    }

    val containerColor by animateColorAsState(
        targetValue = targetContainerColor,
        label = "status_container",
    )
    val contentColor by animateColorAsState(
        targetValue = targetContentColor,
        label = "status_content",
    )

    val statusTitle = when (status) {
        ModuleStatus.Checking -> stringResource(R.string.status_checking_title)
        ModuleStatus.Active -> stringResource(R.string.status_active_title)
        ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> stringResource(R.string.status_needs_setup_title)
        ModuleStatus.Inactive -> stringResource(R.string.status_inactive_title)
    }
    val statusBody = resolveStatusBody(status, envInfo)
    val showRecheckButton = status == ModuleStatus.NeedsRoot ||
        status == ModuleStatus.NeedsXposed ||
        status == ModuleStatus.Inactive

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("module_status_card"),
        shape = MaterialTheme.shapes.extraLarge,
        color = containerColor,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(contentColor.copy(alpha = 0.14f)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (status == ModuleStatus.Checking) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(20.dp),
                            strokeWidth = 2.2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    } else {
                        val statusIcon = when (status) {
                            ModuleStatus.Active -> Icons.Rounded.VerifiedUser
                            ModuleStatus.NeedsRoot, ModuleStatus.NeedsXposed -> Icons.Rounded.GppMaybe
                            ModuleStatus.Inactive -> Icons.Rounded.GppBad
                            ModuleStatus.Checking -> Icons.Rounded.VerifiedUser
                        }
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = stringResource(R.string.cd_status_icon),
                            tint = contentColor,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                Spacer(modifier = Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = statusTitle,
                        style = MaterialTheme.typography.titleMedium,
                        color = contentColor,
                        modifier = Modifier.testTag("module_status_title"),
                    )
                    if (statusBody != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = statusBody,
                            style = MaterialTheme.typography.bodySmall,
                            color = contentColor.copy(alpha = 0.88f),
                            modifier = Modifier.testTag("module_status_body"),
                        )
                    }
                }
            }

            AnimatedVisibility(visible = showRecheckButton) {
                Column {
                    Spacer(modifier = Modifier.height(14.dp))
                    FilledTonalButton(
                        onClick = onRecheck,
                        enabled = !isProbingEnv,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("recheck_status_button"),
                        shape = RoundedCornerShape(14.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = contentColor.copy(alpha = 0.14f),
                            contentColor = contentColor,
                            disabledContainerColor = contentColor.copy(alpha = 0.08f),
                            disabledContentColor = contentColor.copy(alpha = 0.6f),
                        ),
                    ) {
                        if (isProbingEnv) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = contentColor.copy(alpha = 0.7f),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Rounded.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.status_recheck_button),
                            style = MaterialTheme.typography.labelLarge,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun resolveStatusBody(
    status: ModuleStatus,
    envInfo: EnvironmentInfo?,
): String? = when (status) {
    ModuleStatus.Checking -> null
    ModuleStatus.NeedsRoot -> {
        val prompt = stringResource(R.string.status_needs_root_body)
        val xposedText = envInfo?.xposed?.format()
        if (xposedText != null) {
            stringResource(R.string.status_active_env_format, xposedText, prompt)
        } else {
            prompt
        }
    }
    ModuleStatus.NeedsXposed -> {
        val prompt = stringResource(R.string.status_needs_xposed_body)
        val rootText = envInfo?.root?.format()
        if (rootText != null) {
            stringResource(R.string.status_active_env_format, rootText, prompt)
        } else {
            prompt
        }
    }
    ModuleStatus.Inactive -> stringResource(R.string.status_inactive_body)
    ModuleStatus.Active -> {
        val rootText = envInfo?.root?.format()
        val xposedText = envInfo?.xposed?.format()
        when {
            rootText != null && xposedText != null ->
                stringResource(R.string.status_active_env_format, rootText, xposedText)
            rootText != null ->
                stringResource(
                    R.string.status_active_env_format,
                    rootText,
                    stringResource(R.string.status_xposed_unknown),
                )
            xposedText != null ->
                stringResource(
                    R.string.status_active_env_format,
                    stringResource(R.string.status_root_unknown),
                    xposedText,
                )
            else -> stringResource(R.string.status_active_unknown)
        }
    }
}

