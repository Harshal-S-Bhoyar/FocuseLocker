package com.focuslock.ui.session

import app.cash.turbine.test
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.usecase.RequestUnlockUseCase
import com.focuslock.domain.usecase.StartEmergencyBypassUseCase
import com.focuslock.domain.usecase.VerifyUnlockOtpUseCase
import com.focuslock.domain.usecase.VerifyUnlockResult
import com.focuslock.domain.usecase.GetSessionRemainingTimeUseCase
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import com.focuslock.data.repository.TrustedContactRepository
import com.focuslock.data.repository.BlockingRepository
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class UnlockViewModelTest {

    private val testDispatcher = StandardTestDispatcher()

    private lateinit var sessionRepository: SessionRepository
    private lateinit var unlockRepository: UnlockRepository
    private lateinit var trustedContactRepository: TrustedContactRepository
    private lateinit var blockingRepository: BlockingRepository
    private lateinit var requestUnlockUseCase: RequestUnlockUseCase
    private lateinit var verifyUnlockOtpUseCase: VerifyUnlockOtpUseCase
    private lateinit var startEmergencyBypassUseCase: StartEmergencyBypassUseCase
    private lateinit var getSessionRemainingTimeUseCase: GetSessionRemainingTimeUseCase
    private lateinit var deactivateSessionUseCase: DeactivateSessionUseCase
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var workScheduler: WorkScheduler

    private lateinit var viewModel: UnlockViewModel
    private val requestFlow = kotlinx.coroutines.flow.MutableSharedFlow<com.focuslock.domain.model.UnlockRequest?>(replay = 1)

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)

        sessionRepository = mockk()
        unlockRepository = mockk()
        requestUnlockUseCase = mockk()
        verifyUnlockOtpUseCase = mockk()
        startEmergencyBypassUseCase = mockk()
        deactivateSessionUseCase = mockk(relaxed = true)
        coEvery { deactivateSessionUseCase.invoke(any(), any()) } returns Result.success(Unit)
        scheduleRepository = mockk(relaxed = true)
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        coEvery { scheduleRepository.getPendingUnlockCompletion() } returns null
        every { scheduleRepository.isScheduleEnabled() } returns flowOf(false)
        every { scheduleRepository.getScheduleUnlockCooldownEndsAt() } returns flowOf(null)
        workScheduler = mockk(relaxed = true)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns false
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns null
        trustedContactRepository = mockk()
        blockingRepository = mockk()
        getSessionRemainingTimeUseCase = mockk()

        coEvery { trustedContactRepository.getContactSync() } returns com.focuslock.domain.model.TrustedContact(
            id = 1L,
            email = "+1234567890",
            isVerified = true,
            verifiedAt = System.currentTimeMillis(),
            createdAt = System.currentTimeMillis()
        )
        coEvery { blockingRepository.getActiveCategoryKeys() } returns emptyList()
        coEvery { blockingRepository.getActiveKeywords() } returns kotlinx.coroutines.flow.flowOf(emptyList())
        every { getSessionRemainingTimeUseCase.invoke() } returns kotlinx.coroutines.flow.flowOf(3600000L)

        coEvery { sessionRepository.getActiveSession() } returns kotlinx.coroutines.flow.flowOf(mockk {
            coEvery { id } returns 1L
            coEvery { expiresAt } returns System.currentTimeMillis() + 3600000L
            coEvery { status } returns com.focuslock.domain.model.SessionStatus.ACTIVE
        })

        requestFlow.tryEmit(null)
        coEvery { unlockRepository.getLatestRequest(any()) } returns requestFlow

        // Default mock responses
        coEvery { sessionRepository.getActiveSessionSync() } returns mockk {
            coEvery { id } returns 1L
            coEvery { expiresAt } returns System.currentTimeMillis() + 3600000L
            coEvery { status } returns com.focuslock.domain.model.SessionStatus.ACTIVE
        }
        coEvery { unlockRepository.getLatestRequestSync(any()) } returns null

        viewModel = createViewModel()
    }

    private fun createViewModel(): UnlockViewModel {
        return UnlockViewModel(
            sessionRepository,
            unlockRepository,
            trustedContactRepository,
            blockingRepository,
            requestUnlockUseCase,
            verifyUnlockOtpUseCase,
            startEmergencyBypassUseCase,
            getSessionRemainingTimeUseCase,
            deactivateSessionUseCase,
            scheduleRepository,
            workScheduler
        )
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `initial state is Idle`() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()
        viewModel.uiState.test {
            val item = awaitItem()
            assertEquals(UnlockUiState.Idle, item)
        }
    }

    @Test
    fun `requestUnlock success transitions to WaitingForOtp`() = runTest {
        coEvery { requestUnlockUseCase.invoke(any(), any(), any(), any(), any()) } returns Result.success(1L)

        viewModel.requestUnlock()
        
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.OTP_SENT
            coEvery { otpAttempts } returns 0
            coEvery { requestedAt } returns System.currentTimeMillis()
        })
        
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.uiState.test {
            val item = awaitItem()
            assertTrue("Expected WaitingForOtp but was $item", item is UnlockUiState.WaitingForOtp)
        }
    }

    @Test
    fun `requestUnlock failure transitions to Error`() = runTest {
        coEvery { requestUnlockUseCase.invoke(any(), any(), any(), any(), any()) } returns Result.failure(Exception("Failed"))

        viewModel.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.uiState.test {
            val item = awaitItem()
            assertTrue("Expected Error but was $item", item is UnlockUiState.Error)
            assertEquals("Failed", (item as UnlockUiState.Error).message)
        }
    }

    @Test
    fun `verifyOtp with valid code transitions to CooldownActive`() = runTest {
        // Setup initial state
        coEvery { requestUnlockUseCase.invoke(any(), any(), any(), any(), any()) } returns Result.success(1L)
        viewModel.requestUnlock()
        
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.OTP_SENT
            coEvery { otpAttempts } returns 0
            coEvery { requestedAt } returns System.currentTimeMillis()
        })
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { verifyUnlockOtpUseCase.invoke(1L, "+1234567890", "123456") } returns VerifyUnlockResult.Valid
        coEvery { unlockRepository.getLatestRequestSync(any()) } returns mockk {
            coEvery { status } returns UnlockRequestStatus.COOLDOWN
            coEvery { cooldownEndsAt } returns System.currentTimeMillis() + 600000L
        }

        viewModel.verifyOtp("123456")
        
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.COOLDOWN
            coEvery { cooldownEndsAt } returns System.currentTimeMillis() + 600000L
        })
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.uiState.test {
            val item = awaitItem()
            assertTrue("Expected CooldownActive but was $item", item is UnlockUiState.CooldownActive)
        }
    }

    @Test
    fun `startEmergencyBypass success transitions to EmergencyActive`() = runTest {
        coEvery { startEmergencyBypassUseCase.invoke(1L) } returns Result.success(Unit)
        coEvery { unlockRepository.getLatestRequestSync(any()) } returns mockk {
            coEvery { status } returns UnlockRequestStatus.EMERGENCY
            coEvery { cooldownEndsAt } returns System.currentTimeMillis() + 86400000L
        }

        viewModel.startEmergencyBypass()
        
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.EMERGENCY
            coEvery { cooldownEndsAt } returns System.currentTimeMillis() + 86400000L
        })
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.uiState.test {
            val item = awaitItem()
            assertTrue("Expected EmergencyBypassActive but was $item", item is UnlockUiState.EmergencyBypassActive)
        }
    }

    @Test
    fun `schedule idle unlock sends OTP verifies and starts cooldown`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), "123456") } returns Result.success(true)
        coEvery { trustedContactRepository.getContactSync() } returns com.focuslock.domain.model.TrustedContact(
            id = 1L,
            email = "guardian@example.com",
            isVerified = true,
            verifiedAt = 1L,
            createdAt = 1L
        )
        every { getSessionRemainingTimeUseCase.invoke() } returns flowOf(0L)

        val scheduleVm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Idle, scheduleVm.uiState.value)

        scheduleVm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(scheduleVm.uiState.value is UnlockUiState.WaitingForOtp)

        scheduleVm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(scheduleVm.uiState.value is UnlockUiState.CooldownActive)
        val cooldownState = scheduleVm.uiState.value as UnlockUiState.CooldownActive
        coVerify(exactly = 1) { scheduleRepository.setScheduleUnlockCooldownEndsAt(cooldownState.endsAt) }
        verify(exactly = 1) { workScheduler.scheduleCooldownTimer(cooldownState.endsAt) }
    }

    @Test
    fun `requestUnlock resets activeScheduleOtp on failed schedule request and allows expired emergency bypass`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns (System.currentTimeMillis() - 60_000L)
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returnsMany listOf(
            Result.success(true),
            Result.failure(RuntimeException("network error"))
        )
        coEvery { unlockRepository.verifyOtp(any(), any()) } returns Result.success(true)
        coEvery { trustedContactRepository.getContactSync() } returns com.focuslock.domain.model.TrustedContact(
            id = 1L,
            email = "sam@example.com",
            isVerified = true,
            verifiedAt = 1L,
            createdAt = 1L
        )
        every { getSessionRemainingTimeUseCase.invoke() } returns flowOf(0L)

        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Idle, vm.uiState.value)

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.WaitingForOtp)

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.Error)

        // With activeScheduleOtp reset to false, verifyOtp falls back to session check and errors cleanly
        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { unlockRepository.verifyOtp(any(), any()) }

        // Expired schedule emergency timestamp must NOT block starting a fresh bypass
        vm.startEmergencyBypass()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.EmergencyBypassActive)
        val bypassState = vm.uiState.value as UnlockUiState.EmergencyBypassActive
        coVerify(exactly = 1) { scheduleRepository.setScheduleEmergencyEndsAt(bypassState.endsAt) }
        verify(exactly = 1) { workScheduler.scheduleEmergencyBypass(bypassState.endsAt) }
    }

    @Test
    fun `completeCooldownAndKillSession with schedule enabled and active session disables schedule before deactivating`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.completeCooldownAndKillSession()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerifyOrder {
            sessionRepository.getActiveSessionSync()
            scheduleRepository.setScheduleEnabled(false)
            scheduleRepository.clearScheduleUnlockState()
            workScheduler.cancelScheduleChecks()
            deactivateSessionUseCase(1L, SessionStatus.COMPLETED)
        }
    }

    @Test
    fun `completeCooldownAndKillSession with schedule disabled only deactivates active session`() = runTest {
        testDispatcher.scheduler.advanceUntilIdle()

        viewModel.completeCooldownAndKillSession()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(any()) }
        coVerify(exactly = 0) { scheduleRepository.clearScheduleUnlockState() }
        verify(exactly = 0) { workScheduler.cancelScheduleChecks() }
        coVerify(exactly = 1) { deactivateSessionUseCase(1L, SessionStatus.COMPLETED) }
    }

    @Test
    fun `completeCooldownAndKillSession with schedule enabled and no active session skips deactivation`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.completeCooldownAndKillSession()
        testDispatcher.scheduler.advanceUntilIdle()

        coVerifyOrder {
            sessionRepository.getActiveSessionSync()
            scheduleRepository.setScheduleEnabled(false)
            scheduleRepository.clearScheduleUnlockState()
            workScheduler.cancelScheduleChecks()
        }
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `verifyScheduleOtp rejects invalid format without calling verifyOtp or consuming attempts`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), any()) } returns Result.success(false)
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.WaitingForOtp)

        vm.verifyOtp("12ab56")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("12345")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)
        coVerify(exactly = 0) { unlockRepository.verifyOtp(any(), any()) }

        // All 3 valid-format attempts are still available because invalid formats did not consume attempts
        vm.verifyOtp("000001")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("000002")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("000003")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Max attempts reached. Please request a new OTP."), vm.uiState.value)
        coVerify(exactly = 3) { unlockRepository.verifyOtp(any(), any()) }
    }

    @Test
    fun `verifyScheduleOtp locks out after 3 wrong attempts and ignores further verifyOtp`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), any()) } returns Result.success(false)
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.verifyOtp("111111")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("222222")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Invalid OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("333333")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Max attempts reached. Please request a new OTP."), vm.uiState.value)

        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Max attempts reached. Please request a new OTP."), vm.uiState.value)
        coVerify(exactly = 3) { unlockRepository.verifyOtp(any(), any()) }
    }

    @Test
    fun `verifyScheduleOtp failure keeps activeScheduleOtp active for retry`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), any()) } returnsMany listOf(
            Result.failure(RuntimeException("timeout")),
            Result.success(true)
        )
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.verifyOtp("111111")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Failed to verify OTP. Please try again."), vm.uiState.value)

        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.CooldownActive)
    }

    @Test
    fun `requestUnlock resets scheduleOtpAttempts after lockout`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), any()) } returnsMany listOf(
            Result.success(false),
            Result.success(false),
            Result.success(false),
            Result.success(true)
        )
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        vm.verifyOtp("111111")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.verifyOtp("222222")
        testDispatcher.scheduler.advanceUntilIdle()
        vm.verifyOtp("333333")
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Max attempts reached. Please request a new OTP."), vm.uiState.value)

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.WaitingForOtp)

        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.CooldownActive)
        coVerify(exactly = 4) { unlockRepository.verifyOtp(any(), any()) }
    }

    @Test
    fun `startEmergencyBypass rejects active future schedule bypass without persistence or timer calls`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns (System.currentTimeMillis() + 60_000L)
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.startEmergencyBypass()
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(UnlockUiState.Error("Emergency bypass already active"), vm.uiState.value)
        coVerify(exactly = 0) { scheduleRepository.setScheduleEmergencyEndsAt(any()) }
        verify(exactly = 0) { workScheduler.scheduleEmergencyBypass(any()) }
    }

    @Test
    fun `schedule requestUnlock returning Result success false transitions to Error and ignores verifyOtp`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(false)
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Error("Unlock request was rejected. Please try again."), vm.uiState.value)

        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        coVerify(exactly = 0) { unlockRepository.verifyOtp(any(), any()) }
    }

    @Test
    fun `verifyScheduleOtp does not consume attempts on network IOException`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        coEvery { unlockRepository.verifyOtp(any(), any()) } returns Result.failure(java.io.IOException("timeout"))
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        repeat(3) {
            vm.verifyOtp("000000")
            testDispatcher.scheduler.advanceUntilIdle()
            assertEquals(UnlockUiState.Error("Network error. Please try again."), vm.uiState.value)
        }

        coEvery { unlockRepository.verifyOtp(any(), any()) } returns Result.success(true)
        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.CooldownActive)
    }

    @Test
    fun `completeCooldownAndKillSession invokes callback only after deactivation succeeds`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        var callbackCount = 0
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.completeCooldownAndKillSession { callbackCount++ }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, callbackCount)

        coEvery { deactivateSessionUseCase(any(), any()) } returns Result.failure(RuntimeException("db"))
        vm.completeCooldownAndKillSession { callbackCount++ }
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(1, callbackCount)
        assertTrue(vm.uiState.value is UnlockUiState.Error)
    }

    @Test
    fun `startEmergencyBypass preserves existing cooldown when scheduling fails`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns null
        every { workScheduler.scheduleEmergencyBypass(any()) } throws RuntimeException("workmanager failed")
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.startEmergencyBypass()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value is UnlockUiState.Error)
        coVerify(exactly = 0) { scheduleRepository.setScheduleUnlockCooldownEndsAt(null) }
        coVerify(exactly = 1) { scheduleRepository.setScheduleEmergencyEndsAt(null) }
    }

    @Test
    fun `completeCooldownAndKillSession rejects stale or replaced deadline without mutation or callback`() = runTest {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns 9999L
        var callbackCount = 0
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.completeCooldownAndKillSession(expectedEndsAt = 5000L) { callbackCount++ }
        testDispatcher.scheduler.advanceUntilIdle()

        assertEquals(0, callbackCount)
        coVerify(exactly = 0) { scheduleRepository.setScheduleEnabled(false) }
        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `verifyScheduleOtp transitions to Error if getContactSync throws`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { unlockRepository.requestUnlock(any(), any(), any(), any()) } returns Result.success(true)
        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.requestUnlock()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.WaitingForOtp)

        coEvery { trustedContactRepository.getContactSync() } throws IllegalStateException("db read failed")
        vm.verifyOtp("123456")
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue("Expected Error state instead of ${vm.uiState.value}", vm.uiState.value is UnlockUiState.Error)
    }

    @Test
    fun `active session verifyOtp retries from Error state after wrong OTP`() = runTest {
        coEvery { requestUnlockUseCase.invoke(any(), any(), any(), any(), any()) } returns Result.success(1L)
        viewModel.requestUnlock()
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.OTP_SENT
            coEvery { otpAttempts } returns 0
            coEvery { requestedAt } returns System.currentTimeMillis()
        })
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { verifyUnlockOtpUseCase.invoke(1L, "+1234567890", "000000") } returns VerifyUnlockResult.Invalid
        viewModel.verifyOtp("000000")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value is UnlockUiState.Error)

        coEvery { verifyUnlockOtpUseCase.invoke(1L, "+1234567890", "123456") } returns VerifyUnlockResult.Valid
        viewModel.verifyOtp("123456")
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.COOLDOWN
            coEvery { cooldownEndsAt } returns System.currentTimeMillis() + 600_000L
        })
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value is UnlockUiState.CooldownActive)
    }

    @Test
    fun `schedule idle UnlockViewModel emits Unlocked when schedule is disabled by worker`() = runTest {
        val enabledFlow = kotlinx.coroutines.flow.MutableStateFlow(true)
        var enabledSync = true
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        every { scheduleRepository.isScheduleEnabled() } returns enabledFlow
        coEvery { scheduleRepository.isScheduleEnabledSync() } answers { enabledSync }
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns (System.currentTimeMillis() + 60_000L)

        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(vm.uiState.value is UnlockUiState.CooldownActive)

        enabledSync = false
        enabledFlow.value = false
        testDispatcher.scheduler.advanceUntilIdle()
        assertEquals(UnlockUiState.Unlocked, vm.uiState.value)
    }

    @Test
    fun `double tap startEmergencyBypass ignores second call and preserves EmergencyBypassActive`() = runTest {
        coEvery { sessionRepository.getActiveSession() } returns flowOf(null)
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns null

        val vm = createViewModel()
        testDispatcher.scheduler.advanceUntilIdle()

        vm.startEmergencyBypass()
        vm.startEmergencyBypass()
        testDispatcher.scheduler.advanceUntilIdle()

        assertTrue(vm.uiState.value is UnlockUiState.EmergencyBypassActive)
        coVerify(exactly = 1) { scheduleRepository.setScheduleEmergencyEndsAt(any()) }
    }

    @Test
    fun `active session Room OTP_SENT re-emission preserves wrong-OTP Error state`() = runTest {
        coEvery { requestUnlockUseCase.invoke(any(), any(), any(), any(), any()) } returns Result.success(1L)
        viewModel.requestUnlock()
        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.OTP_SENT
            coEvery { otpAttempts } returns 0
            coEvery { requestedAt } returns System.currentTimeMillis()
        })
        testDispatcher.scheduler.advanceUntilIdle()

        coEvery { verifyUnlockOtpUseCase.invoke(1L, "+1234567890", "000000") } returns VerifyUnlockResult.Invalid
        viewModel.verifyOtp("000000")
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value is UnlockUiState.Error)

        requestFlow.emit(mockk {
            coEvery { id } returns 1L
            coEvery { status } returns UnlockRequestStatus.OTP_SENT
            coEvery { otpAttempts } returns 1
            coEvery { requestedAt } returns System.currentTimeMillis()
        })
        testDispatcher.scheduler.advanceUntilIdle()
        assertTrue(viewModel.uiState.value is UnlockUiState.Error)
    }
}
