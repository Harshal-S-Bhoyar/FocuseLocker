package com.focuslock.worker

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkerParameters
import com.focuslock.data.local.entity.ScheduleWindowEntity
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.worker.ScheduleAlarmScheduler
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.usecase.ActivateSessionUseCase
import com.focuslock.domain.usecase.ActivationResult
import com.focuslock.domain.usecase.ScheduleEngine
import com.focuslock.notification.SessionNotificationManager
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.time.LocalDateTime

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ScheduleCheckWorkerTest {

    private lateinit var context: Context
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var activateSessionUseCase: ActivateSessionUseCase
    private lateinit var notificationManager: SessionNotificationManager
    private lateinit var scheduleAlarmScheduler: ScheduleAlarmScheduler
    private lateinit var worker: ScheduleCheckWorker

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        scheduleRepository = mockk(relaxed = true)
        coEvery { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) } coAnswers {
            firstArg<suspend () -> Any?>().invoke()
        }
        activateSessionUseCase = mockk(relaxed = true)
        notificationManager = mockk(relaxed = true)
        scheduleAlarmScheduler = mockk(relaxed = true)
        ScheduleCheckWorker.resetBackoffForTest()
        worker = ScheduleCheckWorker(
            context,
            mockk<WorkerParameters>(relaxed = true),
            scheduleRepository,
            ScheduleEngine(),
            activateSessionUseCase,
            notificationManager,
            scheduleAlarmScheduler
        )
        mockkObject(PermissionChecker)
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns true
    }

    @After
    fun teardown() {
        ScheduleCheckWorker.resetBackoffForTest()
        unmockkAll()
    }

    private val mondayWindow = ScheduleWindowEntity(weekday = 1, startMinutes = 1200, endMinutes = 840)
    private val monday2100 = LocalDateTime.of(2026, 10, 12, 21, 0)

    private fun liveSession() = Session(
        id = 2L,
        status = SessionStatus.ACTIVE,
        startedAt = 0L,
        expiresAt = Long.MAX_VALUE,
        unlockedEarly = false,
        unlockRequestedAt = null,
        createdAt = 0L
    )

    @Test
    fun `doWork retries when the check throws`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } throws IllegalStateException("storage locked")

        assertEquals(androidx.work.ListenableWorker.Result.retry(), worker.doWork())
    }

    @Test
    fun `every check re-arms the next window alarm`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)

        worker.runCheck(monday2100)

        io.mockk.verify { scheduleAlarmScheduler.scheduleNext(any(), monday2100) }
    }

    @Test
    fun `due window fires activation with exact remaining millis`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(7L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 2) { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) }
        coVerify(exactly = 3) { scheduleRepository.isScheduleEnabledSync() }
        coVerifyOrder {
            scheduleRepository.isScheduleEnabledSync()
            scheduleRepository.withScheduleLock(any<suspend () -> Any?>())
            scheduleRepository.isScheduleEnabledSync()
            activateSessionUseCase.invoke(1020 * 60 * 1000L)
            scheduleRepository.setLastFiredSchedule("0:2026-10-12")
            notificationManager.notifyScheduleFired(match { "Monday" in it })
        }
    }

    @Test
    fun `remaining millis follow the exact window end not rounded minutes`() = runBlocking {
        // Regression for the midnight spillover: the old minute math granted a full minute where
        // 106 seconds remained, pushing the session past the window boundary.
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns
            listOf(ScheduleWindowEntity(weekday = 6, startMinutes = 781, endMinutes = 1440))
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(8L, 0L)

        worker.runCheck(LocalDateTime.of(2026, 10, 17, 23, 58, 14))

        coVerify { activateSessionUseCase.invoke(106_000L) }
    }

    @Test
    fun `paused schedule never activates`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns false

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { scheduleRepository.getWindowsSync() }
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
    }

    @Test
    fun `no due window means no activation and no notice`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)

        worker.runCheck(LocalDateTime.of(2026, 10, 12, 15, 0))

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
    }

    @Test
    fun `live session wins and notice stays silent`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.AlreadyActive(liveSession())

        worker.runCheck(monday2100)

        coVerify { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
    }

    @Test
    fun `real activation failure does not suppress the next tick`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns
            ActivationResult.Failed(IllegalStateException("runtime unavailable"))
        var fakeNow = 1_000_000L
        ScheduleCheckWorker.clockMillis = { fakeNow }

        worker.runCheck(monday2100)
        worker.runCheck(monday2100)
        fakeNow += 1L

        // Only AlreadyActive earns the live-wins backoff; a real failure is retried next tick.
        coVerify(exactly = 2) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
    }

    @Test
    fun `morning part of overnight window fires with exact remaining millis`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(9L, 0L)

        worker.runCheck(LocalDateTime.of(2026, 10, 13, 8, 20))

        coVerify { activateSessionUseCase.invoke(340 * 60 * 1000L) }
        assertTrue(true)
    }

    @Test
    fun `dead usage access skips activation records nothing and posts repair notice`() = runBlocking {
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(7L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
        val shadowApp = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        val started = mutableListOf<android.content.Intent>()
        var next = shadowApp.nextStartedService
        while (next != null) {
            started.add(next)
            next = shadowApp.nextStartedService
        }
        assertTrue(started.any { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" })
    }

    @Test
    fun `dead vpn permission skips activation records nothing and posts repair notice`() = runBlocking {
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(7L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
        assertTrue(drainStartedServices().any { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" })
    }

    @Test
    fun `dead device admin skips activation records nothing and posts repair notice`() = runBlocking {
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(7L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
        assertTrue(drainStartedServices().any { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" })
    }

    @Test
    fun `retry fires after permissions repaired`() = runBlocking {
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(7L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }

        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true

        worker.runCheck(monday2100)

        coVerify(exactly = 1) { activateSessionUseCase.invoke(1020 * 60 * 1000L) }
        coVerify(exactly = 1) { scheduleRepository.setLastFiredSchedule(any()) }
    }

    @Test
    fun `live retry suppressed within window then fires after`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { scheduleRepository.getLastFiredSchedule() } returns null
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.AlreadyActive(liveSession())
        var fakeNow = 1_000_000L
        ScheduleCheckWorker.clockMillis = { fakeNow }

        worker.runCheck(monday2100)
        worker.runCheck(monday2100)

        coVerify(exactly = 1) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }

        // The live session ends and the suppression window has passed: the next tick retries
        // and this time starts the scheduled session.
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(6L, 0L)
        fakeNow += ScheduleCheckWorker.LIVE_RETRY_SUPPRESS_MILLIS + 1L

        worker.runCheck(monday2100)

        coVerify(exactly = 2) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 1) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 1) { notificationManager.notifyScheduleFired(any()) }
    }

    @Test
    fun `enforcement started once per occurrence`() = runBlocking {
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)

        val dayOne = LocalDateTime.of(2026, 10, 12, 21, 0)
        val dayTwo = LocalDateTime.of(2026, 10, 19, 21, 0)
        drainStartedServices()

        worker.runCheck(dayOne)
        worker.runCheck(dayOne)

        org.junit.Assert.assertEquals(
            1, drainStartedServices().count { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        )
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }

        worker.runCheck(dayTwo)

        org.junit.Assert.assertEquals(
            1, drainStartedServices().count { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        )
    }

    @Test
    fun `getForegroundInfo delegates to dedicated schedule check notification`() = runBlocking {
        val expected = androidx.work.ForegroundInfo(
            1007,
            android.app.Notification()
        )
        io.mockk.every { notificationManager.getScheduleCheckForegroundInfo() } returns expected

        val info = worker.getForegroundInfo()

        org.junit.Assert.assertEquals(expected, info)
    }

    @Test
    fun `runCheck skips activation if schedule was disabled before activation lock`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returnsMany listOf(true, false)
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)

        worker.runCheck(monday2100)

        coVerify(exactly = 1) { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) }
        coVerifyOrder {
            scheduleRepository.isScheduleEnabledSync()
            scheduleRepository.withScheduleLock(any<suspend () -> Any?>())
            scheduleRepository.isScheduleEnabledSync()
        }
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
    }

    @Test
    fun `activation re-checks the enabled flag under the lock before firing`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(11L, 0L)

        worker.runCheck(monday2100)

        coVerify(exactly = 2) { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) }
        coVerify(exactly = 3) { scheduleRepository.isScheduleEnabledSync() }
        coVerifyOrder {
            scheduleRepository.withScheduleLock(any<suspend () -> Any?>())
            scheduleRepository.isScheduleEnabledSync()
            activateSessionUseCase.invoke(any())
        }
        coVerify(exactly = 1) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 1) { scheduleRepository.setLastFiredSchedule(any()) }
    }

    @Test
    fun `doWork rethrows CancellationException instead of retrying`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } throws CancellationException("worker cancelled")

        try {
            worker.doWork()
            fail("Expected CancellationException to be rethrown")
        } catch (_: CancellationException) {
            // expected
        }
    }

    @Test
    fun `remainingMillis below MIN_DURATION_MILLIS skips activation`() = runBlocking {
        val window = ScheduleWindowEntity(weekday = 1, startMinutes = 1200, endMinutes = 1320)
        val almostEnded = LocalDateTime.of(2026, 10, 12, 21, 59, 0, 1_000_000)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(window)

        worker.runCheck(almostEnded)

        coVerify(exactly = 0) { scheduleRepository.getLastFiredSchedule() }
        coVerify(exactly = 1) { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) }
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
    }

    @Test
    fun `remainingMillis equal to MIN_DURATION_MILLIS activates session`() = runBlocking {
        val window = ScheduleWindowEntity(weekday = 1, startMinutes = 1200, endMinutes = 1320)
        val exactMinRemaining = LocalDateTime.of(2026, 10, 12, 21, 59, 0)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(window)
        coEvery { activateSessionUseCase.invoke(any()) } returns ActivationResult.Activated(10L, 0L)

        worker.runCheck(exactMinRemaining)

        coVerify(exactly = 1) { activateSessionUseCase.invoke(ActivateSessionUseCase.MIN_DURATION_MILLIS) }
    }

    @Test
    fun `duplicate occurrenceKey skips activation and notification`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { scheduleRepository.getLastFiredSchedule() } returns "0:2026-10-12"

        worker.runCheck(monday2100)

        coVerify(exactly = 1) { scheduleRepository.withScheduleLock(any<suspend () -> Any?>()) }
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
        coVerify(exactly = 0) { notificationManager.notifyScheduleFired(any()) }
    }

    @Test
    fun `idle permission loss starts enforcement once per day and resets on recovery`() = runBlocking {
        val idleTime = LocalDateTime.of(2026, 10, 12, 15, 0)
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        drainStartedServices()

        worker.runCheck(idleTime)
        worker.runCheck(idleTime)

        assertEquals(
            1,
            drainStartedServices().count { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        )
        assertEquals("idle:2026-10-12", ScheduleCheckWorker.lastPermissionEnforcementKey)

        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        worker.runCheck(idleTime)

        assertEquals(
            0,
            drainStartedServices().count { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        )
        assertNull(ScheduleCheckWorker.lastPermissionEnforcementKey)

        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        worker.runCheck(idleTime)

        assertEquals(
            1,
            drainStartedServices().count { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        )
        assertEquals("idle:2026-10-12", ScheduleCheckWorker.lastPermissionEnforcementKey)
    }

    @Test
    fun `runCheck skips activation while schedule unlock cooldown or emergency bypass is active`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns (System.currentTimeMillis() + 60_000L)

        worker.runCheck(monday2100)

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
    }

    @Test
    fun `doWork retries when activateSessionUseCase returns Failed`() = runBlocking {
        val fixedNow = monday2100
        ScheduleCheckWorker.clockDateTime = { fixedNow }
        val alwaysWindow = ScheduleWindowEntity(
            id = 99L,
            weekday = fixedNow.dayOfWeek.value,
            startMinutes = 0,
            endMinutes = 1439
        )
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(alwaysWindow)
        coEvery { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() } returns null
        coEvery { scheduleRepository.getScheduleEmergencyEndsAtSync() } returns null
        coEvery { activateSessionUseCase(any()) } returns com.focuslock.domain.usecase.ActivationResult.Failed(RuntimeException("db"))

        val result = worker.doWork()

        assertEquals(androidx.work.ListenableWorker.Result.retry(), result)
    }

    @Test
    fun `runCheck does not rearm alarm when schedule is disabled before lock acquisition`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returnsMany listOf(true, false)

        assertTrue(worker.runCheck(monday2100))

        io.mockk.verify(exactly = 0) { scheduleAlarmScheduler.scheduleNext(any(), any()) }
        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
    }

    @Test
    fun `runCheck revalidates removed window inside activation lock and skips activation`() = runBlocking {
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returnsMany listOf(listOf(mondayWindow), emptyList())

        assertTrue(worker.runCheck(monday2100))

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
        coVerify(exactly = 0) { scheduleRepository.setLastFiredSchedule(any()) }
    }

    @Test
    fun `runCheck recomputes remaining duration inside lock and skips when below minimum`() = runBlocking {
        val window = ScheduleWindowEntity(weekday = 1, startMinutes = 1200, endMinutes = 1320)
        val beforeBoundary = LocalDateTime.of(2026, 10, 12, 21, 58, 0)
        val almostEnded = LocalDateTime.of(2026, 10, 12, 21, 59, 5)
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(window)

        assertTrue(worker.runCheck(beforeBoundary) { almostEnded })

        coVerify(exactly = 0) { activateSessionUseCase.invoke(any()) }
    }

    @Test
    fun `failed repair dispatch keeps occurrence key eligible and retries doWork`() = runBlocking {
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns false
        every { PermissionChecker.isNotificationPermissionGranted(any<Context>()) } returns false
        coEvery { scheduleRepository.isScheduleEnabledSync() } returns true
        coEvery { scheduleRepository.getWindowsSync() } returns listOf(mondayWindow)

        assertEquals(androidx.work.ListenableWorker.Result.retry(), worker.doWork())
        assertNull(ScheduleCheckWorker.lastPermissionEnforcementKey)
    }

    private fun drainStartedServices(): List<android.content.Intent> {
        val shadowApp = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        val started = mutableListOf<android.content.Intent>()
        var next = shadowApp.nextStartedService
        while (next != null) {
            started.add(next)
            next = shadowApp.nextStartedService
        }
        return started
    }
}
