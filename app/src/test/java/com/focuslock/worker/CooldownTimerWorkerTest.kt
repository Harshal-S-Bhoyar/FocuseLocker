package com.focuslock.worker

import android.content.Context
import androidx.work.ListenableWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.model.UnlockRequest
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

class CooldownTimerWorkerTest {

    private lateinit var context: Context
    private lateinit var workerParams: WorkerParameters
    private lateinit var sessionRepository: SessionRepository
    private lateinit var deactivateSessionUseCase: DeactivateSessionUseCase
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var unlockRepository: UnlockRepository
    private lateinit var worker: CooldownTimerWorker

    @Before
    fun setup() {
        context = mockk(relaxed = true)
        workerParams = mockk(relaxed = true)
        every { workerParams.inputData } returns workDataOf()
        sessionRepository = mockk()
        deactivateSessionUseCase = mockk()
        coEvery { deactivateSessionUseCase(any(), any()) } returns Result.success(Unit)
        scheduleRepository = mockk(relaxed = true)
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        coEvery { scheduleRepository.getPendingUnlockCompletion() } returns null
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns null
        workScheduler = mockk(relaxed = true)
        unlockRepository = mockk(relaxed = true)
        coEvery { unlockRepository.getLatestRequestSync(any()) } returns null

        worker = CooldownTimerWorker(
            context,
            workerParams,
            sessionRepository,
            deactivateSessionUseCase,
            scheduleRepository,
            workScheduler,
            unlockRepository
        )
    }

    @After
    fun teardown() {
        unmockkAll()
    }

    private fun activeSession(id: Long = 42L) = Session(
        id = id,
        status = SessionStatus.ACTIVE,
        startedAt = 0L,
        expiresAt = Long.MAX_VALUE,
        unlockedEarly = false,
        unlockRequestedAt = null,
        createdAt = 0L
    )

    @Test
    fun `when schedule enabled and no active session disables schedule clears state cancels checks before checking session`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { sessionRepository.getActiveSessionSync() } returns null

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerifyOrder {
            scheduleRepository.setScheduleEnabled(false)
            scheduleRepository.clearScheduleUnlockState()
            workScheduler.cancelScheduleChecks()
            workScheduler.cancelUnlockTimers(WorkScheduler.COOLDOWN_WORK_NAME)
        }
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `when schedule enabled and active session exists disables schedule before completing session`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(42L)

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerifyOrder {
            sessionRepository.getActiveSessionSync()
            scheduleRepository.setScheduleEnabled(false)
            scheduleRepository.clearScheduleUnlockState()
            workScheduler.cancelScheduleChecks()
            deactivateSessionUseCase(42L, SessionStatus.COMPLETED)
            workScheduler.cancelUnlockTimers(WorkScheduler.COOLDOWN_WORK_NAME)
        }
    }

    @Test
    fun `when schedule disabled and no active session skips schedule cleanup and returns success`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns false
        coEvery { sessionRepository.getActiveSessionSync() } returns null

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(any()) }
        coVerify(exactly = 0) { scheduleRepository.clearScheduleUnlockState() }
        verify(exactly = 0) { workScheduler.cancelScheduleChecks() }
        coVerify(exactly = 1) { sessionRepository.getActiveSessionSync() }
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `when schedule disabled and active session exists skips schedule cleanup and completes session`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns false
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(42L)

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(any()) }
        coVerify(exactly = 0) { scheduleRepository.clearScheduleUnlockState() }
        verify(exactly = 0) { workScheduler.cancelScheduleChecks() }
        coVerify(exactly = 1) { deactivateSessionUseCase(42L, SessionStatus.COMPLETED) }
    }

    @Test
    fun `when deactivation fails returns retry`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(42L)
        coEvery { deactivateSessionUseCase(42L, SessionStatus.COMPLETED) } returns Result.failure(RuntimeException("db"))

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.retry(), result)
    }

    @Test
    fun `when KEY_UNLOCK_ENDS_AT does not match stored deadline skips disabling schedule`() = runTest {
        every { workerParams.inputData } returns workDataOf(WorkScheduler.KEY_UNLOCK_ENDS_AT to 1000L)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(any()) }
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `session-backed cooldown with null schedule timestamp still deactivates matching session`() = runTest {
        every { workerParams.inputData } returns workDataOf(WorkScheduler.KEY_UNLOCK_ENDS_AT to 2000L)
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(42L)
        coEvery { unlockRepository.getLatestRequestSync(42L) } returns UnlockRequest(
            id = 1L,
            sessionId = 42L,
            requestedAt = 100L,
            status = UnlockRequestStatus.COOLDOWN,
            otpAttempts = 1,
            cooldownEndsAt = 2000L
        )

        val result = worker.doWork()

        assertEquals(ListenableWorker.Result.success(), result)
        coVerify(exactly = 1) { deactivateSessionUseCase(42L, SessionStatus.COMPLETED) }
        verify(exactly = 1) { workScheduler.cancelUnlockTimers(WorkScheduler.COOLDOWN_WORK_NAME) }
    }

    @Test
    fun `retry finishes original session from durable record after deadline cleared and skips replacement session`() = runTest {
        every { workerParams.inputData } returns workDataOf(WorkScheduler.KEY_UNLOCK_ENDS_AT to 1000L)
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.getPendingUnlockCompletion() } returns
            ScheduleRepository.PendingUnlockCompletion(expectedEndsAt = 1000L, sessionId = 42L)

        // Replacement session #99 must NOT be deactivated
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(99L)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
        coVerify(exactly = 1) { scheduleRepository.clearPendingUnlockCompletion(1000L) }

        // Matching session #42 IS deactivated without touching newly armed schedule
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession(42L)
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        coVerify(exactly = 1) { deactivateSessionUseCase(42L, SessionStatus.COMPLETED) }
        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(false) }
    }
}
