package com.focuslock.data.session

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.notification.SessionNotificationManager
import com.focuslock.service.overlay.BlockingOverlayService
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.vpn.FocusVpnService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.sync.Mutex
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SessionRuntimeController @Inject constructor(
    @ApplicationContext private val context: Context,
    private val notificationManager: SessionNotificationManager,
    private val enforcementStateStore: SessionEnforcementStateStore
) {

    fun ensureRequiredProtectionReady() {
        val missing = buildList {
            if (!PermissionChecker.isUsageAccessGranted(context)) add("usage_access")
            if (!PermissionChecker.isOverlayPermissionGranted(context)) add("overlay")
            if (!PermissionChecker.isDeviceAdminEnabled(context)) add("device_admin")
            if (!PermissionChecker.isVpnPermissionGranted(context)) add("vpn")
        }
        if (missing.isNotEmpty()) {
            throw IllegalStateException("Required protection permissions missing: ${missing.joinToString(",")}")
        }
    }

    fun startRuntime(remainingMillis: Long) {
        enforcementStateStore.setSessionActive(true)
        enforcementStateStore.anchorMonotonicDeadline(
            durationMillis = remainingMillis,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            bootCount = currentBootCount(context)
        )
        notificationManager.updateNotification(remainingMillis)

        if (PermissionChecker.isVpnPermissionGranted(context)) {
            startVpnFgsSafely(context, notifyOnFailure = true)
        } else {
            Timber.w("SessionRuntimeController: VPN permission missing at startRuntime; notifying repair")
            PermissionWatchdogService.postCriticalRepairNotification(context)
        }

        PermissionWatchdogService.start(context)
    }

    fun refreshMonotonicDeadline(remainingMillis: Long) {
        enforcementStateStore.refreshMonotonicDeadline(
            durationMillis = remainingMillis,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            bootCount = currentBootCount(context)
        )
    }

    fun stopRuntime() {
        enforcementStateStore.setSessionActive(false)
        enforcementStateStore.clearMonotonicDeadline()
        context.stopService(Intent(context, FocusVpnService::class.java))
        context.stopService(Intent(context, BlockingOverlayService::class.java))
        PermissionWatchdogService.stop(context)
        PermissionEnforcementService.stop(context)
        notificationManager.cancelNotification()
    }

    companion object {
        // Coordinates session activation and worker teardown so an old worker cannot stop a new session's services.
        internal val sessionLifecycleMutex = Mutex()

        internal fun currentBootCount(context: Context): Int = runCatching {
            android.provider.Settings.Global.getInt(
                context.contentResolver,
                android.provider.Settings.Global.BOOT_COUNT,
                -1
            )
        }.getOrDefault(-1)

        private fun startVpnFgsSafely(context: Context, notifyOnFailure: Boolean): Boolean {
            return try {
                ContextCompat.startForegroundService(context, Intent(context, FocusVpnService::class.java))
                true
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    Timber.w(e, "SessionRuntimeController: FocusVpnService FGS rejected on Android 12+")
                } else {
                    Timber.w(e, "SessionRuntimeController: FocusVpnService start failed")
                }
                if (notifyOnFailure) {
                    PermissionWatchdogService.postCriticalRepairNotification(context)
                }
                false
            }
        }

        internal fun startBlockingOverlay(
            context: Context,
            matchedTerm: String,
            blockReason: String,
            remainingMillis: Long
        ): Boolean {
            val intent = Intent(context, BlockingOverlayService::class.java).apply {
                action = BlockingOverlayService.ACTION_SHOW_OVERLAY
                putExtra(BlockingOverlayService.EXTRA_MATCHED_TERM, matchedTerm)
                putExtra(BlockingOverlayService.EXTRA_BLOCK_REASON, blockReason)
                putExtra(BlockingOverlayService.EXTRA_TIME_REMAINING, remainingMillis)
            }
            return try {
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Timber.w(e, "SessionRuntimeController: BlockingOverlayService FGS start failed")
                false
            }
        }

        /** Eligible-context retry when VPN permission is granted but FocusVpnService failed to start from background. */
        fun retryVpnIfPermitted(context: Context) {
            if (!FocusVpnService.isVpnRunning && PermissionChecker.isVpnPermissionGranted(context)) {
                startVpnFgsSafely(context, notifyOnFailure = true)
            }
        }

        /** Recover both FocusVpnService and PermissionWatchdogService during an active session (e.g. post-update). */
        fun retryActiveServicesIfNeeded(context: Context) {
            retryVpnIfPermitted(context)
            if (!PermissionWatchdogService.isWatchdogRunning || !PermissionWatchdogService.isPollingActive) {
                PermissionWatchdogService.start(context)
            }
        }
    }
}
