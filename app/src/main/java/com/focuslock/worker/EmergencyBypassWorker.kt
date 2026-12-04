package com.focuslock.worker

import android.content.Context
import androidx.hilt.work.HiltWorker
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import dagger.assisted.Assisted
import dagger.assisted.AssistedInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * A one-time worker scheduled to run when the 24-hour emergency bypass ends.
 * Ensures the session is properly deactivated.
 */
@HiltWorker
class EmergencyBypassWorker @AssistedInject constructor(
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
                storedEndsAtProvider = { scheduleRepository.getScheduleEmergencyEndsAtSync() },
                sessionEndsAtProvider = { sessionId ->
                    unlockRepository.getLatestRequestSync(sessionId)
                        ?.takeIf { it.status == UnlockRequestStatus.EMERGENCY }
                        ?.cooldownEndsAt
                },
                excludeWorkName = WorkScheduler.EMERGENCY_BYPASS_WORK_NAME
            )
            if (outcome.isFailure) {
                Timber.e(outcome.exceptionOrNull(), "EmergencyBypassWorker: deactivation failed, retrying")
                Result.retry()
            } else {
                Result.success()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "EmergencyBypassWorker: failed, retrying")
            Result.retry()
        }
    }
}
