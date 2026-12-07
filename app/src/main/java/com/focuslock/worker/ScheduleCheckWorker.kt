package com.focuslock.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.WorkerParameters
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.worker.ScheduleAlarmScheduler
import com.focuslock.domain.usecase.ActivateSessionUseCase
import com.focuslock.domain.usecase.ActivationResult
import com.focuslock.domain.usecase.ScheduleEngine
import com.focuslock.notification.SessionNotificationManager
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.util.PermissionChecker
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale

@HiltWorker
class ScheduleCheckWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val scheduleRepository: ScheduleRepository,
    private val scheduleEngine: ScheduleEngine,
    private val activateSessionUseCase: ActivateSessionUseCase,
    private val notificationManager: SessionNotificationManager,
    private val scheduleAlarmScheduler: ScheduleAlarmScheduler
) : CoroutineWorker(context, workerParams) {

    companion object {
        const val WORK_NAME = "schedule_check_work"
        const val LIVE_RETRY_SUPPRESS_MILLIS = 5L * 60L * 1000L

        @Volatile internal var lastLiveWinsKey: String? = null
        @Volatile internal var lastLiveWinsAtMillis: Long = 0L
        @Volatile internal var lastPermissionEnforcementKey: String? = null
        @Volatile internal var clockMillis: () -> Long = { System.currentTimeMillis() }
        @Volatile internal var clockDateTime: () -> LocalDateTime = { LocalDateTime.now() }

        internal fun resetBackoffForTest() {
            lastLiveWinsKey = null
            lastLiveWinsAtMillis = 0L
            lastPermissionEnforcementKey = null
            clockMillis = { System.currentTimeMillis() }
            clockDateTime = { LocalDateTime.now() }
        }
    }

    override suspend fun getForegroundInfo(): ForegroundInfo =
        notificationManager.getScheduleCheckForegroundInfo()

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        if (runAttemptCount >= 5) {
            Timber.e("ScheduleCheckWorker: max retries (%d) exceeded, failing", runAttemptCount)
            return@withContext Result.failure()
        }
        try {
            val passed = runCheck(clockDateTime(), clockDateTime)
            if (passed) Result.success() else Result.retry()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Success used to swallow every failure (DB, activation, alarm). Retry is the
            // only signal WorkManager can act on.
            Timber.e(e, "ScheduleCheckWorker: check failed, retrying")
            Result.retry()
        }
    }

    internal suspend fun runCheck(
        now: LocalDateTime,
        nowProvider: () -> LocalDateTime = { now }
    ): Boolean {
        val weekdayIso = now.dayOfWeek.value
        val minutesNow = now.hour * 60 + now.minute
        val today = now.toLocalDate()
        if (!scheduleRepository.isScheduleEnabledSync()) {
            Timber.d("ScheduleCheckWorker: schedule paused, skipping.")
            return true
        }
        // Occurrence key computed before the permission gate so permission-dead
        // ticks can back off per occurrence. Enabled gate stays first.
        val windows = scheduleRepository.withScheduleLock {
            if (!scheduleRepository.isScheduleEnabledSync()) {
                return@withScheduleLock null
            }
            val currentWindows = scheduleRepository.getWindowsSync()
            runCatching { scheduleAlarmScheduler.scheduleNext(currentWindows, now) }
                .onFailure { Timber.e(it, "ScheduleCheckWorker: alarm reschedule failed") }
            currentWindows
        } ?: run {
            Timber.d("ScheduleCheckWorker: schedule paused before alarm reschedule, skipping.")
            return true
        }
        val usageAccessOk = PermissionChecker.isUsageAccessGranted(applicationContext)
        val overlayOk = PermissionChecker.isOverlayPermissionGranted(applicationContext)
        val deviceAdminOk = PermissionChecker.isDeviceAdminEnabled(applicationContext)
        val vpnOk = PermissionChecker.isVpnPermissionGranted(applicationContext)
        val permissionsOk = usageAccessOk && overlayOk && deviceAdminOk && vpnOk
        // Clear the dedupe key on recovery, or a second loss in the same occurrence
        // never re-posts.
        if (permissionsOk) lastPermissionEnforcementKey = null
        val due = scheduleEngine.dueWindow(windows, weekdayIso, minutesNow)
        val occurrenceKey = if (due == null) "idle:$today" else scheduleEngine.occurrenceKey(due, weekdayIso, today)
        if (!permissionsOk) {
            if (lastPermissionEnforcementKey == occurrenceKey) {
                Timber.d("ScheduleCheckWorker: enforcement already started for $occurrenceKey, skipping.")
                return true
            }
            Timber.w("ScheduleCheckWorker: permissions lost (usageAccess=$usageAccessOk overlay=$overlayOk deviceAdmin=$deviceAdminOk vpn=$vpnOk), routing to repair; skipping activation.")
            val dispatched = PermissionEnforcementService.start(applicationContext)
            if (dispatched) {
                lastPermissionEnforcementKey = occurrenceKey
            } else {
                Timber.w("ScheduleCheckWorker: repair dispatch failed for $occurrenceKey; keeping key eligible for retry.")
            }
            return dispatched
        }
        if (due == null) return true
        // Exact remaining, not rounded minutes: a session started one second before the window
        // end must not outlive the boundary and block the adjacent window.
        val remainingMillis = scheduleEngine.remainingMillis(due, now)
        if (remainingMillis < ActivateSessionUseCase.MIN_DURATION_MILLIS) return true
        if (scheduleRepository.getLastFiredSchedule() == occurrenceKey) {
            Timber.d("ScheduleCheckWorker: duplicate occurrence, skipping.")
            return true
        }
        val nowMs = clockMillis()
        if (lastLiveWinsKey == occurrenceKey && nowMs - lastLiveWinsAtMillis < LIVE_RETRY_SUPPRESS_MILLIS) {
            Timber.d("ScheduleCheckWorker: live-session retry suppressed within window.")
            return true
        }
        return scheduleRepository.withScheduleLock {
            if (!scheduleRepository.isScheduleEnabledSync()) {
                Timber.d("ScheduleCheckWorker: schedule disabled before activation, skipping.")
                return@withScheduleLock true
            }
            val activationNow = nowProvider()
            val currentWindows = scheduleRepository.getWindowsSync()
            val activeWeekdayIso = activationNow.dayOfWeek.value
            val activeMinutesNow = activationNow.hour * 60 + activationNow.minute
            val activeDue = scheduleEngine.dueWindow(currentWindows, activeWeekdayIso, activeMinutesNow)
                ?: return@withScheduleLock true
            val activeOccurrenceKey = scheduleEngine.occurrenceKey(activeDue, activeWeekdayIso, activationNow.toLocalDate())
            if (scheduleRepository.getLastFiredSchedule() == activeOccurrenceKey) {
                Timber.d("ScheduleCheckWorker: duplicate occurrence inside lock, skipping.")
                return@withScheduleLock true
            }
            val activeRemainingMillis = scheduleEngine.remainingMillis(activeDue, activationNow)
            if (activeRemainingMillis < ActivateSessionUseCase.MIN_DURATION_MILLIS) {
                return@withScheduleLock true
            }
            val lockNowMs = clockMillis()
            if (lastLiveWinsKey == activeOccurrenceKey && lockNowMs - lastLiveWinsAtMillis < LIVE_RETRY_SUPPRESS_MILLIS) {
                Timber.d("ScheduleCheckWorker: live-session retry suppressed within window.")
                return@withScheduleLock true
            }
            val cooldownEndsAt = scheduleRepository.getScheduleUnlockCooldownEndsAtSync()
            val emergencyEndsAt = scheduleRepository.getScheduleEmergencyEndsAtSync()
            if ((cooldownEndsAt != null && cooldownEndsAt > lockNowMs) ||
                (emergencyEndsAt != null && emergencyEndsAt > lockNowMs)
            ) {
                Timber.d("ScheduleCheckWorker: unlock cooldown/emergency bypass active, skipping activation.")
                return@withScheduleLock true
            }
            when (val result = activateSessionUseCase(activeRemainingMillis)) {
                is ActivationResult.Activated -> {
                    if (lastLiveWinsKey == activeOccurrenceKey) {
                        lastLiveWinsKey = null
                        lastLiveWinsAtMillis = 0L
                    }
                    scheduleRepository.setLastFiredSchedule(activeOccurrenceKey)
                    notificationManager.notifyScheduleFired(formatRule(activeDue.weekday, activeDue.startMinutes))
                    true
                }
                is ActivationResult.AlreadyActive -> {
                    // A live session covers this occurrence: back off this key, keep the notice silent.
                    lastLiveWinsKey = activeOccurrenceKey
                    lastLiveWinsAtMillis = lockNowMs
                    Timber.d("ScheduleCheckWorker: activation skipped, a session is already active.")
                    true
                }
                is ActivationResult.Failed -> {
                    Timber.e(result.error, "ScheduleCheckWorker: activation failed, retrying.")
                    false
                }
            }
        }
    }

    private fun formatRule(weekday: Int, startMinutes: Int): String {
        val day = DayOfWeek.of(weekday).getDisplayName(TextStyle.FULL, Locale.getDefault())
        return "$day ${"%02d".format(startMinutes / 60)}:${"%02d".format(startMinutes % 60)}"
    }
}
