package com.focuslock.ui.session

import android.content.Context
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.model.UnlockRequest
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.session.SessionProtectionStatus
import com.focuslock.domain.session.SessionProtectionStatusProvider
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import com.focuslock.domain.usecase.GetSessionRemainingTimeUseCase
import com.focuslock.domain.usecase.ScheduleEngine
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.util.OemBatteryOptimizationHelper
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ActiveSessionViewModelTest {

    private val getSessionRemainingTimeUseCase = mockk<GetSessionRemainingTimeUseCase>()
    private val protectionStatusProvider = mockk<SessionProtectionStatusProvider>()
    private val sessionRepository = mockk<SessionRepository>()
    private val unlockRepository = mockk<UnlockRepository>()
    private val deactivateSessionUseCase = mockk<DeactivateSessionUseCase>()
    private val enforcementStateStore = mockk<SessionEnforcementStateStore>(relaxed = true)
    private val scheduleRepository = mockk<ScheduleRepository>(relaxed = true)
    private val workScheduler = mockk<WorkScheduler>(relaxed = true)
    private val privateDnsFlow = MutableStateFlow(false)
    private val testDispatcher = UnconfinedTestDispatcher()

    @Before
    fun setup() {
        Dispatchers.setMain(testDispatcher)
        every { getSessionRemainingTimeUseCase.invoke() } returns flowOf(-1L)
        every { protectionStatusProvider.getStatus() } returns SessionProtectionStatus(
            vpnPermissionGranted = true,
            usageStatsGranted = true,
            deviceAdminEnabled = true,
            batteryOptimizationIgnored = true,
            privateDnsActive = false
        )
        every { sessionRepository.getActiveSession() } returns flowOf(null)
        every { unlockRepository.getLatestRequest(any()) } returns flowOf(null)
        every { scheduleRepository.isScheduleEnabled() } returns flowOf(false)
        every { scheduleRepository.getWindows() } returns flowOf(emptyList())
        every { scheduleRepository.getScheduleUnlockCooldownEndsAt() } returns flowOf(null)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns false
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        every { enforcementStateStore.privateDnsActiveFlow() } returns privateDnsFlow
        every { enforcementStateStore.isPrivateDnsActive() } returns false
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun createViewModel() = ActiveSessionViewModel(
        getSessionRemainingTimeUseCase,
        protectionStatusProvider,
        sessionRepository,
        unlockRepository,
        deactivateSessionUseCase,
        enforcementStateStore,
        scheduleRepository,
        ScheduleEngine(),
        workScheduler
    )

    @Test
    fun `remainingTimeMillis emits values from usecase`() = runTest {
        every { getSessionRemainingTimeUseCase.invoke() } returns flowOf(5000L, 4000L)

        val viewModel = createViewModel()
        val collectJob = launch { viewModel.remainingTimeMillis.collect {} }

        runCurrent()

        assertEquals(4000L, viewModel.remainingTimeMillis.value)
        collectJob.cancel()
    }

    @Test
    fun `refreshProtectionStatus replaces the cached protection snapshot`() = runTest {
        val refreshed = SessionProtectionStatus(
            vpnPermissionGranted = false,
            usageStatsGranted = true,
            deviceAdminEnabled = false,
            batteryOptimizationIgnored = true,
            privateDnsActive = false
        )
        every { protectionStatusProvider.getStatus() } returnsMany listOf(
            SessionProtectionStatus(true, true, true, true, false),
            refreshed
        )

        val viewModel = createViewModel()
        viewModel.refreshProtectionStatus()

        assertEquals(refreshed, viewModel.protectionStatus.value)
    }

    @Test
    fun `privateDnsActive updates reactively from SessionEnforcementStateStore`() = runTest {
        val viewModel = createViewModel()

        privateDnsFlow.value = true
        runCurrent()

        assertTrue(viewModel.protectionStatus.value.privateDnsActive)
    }

    @Test
    fun `battery and private DNS click callbacks grant 90s repair grace synchronously before opening settings`() = runTest {
        mockkObject(OemBatteryOptimizationHelper)
        mockkObject(PermissionChecker)
        val context = mockk<Context>(relaxed = true)
        val callOrder = mutableListOf<String>()
        every {
            enforcementStateStore.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS, any())
        } answers { callOrder.add("grantGrace") }
        every { OemBatteryOptimizationHelper.openBatteryOptimizationSettings(any()) } answers {
            callOrder.add("openBattery")
        }
        every { PermissionChecker.openPrivateDnsSettings(any()) } answers {
            callOrder.add("openPrivateDns")
        }
        every { protectionStatusProvider.getStatus() } returns SessionProtectionStatus(
            vpnPermissionGranted = true,
            usageStatsGranted = true,
            deviceAdminEnabled = true,
            batteryOptimizationIgnored = false,
            privateDnsActive = true
        )

        val viewModel = createViewModel()

        viewModel.onBatteryOptimizationClick(context)
        viewModel.onDisablePrivateDnsClick(context)

        assertEquals(listOf("grantGrace", "openBattery", "grantGrace", "openPrivateDns"), callOrder)
        verify(exactly = 1) { OemBatteryOptimizationHelper.openBatteryOptimizationSettings(context) }
        verify(exactly = 1) { PermissionChecker.openPrivateDnsSettings(context) }
    }

    @Test
    fun `returning from repair settings clears repair grace`() = runTest {
        mockkObject(OemBatteryOptimizationHelper)
        val context = mockk<Context>(relaxed = true)
        every { OemBatteryOptimizationHelper.openBatteryOptimizationSettings(any()) } returns Unit
        every { protectionStatusProvider.getStatus() } returns SessionProtectionStatus(
            vpnPermissionGranted = true,
            usageStatsGranted = true,
            deviceAdminEnabled = true,
            batteryOptimizationIgnored = false,
            privateDnsActive = false
        )

        val viewModel = createViewModel()
        viewModel.onBatteryOptimizationClick(context)
        viewModel.refreshProtectionStatus()

        verify(exactly = 1) { enforcementStateStore.clearRepairGrace() }
    }

    @Test
    fun `sessionActive emits false when repository has no active session`() = runTest {
        val viewModel = createViewModel()
        val collectJob = launch { viewModel.sessionActive.collect {} }

        runCurrent()

        assertEquals(false, viewModel.sessionActive.value)
        collectJob.cancel()
    }

    @Test
    fun `activeUnlockInfo maps the latest request for the active session`() = runTest {
        val session = activeSession(7L)
        val request = UnlockRequest(
            id = 3L,
            sessionId = session.id,
            requestedAt = 100L,
            status = UnlockRequestStatus.COOLDOWN,
            otpAttempts = 1,
            cooldownEndsAt = 10_000L
        )
        every { sessionRepository.getActiveSession() } returns flowOf(session)
        every { unlockRepository.getLatestRequest(session.id) } returns flowOf(request)

        val viewModel = createViewModel()
        val collectJob = launch { viewModel.activeUnlockInfo.collect {} }

        runCurrent()

        assertEquals(UnlockRequestStatus.COOLDOWN, viewModel.activeUnlockInfo.value?.status)
        assertEquals(10_000L, viewModel.activeUnlockInfo.value?.cooldownEndsAt)
        collectJob.cancel()
    }

    @Test
    fun `completeCooldownAndKillSession deactivates the current session`() = runTest {
        val session = activeSession(11L)
        coEvery { sessionRepository.getActiveSessionSync() } returns session
        coEvery {
            deactivateSessionUseCase(session.id, SessionStatus.COMPLETED)
        } returns Result.success(Unit)

        val viewModel = createViewModel()

        viewModel.completeCooldownAndKillSession()
        runCurrent()

        coVerify(exactly = 1) {
            deactivateSessionUseCase(session.id, SessionStatus.COMPLETED)
        }
    }

    @Test
    fun `completeCooldownAndKillSession does nothing without a current session`() = runTest {
        coEvery { sessionRepository.getActiveSessionSync() } returns null

        val viewModel = createViewModel()

        viewModel.completeCooldownAndKillSession()
        runCurrent()

        coVerify(exactly = 0) { deactivateSessionUseCase(any(), any()) }
    }

    @Test
    fun `completeCooldownAndKillSession disables armed schedule`() = runTest {
        coEvery { sessionRepository.getActiveSessionSync() } returns null
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true

        val viewModel = createViewModel()

        viewModel.completeCooldownAndKillSession()
        runCurrent()

        coVerify(exactly = 1) { scheduleRepository.setScheduleEnabled(false) }
        coVerify(exactly = 1) { scheduleRepository.clearScheduleUnlockState() }
        verify(exactly = 1) { workScheduler.cancelScheduleChecks() }
    }

    @Test
    fun `scheduledOccurrenceEndMillis computes end epoch for same-day and overnight windows`() {
        val viewModel = createViewModel()
        val zone = java.time.ZoneId.systemDefault()
        val monday = java.time.LocalDate.of(2026, 12, 7) // Monday (weekday=1)

        val sameDay = com.focuslock.data.local.entity.ScheduleWindowEntity(
            id = 1L, weekday = 1, startMinutes = 9 * 60, endMinutes = 17 * 60
        )
        val sameDayStart = monday.atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val sameDayExpectedEnd = monday.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(
            sameDayExpectedEnd,
            viewModel.scheduledOccurrenceEndMillis(com.focuslock.domain.usecase.NextScheduleStart(sameDay, sameDayStart))
        )

        val overnight = com.focuslock.data.local.entity.ScheduleWindowEntity(
            id = 2L, weekday = 1, startMinutes = 22 * 60, endMinutes = 6 * 60
        )
        val overnightStart = monday.atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
        val overnightExpectedEnd = monday.plusDays(1).atTime(6, 0).atZone(zone).toInstant().toEpochMilli()
        assertEquals(
            overnightExpectedEnd,
            viewModel.scheduledOccurrenceEndMillis(com.focuslock.domain.usecase.NextScheduleStart(overnight, overnightStart))
        )
    }

    @Test
    fun `dueScheduledWindow returns active window and end epoch before nextScheduledWindow`() {
        val viewModel = createViewModel()
        val zone = java.time.ZoneId.systemDefault()
        val monday = java.time.LocalDate.of(2026, 12, 7)
        val first = com.focuslock.data.local.entity.ScheduleWindowEntity(
            id = 1L, weekday = 1, startMinutes = 9 * 60, endMinutes = 10 * 60
        )
        val adjacent = com.focuslock.data.local.entity.ScheduleWindowEntity(
            id = 2L, weekday = 1, startMinutes = 10 * 60, endMinutes = 11 * 60
        )
        val windows = listOf(first, adjacent)

        val duringAdjacent = monday.atTime(10, 0, 5)
        val due = viewModel.dueScheduledWindow(windows, duringAdjacent)
        assertEquals(adjacent, due?.first)
        assertEquals(monday.atTime(11, 0).atZone(zone).toInstant().toEpochMilli(), due?.second)
        assertEquals(null, viewModel.dueScheduledWindow(windows, monday.atTime(8, 59)))
    }

    private fun activeSession(id: Long) = Session(
        id = id,
        status = SessionStatus.ACTIVE,
        startedAt = 0L,
        expiresAt = Long.MAX_VALUE,
        unlockedEarly = false,
        unlockRequestedAt = null,
        createdAt = 0L
    )
}
