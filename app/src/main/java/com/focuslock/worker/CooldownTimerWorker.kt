package com.focuslock.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * Shared unlock completion used by timer workers and ViewModels: validates the expected
 * deadline under [ScheduleRepository.withScheduleLock], persists a durable completion record
 * for retry safety, cleans up schedule state, deactivates only the matching session, then
 * cancels sibling unlock timers.
 */
internal suspend fun completeScheduleUnlock(
    sessionRepository: SessionRepository,
    deactivateSessionUseCase: DeactivateSessionUseCase,
    scheduleRepository: ScheduleRepository,
    workScheduler: WorkScheduler,
    expectedEndsAt: Long = 0L,
    storedEndsAtProvider: (suspend () -> Long?)? = null,
    sessionEndsAtProvider: (suspend (Long) -> Long?)? = null,
    excludeWorkName: String? = null
): Result<Boolean> {
    var targetSessionId: Long? = null
    var shouldDeactivateSession = false

    val authorized = scheduleRepository.withScheduleLock {
        val activeSession = sessionRepository.getActiveSessionSync()
        val pending = if (expectedEndsAt > 0L) scheduleRepository.getPendingUnlockCompletion() else null
        val scheduleEndsAt = if (expectedEndsAt > 0L) storedEndsAtProvider?.invoke() else null
        val sessionEndsAt = if (expectedEndsAt > 0L && activeSession != null) {
            sessionEndsAtProvider?.invoke(activeSession.id)
        } else {
            null
        }
        val matchesStoredDeadline = expectedEndsAt <= 0L ||
            (storedEndsAtProvider == null && sessionEndsAtProvider == null) ||
            scheduleEndsAt == expectedEndsAt ||
            sessionEndsAt == expectedEndsAt
        val resumingPending = !matchesStoredDeadline && pending?.expectedEndsAt == expectedEndsAt

        if (!matchesStoredDeadline && !resumingPending) {
            Timber.d("completeScheduleUnlock: stale unlock timer (expected=%d, schedule=%s, session=%s), skipping", expectedEndsAt, scheduleEndsAt, sessionEndsAt)
            return@withScheduleLock false
        }

        if (resumingPending) {
            targetSessionId = pending?.sessionId
            shouldDeactivateSession = targetSessionId != null && activeSession?.id == targetSessionId
        } else {
            targetSessionId = activeSession?.id
            shouldDeactivateSession = targetSessionId != null
            if (expectedEndsAt > 0L) {
                scheduleRepository.setPendingUnlockCompletion(expectedEndsAt, targetSessionId)
            }
            val hasScheduleState = scheduleRepository.isScheduleEnabledSync() ||
                scheduleRepository.getScheduleUnlockCooldownEndsAtSync() != null ||
                scheduleRepository.getScheduleEmergencyEndsAtSync() != null
            if (hasScheduleState) {
                scheduleRepository.setScheduleEnabled(false)
                scheduleRepository.clearScheduleUnlockState()
                workScheduler.cancelScheduleChecks()
            }
        }
        true
    }

    if (!authorized) {
        return Result.success(false)
    }

    if (shouldDeactivateSession) {
        val sessionId = targetSessionId
        if (sessionId != null) {
            val deactivation = deactivateSessionUseCase(sessionId, SessionStatus.COMPLETED)
            if (deactivation.isFailure) {
                return Result.failure(deactivation.exceptionOrNull() ?: IllegalStateException("Session deactivation failed"))
            }
        }
    }

    workScheduler.cancelUnlockTimers(excludeWorkName)
    if (expectedEndsAt > 0L) {
        scheduleRepository.withScheduleLock {
            scheduleRepository.clearPendingUnlockCompletion(expectedEndsAt)
        }
    }
    return Result.success(true)
}

/**
 * A one-time worker scheduled to run when the 10-minute cooldown ends.
 * Ensures the session is properly deactivated.
 */
@HiltWorker
class CooldownTimerWorker @AssistedInject constructor(
    @Assisted context: Context,
    @Assisted workerParams: WorkerParameters,
    private val sessionRepository: SessionRepository,
    private val deactivateSessionUseCase: DeactivateSessionUseCase,
    private val scheduleRepository: ScheduleRepository,
    private val workScheduler: WorkScheduler,
    private val unlockRepository: UnlockRepository
) : CoroutineWorker(context, workerParams) {

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        try {
            val expectedEndsAt = inputData.getLong(WorkScheduler.KEY_UNLOCK_ENDS_AT, 0L)
            val outcome = completeScheduleUnlock(
                sessionRepository = sessionRepository,
                deactivateSessionUseCase = deactivateSessionUseCase,
                scheduleRepository = scheduleRepository,
                workScheduler = workScheduler,
                expectedEndsAt = expectedEndsAt,
                storedEndsAtProvider = { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() },
                sessionEndsAtProvider = { sessionId ->
                    unlockRepository.getLatestRequestSync(sessionId)
                        ?.takeIf { it.status == UnlockRequestStatus.COOLDOWN }
                        ?.cooldownEndsAt
                },
                excludeWorkName = WorkScheduler.COOLDOWN_WORK_NAME
            )
            if (outcome.isFailure) {
                Timber.e(outcome.exceptionOrNull(), "CooldownTimerWorker: deactivation failed, retrying")
                Result.retry()
            } else {
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "CooldownTimerWorker: failed, retrying")
            Result.retry()
        }
    }
}
