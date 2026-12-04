package com.focuslock.service.watchdog

import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.focuslock.data.repository.SessionRepository
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class PermissionWatchdogServiceTest {

    private lateinit var service: PermissionWatchdogService
    private lateinit var sessionRepository: SessionRepository
    private lateinit var stateStore: SessionEnforcementStateStore
    private val testDispatcher = StandardTestDispatcher()

    @Before
    fun setup() {
        org.robolectric.shadows.ShadowLog.stream = System.out
        Dispatchers.setMain(testDispatcher)
        sessionRepository = mockk(relaxed = true)
        stateStore = mockk(relaxed = true)

        mockkObject(PermissionChecker)
        mockkObject(PermissionEnforcementService)

        every { PermissionEnforcementService.start(any()) } returns true
        every { stateStore.getRepairGraceUntilMs() } returns 0L
        every { stateStore.isRepairUiForeground() } returns false
        every { stateStore.getEffectiveRemainingMillis(any(), any(), any(), any()) } answers {
            (firstArg<Long>() - secondArg<Long>()).coerceAtLeast(0L)
        }

        val controller = Robolectric.buildService(PermissionWatchdogService::class.java)
        service = controller.get()
        controller.create()

        service.ioDispatcher = testDispatcher
        service.sessionRepository = sessionRepository
        service.enforcementStateStore = stateStore

        val scopeField = PermissionWatchdogService::class.java.getDeclaredField("serviceScope")
        scopeField.isAccessible = true
        val oldScope = scopeField.get(service) as CoroutineScope
        oldScope.cancel()
        scopeField.set(service, CoroutineScope(SupervisorJob() + testDispatcher))
    }

    @After
    fun teardown() {
        service.onDestroy()
        Dispatchers.resetMain()
        unmockkAll()
    }

    private fun activeSession() = Session(
        id = 1L,
        status = SessionStatus.ACTIVE,
        startedAt = System.currentTimeMillis() - 10_000,
        expiresAt = System.currentTimeMillis() + 100_000,
        createdAt = System.currentTimeMillis(),
        unlockedEarly = false,
        unlockRequestedAt = null
    )

    private fun runWatchdogTest(block: suspend TestScope.() -> Unit) =
        runTest(testDispatcher) {
            try {
                block()
            } finally {
                service.onDestroy()
            }
        }

    @Test
    fun `onStartCommand should return START_STICKY`() {
        val result = service.onStartCommand(Intent(), 0, 1)
        assertEquals(Service.START_STICKY, result)
    }

    @Test
    fun `polling with all permissions granted continues running`() = runWatchdogTest {
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession()

        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        service.onStartCommand(Intent(), 0, 1)
        runCurrent()
        coVerify(exactly = 1) { sessionRepository.getActiveSessionSync() }

        advanceTimeBy(1500)
        runCurrent()
        coVerify(atLeast = 2) { sessionRepository.getActiveSessionSync() }

        verify(exactly = 0) { PermissionEnforcementService.start(any()) }
    }

    @Test
    fun `polling with usage access revoked and overlay granted triggers EnforcementService`() = runWatchdogTest {
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession()

        every { PermissionChecker.isUsageAccessGranted(any()) } returns false
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        service.onStartCommand(Intent(), 0, 1)
        runCurrent()
        advanceTimeBy(600)
        runCurrent()

        verify { PermissionEnforcementService.start(any()) }
    }

    @Test
    fun `polling with overlay revoked triggers Repair Notification`() = runWatchdogTest {
        coEvery { sessionRepository.getActiveSessionSync() } returns activeSession()

        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns false
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        service.onStartCommand(Intent(), 0, 1)
        runCurrent()
        advanceTimeBy(600)
        runCurrent()

        verify(exactly = 0) { PermissionEnforcementService.start(any()) }

        val notificationManager = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val shadowManager = shadowOf(notificationManager)
        val criticalNotification = shadowManager.getNotification(4003)

        assertNotNull("Critical failure notification should be fired", criticalNotification)
        assertEquals("FocusLock is Compromised", criticalNotification.extras.getString("android.title"))
    }

    @Test
    fun `screen off cancels an in-flight poll before it can publish browser foreground`() = runWatchdogTest {
        val gate = CompletableDeferred<Session>()
        coEvery { sessionRepository.getActiveSessionSync() } coAnswers { gate.await() }

        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        // Seed a resumed browser so an uncancelled poll would publish browserForeground = true.
        @Suppress("UNCHECKED_CAST")
        val resumedPackages = PermissionWatchdogService::class.java
            .getDeclaredField("resumedPackages")
            .apply { isAccessible = true }
            .get(service) as MutableSet<String>
        resumedPackages.add("com.android.chrome")

        service.onStartCommand(Intent(), 0, 1)
        runCurrent() // poll is held at the session read

        service.onScreenOff()
        runCurrent() // cancellation resumes the held poll

        gate.complete(activeSession())
        runCurrent()

        assertFalse(service.isInteractive)
        verify(exactly = 1) { stateStore.setBrowserForeground(false) }
        verify(exactly = 0) { stateStore.setBrowserForeground(true) }
    }

    @Test
    fun `sustained poll failures backoff without stopping and post critical repair notification`() = runWatchdogTest {
        coEvery { sessionRepository.getActiveSessionSync() } throws RuntimeException("DB locked")

        service.onStartCommand(Intent(), 0, 1)
        runCurrent()
        // Advance through 5 failure backoffs: 500 + 1000 + 2000 + 4000 + 8000 = 15500ms
        advanceTimeBy(16_000L)
        runCurrent()

        assertTrue(PermissionWatchdogService.isPollingActive)
        val notificationManager = ApplicationProvider.getApplicationContext<Context>()
            .getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        assertNotNull(shadowOf(notificationManager).getNotification(4003))
        service.onScreenOff()
    }
}
