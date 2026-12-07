package com.focuslock.ui.session

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.focuslock.R
import com.focuslock.data.local.entity.ScheduleWindowEntity
import com.focuslock.ui.overlay.PermissionRepairActivity
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.ui.common.CyberpunkLoadingIndicator
import com.focuslock.ui.components.PrimaryButton
import com.focuslock.ui.theme.CustomIcons
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ActiveSessionScreen(
    onNavigateToSessionComplete: () -> Unit,
    onNavigateToUnlockRequest: () -> Unit,
    viewModel: ActiveSessionViewModel = hiltViewModel()
) {
    val protectionStatus by viewModel.protectionStatus.collectAsStateWithLifecycle()
    val unlockInfo by viewModel.activeUnlockInfo.collectAsStateWithLifecycle()
    val sessionActive by viewModel.sessionActive.collectAsStateWithLifecycle()
    val scheduleEnabled by viewModel.scheduleEnabled.collectAsStateWithLifecycle()
    val scheduleWindows by viewModel.scheduleWindows.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isWaitingForSchedule = sessionActive == false && scheduleEnabled == true
    val currentSessionActive by rememberUpdatedState(sessionActive)

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshProtectionStatus()
                if (currentSessionActive == true) {
                    com.focuslock.data.session.SessionRuntimeController.retryActiveServicesIfNeeded(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(sessionActive, scheduleEnabled) {
        if (sessionActive == false && scheduleEnabled == false) {
            onNavigateToSessionComplete()
        }
    }

    LaunchedEffect(sessionActive) {
        if (sessionActive == true) {
            com.focuslock.data.session.SessionRuntimeController.retryActiveServicesIfNeeded(context)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        stringResource(
                            if (isWaitingForSchedule) R.string.schedule_confirm_title
                            else R.string.active_session_title
                        ),
                        fontWeight = FontWeight.SemiBold
                    )
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        },
        containerColor = MaterialTheme.colorScheme.background
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            if (isWaitingForSchedule) {
                Text(
                    text = stringResource(R.string.active_session_next_window_in),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )

                Spacer(modifier = Modifier.height(8.dp))

                ScheduledWindowCountdown(
                    windows = scheduleWindows,
                    viewModel = viewModel
                )
            } else {
                Text(
                    text = stringResource(R.string.active_session_time_remaining),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontWeight = FontWeight.Medium
                )

                Spacer(modifier = Modifier.height(8.dp))

                SessionCountdownText(
                    viewModel = viewModel
                )
            }

            Spacer(modifier = Modifier.height(32.dp))

            if (protectionStatus.privateDnsActive) {
                PrivateDnsWarningBanner(
                    onDisableClick = { viewModel.onDisablePrivateDnsClick(context) }
                )
                Spacer(modifier = Modifier.height(16.dp))
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                ),
                elevation = CardDefaults.cardElevation(0.dp)
            ) {
                Column(
                    modifier = Modifier.padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    StatusRow(
                        label = stringResource(R.string.active_session_vpn_permission),
                        isActive = protectionStatus.vpnPermissionGranted
                    )
                    StatusRow(
                        label = stringResource(R.string.active_session_usage_access),
                        isActive = protectionStatus.usageStatsGranted
                    )
                    StatusRow(
                        label = stringResource(R.string.active_session_overlay_permission),
                        isActive = protectionStatus.overlayPermissionGranted
                    )
                    StatusRow(
                        label = stringResource(R.string.active_session_uninstall_protection),
                        isActive = protectionStatus.deviceAdminEnabled
                    )
                    StatusRow(
                        label = stringResource(R.string.active_session_battery_unrestricted),
                        isActive = protectionStatus.batteryOptimizationIgnored,
                        onClick = { viewModel.onBatteryOptimizationClick(context) }
                    )
                }
            }

            val needsRepair = !protectionStatus.usageStatsGranted ||
                !protectionStatus.overlayPermissionGranted ||
                !protectionStatus.vpnPermissionGranted ||
                !protectionStatus.deviceAdminEnabled
            if (needsRepair) {
                Spacer(modifier = Modifier.height(16.dp))
                Button(
                    onClick = { context.startActivity(PermissionRepairActivity.createIntent(context)) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.enforcement_overlay_enable))
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            if (unlockInfo?.status == UnlockRequestStatus.COOLDOWN) {
                val endsAt = unlockInfo?.cooldownEndsAt ?: 0L
                CooldownCountdownCard(
                    endsAt = endsAt,
                    onCooldownFinished = { viewModel.completeCooldownAndKillSession() }
                )
            }

            PrimaryButton(
                label = stringResource(R.string.active_session_request_unlock).uppercase(),
                onClick = onNavigateToUnlockRequest
            )
        }
    }
}

@Composable
private fun PrivateDnsWarningBanner(onDisableClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer
        )
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Default.Warning,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(20.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.active_session_private_dns_warning),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Button(
                onClick = onDisableClick,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(stringResource(R.string.active_session_disable_private_dns))
            }
        }
    }
}

@Composable
private fun SessionCountdownText(
    viewModel: ActiveSessionViewModel
) {
    val remainingTimeMillis by viewModel.remainingTimeMillis.collectAsStateWithLifecycle()

    if (remainingTimeMillis == -1L) {
        CyberpunkLoadingIndicator(
            modifier = Modifier
                .fillMaxWidth()
                .height(60.dp)
                .padding(horizontal = 32.dp, vertical = 16.dp)
        )
    } else {
        Text(
            text = formatTime(remainingTimeMillis),
            fontSize = MaterialTheme.typography.displayLarge.fontSize,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
private fun ScheduledWindowCountdown(
    windows: List<ScheduleWindowEntity>,
    viewModel: ActiveSessionViewModel
) {
    var refreshTick by remember { mutableIntStateOf(0) }
    val dueNow = remember(windows, refreshTick) { viewModel.dueScheduledWindow(windows) }
    val nextStart = remember(windows, refreshTick, dueNow) {
        if (dueNow == null) viewModel.nextScheduledWindow(windows) else null
    }
    val displayWindow = dueNow?.first ?: nextStart?.window
    if (displayWindow == null) {
        Text(
            text = stringResource(R.string.active_session_no_windows),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center
        )
        return
    }

    var remainingMillis by remember(dueNow?.second, nextStart?.startEpochMillis) {
        mutableLongStateOf(
            if (dueNow != null) 0L
            else maxOf(0L, nextStart!!.startEpochMillis - System.currentTimeMillis())
        )
    }

    LaunchedEffect(dueNow?.second, nextStart?.startEpochMillis) {
        if (dueNow == null && nextStart != null) {
            while (isActive && remainingMillis > 0L) {
                delay(1000L)
                remainingMillis = maxOf(0L, nextStart.startEpochMillis - System.currentTimeMillis())
            }
        }
        val endEpochMillis = dueNow?.second ?: viewModel.scheduledOccurrenceEndMillis(nextStart!!)
        while (isActive && System.currentTimeMillis() < endEpochMillis) {
            viewModel.triggerScheduleCheck()
            delay(5_000L)
        }
        if (isActive) {
            refreshTick++
        }
    }

    Text(
        text = formatTime(remainingMillis),
        fontSize = MaterialTheme.typography.displayLarge.fontSize,
        fontWeight = FontWeight.Bold,
        color = MaterialTheme.colorScheme.onBackground,
        textAlign = TextAlign.Center
    )
    Spacer(modifier = Modifier.height(6.dp))
    Text(
        text = stringResource(
            R.string.active_session_next_window_at,
            viewModel.formatScheduleWindow(displayWindow)
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center
    )
}

@Composable
private fun CooldownCountdownCard(
    endsAt: Long,
    onCooldownFinished: () -> Unit
) {
    var cooldownRemainingMillis by remember(endsAt) {
        mutableLongStateOf(maxOf(0L, endsAt - System.currentTimeMillis()))
    }

    LaunchedEffect(endsAt) {
        while (cooldownRemainingMillis > 0L) {
            delay(1000L)
            cooldownRemainingMillis = maxOf(0L, endsAt - System.currentTimeMillis())
        }
        if (endsAt > 0L && cooldownRemainingMillis <= 0L) {
            onCooldownFinished()
        }
    }

    if (endsAt > 0L) {
        val minutes = (cooldownRemainingMillis / 1000) / 60
        val seconds = (cooldownRemainingMillis / 1000) % 60
        val countdownText = String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
            ),
            elevation = CardDefaults.cardElevation(0.dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = CustomIcons.HourglassEmpty,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(32.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = stringResource(R.string.active_session_cooldown_active),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = countdownText,
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }

        Spacer(modifier = Modifier.height(24.dp))
    }
}

private fun formatTime(millis: Long): String {
    val totalSeconds = millis / 1000
    val days = totalSeconds / 86400
    val hours = (totalSeconds % 86400) / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60

    return when {
        days > 0 -> String.format(Locale.getDefault(), "%dd %02d:%02d:%02d", days, hours, minutes, seconds)
        hours > 0 -> String.format(Locale.getDefault(), "%02d:%02d:%02d", hours, minutes, seconds)
        else -> String.format(Locale.getDefault(), "%02d:%02d", minutes, seconds)
    }
}

@Composable
private fun StatusRow(label: String, isActive: Boolean, onClick: (() -> Unit)? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = if (onClick != null) Modifier.clickable { onClick() } else Modifier
    ) {
        Icon(
            imageVector = if (isActive) Icons.Default.CheckCircle else Icons.Default.Warning,
            contentDescription = stringResource(if (isActive) R.string.status_active else R.string.status_inactive),
            tint = if (isActive) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(20.dp)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            fontWeight = FontWeight.Medium
        )
    }
}
