package com.focuslock.data.worker

import android.content.Context
import android.os.UserManager
import androidx.annotation.VisibleForTesting
import androidx.work.*
import com.focuslock.data.local.entity.ScheduleWindowEntity
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.domain.repository.BackgroundSyncScheduler
import kotlinx.coroutines.CancellationException
import com.focuslock.worker.CooldownTimerWorker
import com.focuslock.worker.EmergencyBypassWorker
import com.focuslock.worker.ListSyncWorker
import com.focuslock.worker.ScheduleCheckWorker
import com.focuslock.worker.SessionExpiryWorker
import com.focuslock.worker.SessionTimerWorker
import dagger.hilt.android.qualifiers.ApplicationContext
import java.time.LocalDateTime
import java.util.concurrent.TimeUnit
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single WorkManager scheduling facade for session timers, unlock timers,
 * schedule checks, and list sync. Merged from SessionWorkerScheduler,
 * UnlockWorkerScheduler, and WorkManagerSyncScheduler — methods moved
 * verbatim (same work names, policies, constraints, and guards).
 */
@Singleton
class WorkScheduler @Inject constructor(
    @ApplicationContext private val context: Context,
    private val scheduleRepository: ScheduleRepository,
    private val scheduleAlarmScheduler: ScheduleAlarmScheduler
) : BackgroundSyncScheduler {
    @VisibleForTesting
    internal var workManager: WorkManager? = null

    private fun wm(): WorkManager = workManager ?: WorkManager.getInstance(context)

    /**
     * Direct-boot guard. WorkManager and Room live in credential-encrypted storage, so a
     * LOCKED_BOOT_COMPLETED rearm throws before the first unlock. BOOT_COMPLETED re-arms
     * after unlock, so skipping is safe. Test seam: the platform lookup is not mockable
     * off-device.
     */
    @VisibleForTesting
    internal var isUserUnlocked: () -> Boolean = {
        context.getSystemService(UserManager::class.java)?.isUserUnlocked ?: true
    }

    companion object {
        private const val SESSION_TIMER_WORK_NAME = "session_timer_work"
        private const val SESSION_EXPIRY_WORK_NAME = "session_expiry_work"
        internal const val COOLDOWN_WORK_NAME = "cooldown_timer_work"
        internal const val EMERGENCY_BYPASS_WORK_NAME = "emergency_bypass_work"
        internal const val SCHEDULE_ALARM_CHECK_WORK_NAME = "schedule_alarm_check"
        internal const val KEY_UNLOCK_ENDS_AT = "unlock_ends_at"
    }

    fun scheduleScheduleChecks() {
        if (!isUserUnlocked()) {
            Timber.i("WorkScheduler: user locked, deferring schedule checks to BOOT_COMPLETED.")
            return
        }
        Timber.d("WorkScheduler: Scheduling periodic schedule checks.")
        val checkWorkRequest = PeriodicWorkRequestBuilder<ScheduleCheckWorker>(
            15, TimeUnit.MINUTES,
            5, TimeUnit.MINUTES
        ).setConstraints(Constraints.Builder().build()).build()

        wm().enqueueUniquePeriodicWork(
            ScheduleCheckWorker.WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            checkWorkRequest
        )
    }

    fun triggerScheduleCheckNow() {
        if (!isUserUnlocked()) {
            Timber.w("WorkScheduler: user locked, skipping triggerScheduleCheckNow")
            return
        }
        wm().enqueueUniqueWork(
            SCHEDULE_ALARM_CHECK_WORK_NAME,
            ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<ScheduleCheckWorker>()
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
        )
    }

    fun cancelScheduleChecks() {
        Timber.d("WorkScheduler: Cancelling schedule checks and next window alarm.")
        val manager = wm()
        manager.cancelUniqueWork(ScheduleCheckWorker.WORK_NAME)
        manager.cancelUniqueWork(SCHEDULE_ALARM_CHECK_WORK_NAME)
        scheduleAlarmScheduler.cancel()
    }

    /**
     * Arms the exact next window start. The periodic check is only a backstop: Doze can
     * defer it past a short window, so arming at the moment the schedule is enabled is
     * what makes the first window fire on time.
     */
    suspend fun scheduleNextWindowAlarm(
        now: LocalDateTime = LocalDateTime.now(),
        windows: List<ScheduleWindowEntity>? = null
    ): Boolean {
        val resolvedWindows = windows ?: runCatching { scheduleRepository.getWindowsSync() }
            .getOrElse {
                if (it is CancellationException) throw it
                Timber.e(it, "WorkScheduler: reading windows for the alarm failed")
                return false
            }
        return scheduleAlarmScheduler.scheduleNext(resolvedWindows, now)
    }

    fun scheduleSessionTimers(expiresAt: Long) {
        Timber.d("WorkScheduler: Scheduling session timers. expiresAt=$expiresAt")
        val manager = wm()

        // 1. Periodic Worker (every 15 mins) to update notification and check expiry
        val constraints = Constraints.Builder().build()
        val periodicWorkRequest = PeriodicWorkRequestBuilder<SessionTimerWorker>(
            15, TimeUnit.MINUTES,
            5, TimeUnit.MINUTES
        ).setConstraints(constraints).build()

        manager.enqueueUniquePeriodicWork(
            SESSION_TIMER_WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            periodicWorkRequest
        )

        // 2. Exact Expiry Worker (OneTimeWork) delayed until expiresAt
        val delayMillis = expiresAt - System.currentTimeMillis()
        Timber.d("WorkScheduler: Enqueued periodic worker. delayMillis for expiry worker=$delayMillis")
        if (delayMillis > 0) {
            val expiryWorkRequest = OneTimeWorkRequestBuilder<SessionExpiryWorker>()
                .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
                .setConstraints(constraints)
                .build()

            manager.enqueueUniqueWork(
                SESSION_EXPIRY_WORK_NAME,
                ExistingWorkPolicy.REPLACE,
                expiryWorkRequest
            )
        } else {
            Timber.w("WorkScheduler: skipping session_expiry_work with non-positive delayMillis=%d", delayMillis)
        }
    }

    fun cancelSessionTimers() {
        Timber.d("WorkScheduler: Cancelling all session timers and workers.")
        val manager = wm()
        manager.cancelUniqueWork(SESSION_TIMER_WORK_NAME)
        manager.cancelUniqueWork(SESSION_EXPIRY_WORK_NAME)
        manager.cancelUniqueWork("accessibility_health_worker")
    }

    fun scheduleCooldownTimer(endsAt: Long) {
        enqueueUnlockWorker<CooldownTimerWorker>(COOLDOWN_WORK_NAME, endsAt)
    }

    fun scheduleEmergencyBypass(endsAt: Long) {
        enqueueUnlockWorker<EmergencyBypassWorker>(EMERGENCY_BYPASS_WORK_NAME, endsAt)
    }

    private inline fun <reified W : ListenableWorker> enqueueUnlockWorker(workName: String, endsAt: Long) {
        val delayMillis = endsAt - System.currentTimeMillis()
        if (delayMillis <= 0L) {
            Timber.w("WorkScheduler: skipping %s with non-positive delayMillis=%d", workName, delayMillis)
            return
        }
        val workRequest = OneTimeWorkRequestBuilder<W>()
            .setInitialDelay(delayMillis, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(KEY_UNLOCK_ENDS_AT to endsAt))
            .build()
        wm().enqueueUniqueWork(workName, ExistingWorkPolicy.REPLACE, workRequest)
    }

    fun cancelUnlockTimers(excludeWorkName: String? = null) {
        val manager = wm()
        if (excludeWorkName != COOLDOWN_WORK_NAME) {
            manager.cancelUniqueWork(COOLDOWN_WORK_NAME)
        }
        if (excludeWorkName != EMERGENCY_BYPASS_WORK_NAME) {
            manager.cancelUniqueWork(EMERGENCY_BYPASS_WORK_NAME)
        }
    }

    override fun schedulePeriodicSync() {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.UNMETERED)
            .setRequiresBatteryNotLow(true)
            .build()
        val syncRequest = PeriodicWorkRequestBuilder<ListSyncWorker>(7, TimeUnit.DAYS)
            .setConstraints(constraints)
            .build()

        wm().enqueueUniquePeriodicWork(
            "stevenblack_list_sync",
            ExistingPeriodicWorkPolicy.KEEP,
            syncRequest
        )
    }
}
