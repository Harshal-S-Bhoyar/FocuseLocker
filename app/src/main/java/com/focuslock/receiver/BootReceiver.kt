package com.focuslock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Process
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.SessionStatus
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * BootReceiver intercepts system boot/replace intents.
 * When the device restarts, it checks for an active FocusLock session
 * and recovers WorkManager timers, VPN/watchdog runtime, and permission enforcement.
 */
@AndroidEntryPoint
class BootReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "RCV_BOOT"
        private const val ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON"
    }

    private fun isRearmAction(action: String?): Boolean = action == Intent.ACTION_BOOT_COMPLETED ||
        action == Intent.ACTION_LOCKED_BOOT_COMPLETED ||
        action == ACTION_QUICKBOOT_POWERON ||
        action == Intent.ACTION_MY_PACKAGE_REPLACED

    @Inject
    lateinit var sessionRepository: SessionRepository

    @Inject
    lateinit var workScheduler: WorkScheduler

    @Inject
    lateinit var sessionRuntimeController: SessionRuntimeController

    var ioDispatcher: CoroutineDispatcher = Dispatchers.IO

    override fun onReceive(context: Context, intent: Intent) {
        Timber.tag(TAG).d("onReceive: Intercepted intent with action ${intent.action}")
        // ponytail: accept SYSTEM_UID and own process; also guard Android 14+ non-protected QUICKBOOT sender UID
        val callingUid = Binder.getCallingUid()
        if (callingUid != Process.SYSTEM_UID && callingUid != Process.myUid()) {
            Timber.tag(TAG).w("Blocked non-system caller uid=%d", callingUid)
            return
        }
        if (android.os.Build.VERSION.SDK_INT >= 34 && intent.action == ACTION_QUICKBOOT_POWERON) {
            val senderUid = resolveQuickbootSenderUid()
            if (senderUid < 0) {
                Timber.tag(TAG).w("Quickboot broadcast missing sender UID; proceeding with rearms only")
            } else if (senderUid != Process.SYSTEM_UID && senderUid != Process.myUid()) {
                Timber.tag(TAG).w("Blocked non-system quickboot sender uid=%d", senderUid)
                return
            }
        }
        processBootIntent(context, intent)
    }

    @androidx.annotation.RequiresApi(34)
    internal fun resolveQuickbootSenderUid(): Int = getSentFromUid()

    internal fun processBootIntent(context: Context?, intent: Intent?) {
        val action = intent?.action
        if (context == null || !isRearmAction(action)) {
            return
        }
        runCatching { workScheduler.scheduleScheduleChecks() }
            .onFailure { Timber.tag(TAG).e(it, "Failed to schedule periodic checks on %s", action) }
        if (action == Intent.ACTION_LOCKED_BOOT_COMPLETED) {
            // Device-encrypted storage only before user unlock; defer Room session recovery until BOOT_COMPLETED.
            Timber.tag(TAG).d("Rearm deferred on %s", action)
            return
        }
        Timber.tag(TAG).d("Recovering timers/runtime on %s", action)

        val pendingResult = goAsync()
        val receiverScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        receiverScope.launch {
            try {
                try {
                    if (!workScheduler.scheduleNextWindowAlarm()) {
                        Timber.tag(TAG).w("Next window alarm could not arm on %s; triggering immediate check", action)
                        runCatching { workScheduler.triggerScheduleCheckNow() }
                            .onFailure { Timber.tag(TAG).e(it, "Immediate schedule check trigger failed") }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).w(e, "Failed to rearm next window alarm on %s; triggering immediate check", action)
                    runCatching { workScheduler.triggerScheduleCheckNow() }
                        .onFailure { Timber.tag(TAG).e(it, "Immediate schedule check trigger failed") }
                }
                val session = sessionRepository.getActiveSessionSync()
                var isActiveSession = false
                val expiresAt = session?.expiresAt
                if (expiresAt != null) {
                    val remainingMillis = expiresAt - System.currentTimeMillis()
                    if (remainingMillis > 0) {
                        Timber.tag(TAG).d("Active session found. Recovering timers and notification.")
                        workScheduler.scheduleSessionTimers(expiresAt)
                        sessionRuntimeController.startRuntime(remainingMillis)
                        isActiveSession = true
                    } else {
                        Timber.tag(TAG).d("Session expired while device was off.")
                        runCatching { workScheduler.cancelSessionTimers() }
                            .onFailure { Timber.tag(TAG).e(it, "Failed to cancel expired session timers") }
                        runCatching { sessionRepository.endSession(session.id, SessionStatus.COMPLETED) }
                            .onFailure { Timber.tag(TAG).e(it, "Failed to mark expired session completed") }
                        runCatching { sessionRuntimeController.stopRuntime() }
                            .onFailure { Timber.tag(TAG).e(it, "Failed to stop expired session runtime") }
                    }
                }

                if (isActiveSession) {
                    val usageAccessOk = PermissionChecker.isUsageAccessGranted(context)
                    val overlayOk = PermissionChecker.isOverlayPermissionGranted(context)
                    val deviceAdminOk = PermissionChecker.isDeviceAdminEnabled(context)
                    val vpnOk = PermissionChecker.isVpnPermissionGranted(context)
                    val allCriticalOk = usageAccessOk && overlayOk && deviceAdminOk && vpnOk

                    if (!allCriticalOk) {
                        Timber.tag(TAG).w("Critical permissions missing after boot! usage=$usageAccessOk overlay=$overlayOk admin=$deviceAdminOk vpn=$vpnOk")
                        if (overlayOk) {
                            PermissionEnforcementService.start(context)
                        } else {
                            PermissionWatchdogService.postCriticalRepairNotification(context)
                        }
                    }
                } else {
                    Timber.tag(TAG).d("No active session after boot, skipping watchdog start.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Error recovering session on boot")
                PermissionWatchdogService.postCriticalRepairNotification(context)
            } finally {
                receiverScope.cancel()
                runCatching { pendingResult.finish() }
            }
        }
    }
}
