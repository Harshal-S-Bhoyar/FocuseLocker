package com.focuslock.domain.usecase

import com.focuslock.domain.model.UnlockRequest
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class StartEmergencyBypassUseCaseTest {

    private lateinit var unlockRepository: UnlockRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var useCase: StartEmergencyBypassUseCase

    @Before
    fun setup() {
        unlockRepository = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        scheduleRepository = mockk(relaxed = true)
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        useCase = StartEmergencyBypassUseCase(
            unlockRepository = unlockRepository,
            workScheduler = workScheduler,
            scheduleRepository = scheduleRepository
        )
    }

    @Test
    fun `invoke with no existing emergency request returns success and schedules 24h timer`() = runTest {
        // Arrange
        val sessionId = 1L
        val newRequestId = 10L
        coEvery { unlockRepository.getLatestRequestSync(sessionId) } returns null
        coEvery { unlockRepository.createRequest(sessionId) } returns newRequestId

        // Act
        val result = useCase(sessionId)

        // Assert
        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { unlockRepository.createRequest(sessionId) }
        coVerify(exactly = 1) { unlockRepository.updateStatus(newRequestId, UnlockRequestStatus.EMERGENCY) }
        coVerify(exactly = 1) { unlockRepository.setCooldownEndsAt(eq(newRequestId), any()) }
        coVerify(exactly = 1) { workScheduler.scheduleEmergencyBypass(any()) }
    }

    @Test
    fun `invoke when emergency is already active returns failure`() = runTest {
        // Arrange
        val sessionId = 1L
        val activeEmergency = UnlockRequest(
            id = 5L,
            sessionId = sessionId,
            requestedAt = System.currentTimeMillis(),
            status = UnlockRequestStatus.EMERGENCY,
            otpAttempts = 0,
            cooldownEndsAt = System.currentTimeMillis() + 86400000L
        )
        coEvery { unlockRepository.getLatestRequestSync(sessionId) } returns activeEmergency

        // Act
        val result = useCase(sessionId)

        // Assert
        assertTrue(result.isFailure)
        assertEquals("Emergency bypass already active", result.exceptionOrNull()?.message)
        coVerify(exactly = 0) { unlockRepository.createRequest(any()) }
    }

    @Test
    fun `invoke when repository throws returns failure`() = runTest {
        // Arrange
        val sessionId = 1L
        coEvery { unlockRepository.getLatestRequestSync(sessionId) } throws Exception("Database error")

        // Act
        val result = useCase(sessionId)

        // Assert
        assertTrue(result.isFailure)
        assertEquals("Database error", result.exceptionOrNull()?.message)
    }

    @Test
    fun `invoke sets endsAt to approximately 24 hours from now`() = runTest {
        // Arrange
        val sessionId = 1L
        val newRequestId = 10L
        coEvery { unlockRepository.getLatestRequestSync(sessionId) } returns null
        coEvery { unlockRepository.createRequest(sessionId) } returns newRequestId
        
        val currentTime = System.currentTimeMillis()
        val expectedEndsAt = currentTime + (24 * 60 * 60 * 1000L)

        // Act
        val result = useCase(sessionId)

        // Assert
        assertTrue(result.isSuccess)
        
        val slot = io.mockk.slot<Long>()
        coVerify { unlockRepository.setCooldownEndsAt(newRequestId, capture(slot)) }
        
        val capturedEndsAt = slot.captured
        val diff = Math.abs(capturedEndsAt - expectedEndsAt)
        
        // Assert diff is less than 1 second (1000ms) to account for execution time
        assertTrue("EndsAt difference was $diff ms, expected < 1000ms", diff < 1000L)
    }

    @Test
    fun `invoke creates a new emergency after a non-emergency request`() = runTest {
        val sessionId = 2L
        val newRequestId = 20L
        val priorRequest = UnlockRequest(
            id = 6L,
            sessionId = sessionId,
            requestedAt = System.currentTimeMillis(),
            status = UnlockRequestStatus.COMPLETED,
            otpAttempts = 1,
            cooldownEndsAt = null
        )
        coEvery { unlockRepository.getLatestRequestSync(sessionId) } returns priorRequest
        coEvery { unlockRepository.createRequest(sessionId) } returns newRequestId

        val result = useCase(sessionId)

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { unlockRepository.createRequest(sessionId) }
        coVerify(exactly = 1) { unlockRepository.updateStatus(newRequestId, UnlockRequestStatus.EMERGENCY) }
        coVerify(exactly = 1) { workScheduler.scheduleEmergencyBypass(any()) }
    }

    @Test
    fun `invoke persists schedule emergency timestamp when schedule is enabled`() = runTest {
        coEvery { unlockRepository.getLatestRequestSync(1L) } returns null
        coEvery { unlockRepository.createRequest(1L) } returns 10L
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true

        val result = useCase(1L)

        assertTrue(result.isSuccess)
        coVerify(exactly = 1) { scheduleRepository.setScheduleEmergencyEndsAt(any()) }
    }
}
