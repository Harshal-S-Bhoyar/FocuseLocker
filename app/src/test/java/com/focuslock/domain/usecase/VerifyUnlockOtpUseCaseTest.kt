package com.focuslock.domain.usecase

import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.repository.SessionRepository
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
class VerifyUnlockOtpUseCaseTest {

    private lateinit var unlockRepository: UnlockRepository
    private lateinit var sessionRepository: SessionRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var useCase: VerifyUnlockOtpUseCase

    @Before
    fun setup() {
        unlockRepository = mockk(relaxed = true)
        sessionRepository = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        scheduleRepository = mockk(relaxed = true)
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        useCase = VerifyUnlockOtpUseCase(
            unlockRepository = unlockRepository,
            sessionRepository = sessionRepository,
            workScheduler = workScheduler,
            scheduleRepository = scheduleRepository
        )
    }

    @Test
    fun `invoke with OTP less than 6 digits returns Invalid`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "12345" // 5 digits

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.Invalid, result)
        coVerify(exactly = 0) { unlockRepository.incrementOtpAttempts(any()) }
    }

    @Test
    fun `invoke with OTP containing non-digits returns Invalid`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123a56" // contains letter

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.Invalid, result)
        coVerify(exactly = 0) { unlockRepository.incrementOtpAttempts(any()) }
    }

    @Test
    fun `invoke with valid OTP and backend success returns Valid and schedules cooldown`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123456"
        
        coEvery { unlockRepository.incrementOtpAttempts(requestId) } returns 1
        coEvery { unlockRepository.verifyOtp(contactNumber, otp) } returns Result.success(true)

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.Valid, result)
        coVerify { unlockRepository.updateStatus(requestId, UnlockRequestStatus.COOLDOWN) }
        coVerify { unlockRepository.setCooldownEndsAt(eq(requestId), any()) }
        coVerify { workScheduler.scheduleCooldownTimer(any()) }
    }

    @Test
    fun `invoke with valid OTP and backend failure and attempts less than 3 returns Invalid`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123456"
        
        coEvery { unlockRepository.incrementOtpAttempts(requestId) } returns 2
        coEvery { unlockRepository.verifyOtp(contactNumber, otp) } returns Result.success(false)

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.Invalid, result)
        coVerify(exactly = 0) { unlockRepository.updateStatus(any(), any()) }
    }

    @Test
    fun `invoke with valid OTP and backend failure and attempts equals 3 returns MaxAttemptsReached and status FAILED`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123456"
        
        coEvery { unlockRepository.incrementOtpAttempts(requestId) } returns 3
        coEvery { unlockRepository.verifyOtp(contactNumber, otp) } returns Result.success(false)

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.MaxAttemptsReached, result)
        coVerify { unlockRepository.updateStatus(requestId, UnlockRequestStatus.FAILED) }
    }

    @Test
    fun `invoke when attempts already greater than 3 returns MaxAttemptsReached without API call`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123456"
        
        coEvery { unlockRepository.incrementOtpAttempts(requestId) } returns 4

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertEquals(VerifyUnlockResult.MaxAttemptsReached, result)
        coVerify { unlockRepository.updateStatus(requestId, UnlockRequestStatus.FAILED) }
        coVerify(exactly = 0) { unlockRepository.verifyOtp(any(), any()) }
    }

    @Test
    fun `invoke when network error occurs returns Error`() = runTest {
        // Arrange
        val requestId = 1L
        val contactNumber = "+1234567890"
        val otp = "123456"
        
        coEvery { unlockRepository.incrementOtpAttempts(requestId) } returns 1
        coEvery { unlockRepository.verifyOtp(contactNumber, otp) } returns Result.failure(java.io.IOException("Network timeout"))

        // Act
        val result = useCase(requestId, contactNumber, otp)

        // Assert
        assertTrue(result is VerifyUnlockResult.Error)
        assertEquals("Network error. Please try again.", (result as VerifyUnlockResult.Error).message)
    }

    @Test
    fun `invoke persists schedule cooldown timestamp when schedule is enabled`() = runTest {
        coEvery { unlockRepository.incrementOtpAttempts(1L) } returns 1
        coEvery { unlockRepository.verifyOtp("+1234567890", "123456") } returns Result.success(true)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true

        val result = useCase(1L, "+1234567890", "123456")

        assertEquals(VerifyUnlockResult.Valid, result)
        coVerify(exactly = 1) { scheduleRepository.setScheduleUnlockCooldownEndsAt(any()) }
    }

    @Test
    fun `invoke treats HttpException 400 as rejected OTP and marks FAILED at 3rd attempt`() = runTest {
        val http400 = retrofit2.HttpException(
            retrofit2.Response.error<Any>(400, okhttp3.ResponseBody.create(null, """{"valid":false}"""))
        )
        coEvery { unlockRepository.verifyOtp("+1234567890", "123456") } returns Result.failure(http400)

        coEvery { unlockRepository.incrementOtpAttempts(1L) } returns 1
        assertEquals(VerifyUnlockResult.Invalid, useCase(1L, "+1234567890", "123456"))

        coEvery { unlockRepository.incrementOtpAttempts(1L) } returns 3
        assertEquals(VerifyUnlockResult.MaxAttemptsReached, useCase(1L, "+1234567890", "123456"))
        coVerify(exactly = 1) { unlockRepository.updateStatus(1L, UnlockRequestStatus.FAILED) }
    }
}
