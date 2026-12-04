package com.focuslock.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.verify
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.spyk
import io.mockk.unmockkAll
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import timber.log.Timber
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowBinder

@ExperimentalCoroutinesApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BootReceiverTest {

    private lateinit var context: Context
    private lateinit var bootReceiver: BootReceiver
    private lateinit var sessionRepository: SessionRepository
    private lateinit var workScheduler: WorkScheduler
    private lateinit var sessionRuntimeController: SessionRuntimeController
    private lateinit var pendingResult: BroadcastReceiver.PendingResult

    @Before
    fun setup() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        Timber.plant(Timber.DebugTree())
        context = ApplicationProvider.getApplicationContext()
        sessionRepository = mockk(relaxed = true)
        workScheduler = mockk(relaxed = true)
        coEvery { workScheduler.scheduleNextWindowAlarm(any(), any()) } returns true
        sessionRuntimeController = mockk(relaxed = true)

        bootReceiver = spyk(BootReceiver()).apply {
            this.sessionRepository = this@BootReceiverTest.sessionRepository
            this.workScheduler = this@BootReceiverTest.workScheduler
            this.sessionRuntimeController = this@BootReceiverTest.sessionRuntimeController
        }

        pendingResult = mockk(relaxed = true)
        every { bootReceiver.goAsync() } returns pendingResult

        mockkObject(PermissionChecker)
    }

    @After
    fun teardown() {
        ShadowBinder.reset()
        Timber.uprootAll()
        unmockkAll()
    }

    @Test
    fun `onReceive handles BOOT_COMPLETED and restarts session if active`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val intent = Intent(Intent.ACTION_BOOT_COMPLETED)
        
        val activeSession = Session(
            id = 1L,
            status = SessionStatus.ACTIVE,
            startedAt = System.currentTimeMillis() - 60000,
            expiresAt = System.currentTimeMillis() + 60000, // 1 min left
            unlockedEarly = false,
            unlockRequestedAt = null,
            createdAt = System.currentTimeMillis() - 60000
        )

        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns true

        bootReceiver.processBootIntent(context, intent)
        advanceUntilIdle()

        verify { workScheduler.scheduleSessionTimers(any()) }
        verify { sessionRuntimeController.startRuntime(any()) }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
        verify(exactly = 1) { pendingResult.finish() }
    }

    @Test
    fun `onReceive handles BOOT_COMPLETED and starts watchdog and overlay if usage access is dead`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val intent = Intent(Intent.ACTION_BOOT_COMPLETED)
        
        val activeSession = Session(
            id = 1L,
            status = SessionStatus.ACTIVE,
            startedAt = System.currentTimeMillis() - 60000,
            expiresAt = System.currentTimeMillis() + 60000, // 1 min left
            unlockedEarly = false,
            unlockRequestedAt = null,
            createdAt = System.currentTimeMillis() - 60000
        )

        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns false
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns true

        bootReceiver.processBootIntent(context, intent)
        advanceUntilIdle()

        // Watchdog startup is owned by sessionRuntimeController.startRuntime().
        verify(exactly = 1) { sessionRuntimeController.startRuntime(any()) }

        val shadowApp = org.robolectric.Shadows.shadowOf(context as android.app.Application)
        val startedServices = mutableListOf<Intent>()
        var s = shadowApp.nextStartedService
        while (s != null) {
            startedServices.add(s)
            s = shadowApp.nextStartedService
        }

        val watchdogIntent = startedServices.find { it.component?.className == "com.focuslock.service.watchdog.PermissionWatchdogService" }
        org.junit.Assert.assertNull("BootReceiver must not start PermissionWatchdogService directly", watchdogIntent)

        val overlayIntent = startedServices.find { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        org.junit.Assert.assertNotNull("PermissionEnforcementService should be started", overlayIntent)
    }

    @Test
    fun `onReceive rejects non-system caller UID`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val intent = Intent(Intent.ACTION_BOOT_COMPLETED)

        // Simulate a third-party app caller (UID 10042, guarded against random Robolectric myUid)
        val nonSystemUid = if (Process.myUid() == 10042) 10043 else 10042
        ShadowBinder.setCallingUid(nonSystemUid)

        bootReceiver.onReceive(context, intent)
        advanceUntilIdle()

        // processBootIntent should never have been called
        verify(exactly = 0) { workScheduler.scheduleScheduleChecks() }
        verify(exactly = 0) { bootReceiver.goAsync() }
        coVerify(exactly = 0) { sessionRepository.getActiveSessionSync() }
    }

    @Test
    @Config(sdk = [34])
    fun `onReceive at SDK 34 rejects ACTION_QUICKBOOT_POWERON from non-system sender UID`() = runTest {
        assertEquals(34, Build.VERSION.SDK_INT)
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        ShadowBinder.setCallingUid(Process.SYSTEM_UID)
        val nonSystemUid = if (Process.myUid() == 10042) 10043 else 10042
        every { bootReceiver.resolveQuickbootSenderUid() } returns nonSystemUid

        bootReceiver.onReceive(context, Intent("android.intent.action.QUICKBOOT_POWERON"))
        advanceUntilIdle()

        verify(exactly = 0) { workScheduler.scheduleScheduleChecks() }
        verify(exactly = 0) { bootReceiver.goAsync() }
        coVerify(exactly = 0) { sessionRepository.getActiveSessionSync() }
    }

    @Test
    @Config(sdk = [34])
    fun `onReceive at SDK 34 accepts ACTION_QUICKBOOT_POWERON from SYSTEM_UID and Process myUid`() = runTest {
        assertEquals(34, Build.VERSION.SDK_INT)
        ShadowBinder.setCallingUid(Process.SYSTEM_UID)
        every { bootReceiver.processBootIntent(any(), any()) } returns Unit

        val trustedUids = listOf(Process.SYSTEM_UID, Process.myUid())
        trustedUids.forEach { uid ->
            every { bootReceiver.resolveQuickbootSenderUid() } returns uid
            bootReceiver.onReceive(context, Intent("android.intent.action.QUICKBOOT_POWERON"))
        }

        verify(exactly = 2) { bootReceiver.processBootIntent(any(), any()) }
    }

    @Test
    fun `onReceive handles MY_PACKAGE_REPLACED and restarts active session runtime`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val intent = Intent(Intent.ACTION_MY_PACKAGE_REPLACED)

        val activeSession = Session(
            id = 2L,
            status = SessionStatus.ACTIVE,
            startedAt = System.currentTimeMillis() - 60_000,
            expiresAt = System.currentTimeMillis() + 600_000,
            unlockedEarly = false,
            unlockRequestedAt = null,
            createdAt = System.currentTimeMillis() - 60_000
        )

        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns true

        bootReceiver.processBootIntent(context, intent)
        advanceUntilIdle()

        verify { workScheduler.scheduleScheduleChecks() }
        verify { workScheduler.scheduleSessionTimers(activeSession.expiresAt) }
        verify { sessionRuntimeController.startRuntime(any()) }
    }

    @Test
    fun `onReceive triggers immediate schedule check when scheduleNextWindowAlarm fails`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        coEvery { workScheduler.scheduleNextWindowAlarm(any(), any()) } returns false
        coEvery { sessionRepository.getActiveSessionSync() } returns null

        bootReceiver.processBootIntent(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()

        verify(exactly = 1) { workScheduler.triggerScheduleCheckNow() }
    }

    @Test
    fun `processBootIntent cleans up expired session on boot`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val now = System.currentTimeMillis()
        val expiredSession = Session(
            id = 7L,
            status = SessionStatus.ACTIVE,
            startedAt = now - 120_000L,
            expiresAt = now - 60_000L,
            unlockedEarly = false,
            unlockRequestedAt = null,
            createdAt = now - 120_000L
        )
        coEvery { sessionRepository.getActiveSessionSync() } returns expiredSession

        bootReceiver.processBootIntent(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()

        verify(exactly = 1) { workScheduler.cancelSessionTimers() }
        coVerify(exactly = 1) { sessionRepository.endSession(7L, SessionStatus.COMPLETED) }
        verify(exactly = 1) { sessionRuntimeController.stopRuntime() }
        verify(exactly = 0) { workScheduler.scheduleSessionTimers(any()) }
        verify(exactly = 0) { sessionRuntimeController.startRuntime(any()) }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
        verify(exactly = 1) { pendingResult.finish() }
    }

    @Test
    fun `processBootIntent posts critical repair notification and skips enforcement when overlay missing`() = runTest {
        bootReceiver.ioDispatcher = StandardTestDispatcher(testScheduler)
        val now = System.currentTimeMillis()
        val activeSession = Session(
            id = 3L,
            status = SessionStatus.ACTIVE,
            startedAt = now - 60_000L,
            expiresAt = now + 60_000L,
            unlockedEarly = false,
            unlockRequestedAt = null,
            createdAt = now - 60_000L
        )
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession
        every { PermissionChecker.isUsageAccessGranted(any<Context>()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any<Context>()) } returns false
        every { PermissionChecker.isDeviceAdminEnabled(any<Context>()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any<Context>()) } returns true

        mockkObject(PermissionWatchdogService)
        mockkObject(PermissionEnforcementService)
        every { PermissionWatchdogService.postCriticalRepairNotification(any()) } returns true
        every { PermissionEnforcementService.start(any(), any()) } returns true

        bootReceiver.processBootIntent(context, Intent(Intent.ACTION_BOOT_COMPLETED))
        advanceUntilIdle()

        verify(exactly = 1) { sessionRuntimeController.startRuntime(any()) }
        verify(exactly = 1) { PermissionWatchdogService.postCriticalRepairNotification(context) }
        verify(exactly = 0) { PermissionEnforcementService.start(any(), any()) }
        verify(exactly = 0) { workScheduler.triggerScheduleCheckNow() }
        verify(exactly = 1) { pendingResult.finish() }
    }
}
