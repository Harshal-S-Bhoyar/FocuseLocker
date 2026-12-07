package com.focuslock.worker

import android.app.ForegroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.focuslock.data.repository.SessionRepository
import com.focuslock.di.BlockingServiceEntryPoint
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.notification.SessionNotificationManager
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Periodic worker that checks active session expiry, updates the ongoing notification,
 * and verifies all 4 critical enforcement permissions in one wakeup window.
 */
@HiltWorker
class SessionTimerWorker @AssistedInject constructor(
    @Assisted private val context: Context,
    @Assisted workerParams: WorkerParameters,
    private val sessionRepository: SessionRepository,
    private val deactivateSessionUseCase: DeactivateSessionUseCase,
    private val notificationManager: SessionNotificationManager
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val session = sessionRepository.getActiveSessionSync()

        when (val decision = SessionWorkerDecision.evaluate(session?.expiresAt, System.currentTimeMillis())) {
            SessionWorkerDecision.NoActiveSession -> notificationManager.cancelNotification()
            SessionWorkerDecision.Expired -> {
                session?.let { deactivateSessionUseCase(it.id, SessionStatus.COMPLETED) }
                notificationManager.cancelNotification()
            }
            is SessionWorkerDecision.Active -> {
                try {
                    setForeground(notificationManager.getForegroundInfo(decision.remainingMillis))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                        Timber.w(e, "SessionTimerWorker: setForeground rejected on Android 12+")
                    } else {
                        Timber.w(e, "SessionTimerWorker: setForeground failed")
                    }
                    PermissionWatchdogService.postCriticalRepairNotification(context)
                }
                val afterForeground = sessionRepository.getActiveSessionSync()
                if (afterForeground == null) {
                    notificationManager.cancelNotification()
                    return@withContext Result.success()
                }
                if (afterForeground.expiresAt <= System.currentTimeMillis()) {
                    deactivateSessionUseCase(afterForeground.id, SessionStatus.COMPLETED)
                    notificationManager.cancelNotification()
                    return@withContext Result.success()
                }
                notificationManager.updateNotification(decision.remainingMillis)

                // Recover VPN or Watchdog if background start failed earlier (Worker holds FGS exemption now).
                com.focuslock.data.session.SessionRuntimeController.retryActiveServicesIfNeeded(context)
                com.focuslock.data.session.SessionRuntimeController.sessionLifecycleMutex.withLock {
                    val afterRetry = sessionRepository.getActiveSessionSync()
                    if (afterRetry == null) {
                        context.stopService(android.content.Intent(context, com.focuslock.service.vpn.FocusVpnService::class.java))
                        PermissionWatchdogService.stop(context)
                        notificationManager.cancelNotification()
                        return@withContext Result.success()
                    }
                    if (afterRetry.expiresAt <= System.currentTimeMillis()) {
                        deactivateSessionUseCase(afterRetry.id, SessionStatus.COMPLETED)
                        notificationManager.cancelNotification()
                        return@withContext Result.success()
                    }
                }

                val allCriticalOk = PermissionChecker.areAllCriticalPermissionsGranted(context)
                val overlayOk = PermissionChecker.isOverlayPermissionGranted(context)

                val stateStore = runCatching {
                    EntryPointAccessors.fromApplication(
                        context.applicationContext,
                        BlockingServiceEntryPoint::class.java
                    ).sessionEnforcementStateStore()
                }.getOrNull()
                val nowMs = System.currentTimeMillis()
                val isRepairGraceOrUi = stateStore != null && (
                    stateStore.isRepairUiForeground() ||
                        ForegroundPolicyEvaluator.isRepairGraceActive(nowMs, stateStore.getRepairGraceUntilMs())
                    )

                if (!allCriticalOk && overlayOk && !isRepairGraceOrUi) {
                    val latestSession = sessionRepository.getActiveSessionSync()
                    if (latestSession != null && latestSession.expiresAt > System.currentTimeMillis()) {
                        PermissionEnforcementService.start(context, requireActiveSession = true)
                    }
                } else if (!allCriticalOk && !overlayOk) {
                    PermissionWatchdogService.postCriticalRepairNotification(context)
                }
            }
        }

        Result.success()
    }
}
