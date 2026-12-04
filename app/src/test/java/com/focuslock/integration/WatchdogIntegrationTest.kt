package com.focuslock.integration

import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.focuslock.data.repository.SessionRepository
import com.focuslock.domain.model.Session
import com.focuslock.domain.model.SessionStatus
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.util.PermissionChecker
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import timber.log.Timber

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class WatchdogIntegrationTest {

    private lateinit var context: Context
    private lateinit var watchdogService: PermissionWatchdogService
    private lateinit var sessionRepository: SessionRepository

    @Before
    fun setup() {
        TestLogTree.clearLogs()
        Timber.uprootAll()
        Timber.plant(TestLogTree())

        context = ApplicationProvider.getApplicationContext()
        sessionRepository = mockk(relaxed = true)

        mockkObject(PermissionChecker)
    }

    @After
    fun teardown() {
        unmockkAll()
    }

    @Test
    fun `Integration Flow - Watchdog polling triggers enforcement when permissions revoked`() = runTest {
        watchdogService = Robolectric.buildService(PermissionWatchdogService::class.java).get()
        try {
            watchdogService.onCreate()

            watchdogService.ioDispatcher = StandardTestDispatcher(testScheduler)

            val scopeField = PermissionWatchdogService::class.java.getDeclaredField("serviceScope")
            scopeField.isAccessible = true
            val oldScope = scopeField.get(watchdogService) as CoroutineScope
            oldScope.cancel()
            scopeField.set(watchdogService, CoroutineScope(SupervisorJob() + watchdogService.ioDispatcher))

            val repoField = PermissionWatchdogService::class.java.getDeclaredField("sessionRepository")
            repoField.isAccessible = true
            repoField.set(watchdogService, sessionRepository)

            val activeSession = Session(
                id = 200L,
                status = SessionStatus.ACTIVE,
                startedAt = System.currentTimeMillis() - 10_000,
                expiresAt = System.currentTimeMillis() + 86_400_000,
                unlockedEarly = false,
                unlockRequestedAt = null,
                createdAt = System.currentTimeMillis() - 10_000
            )
            coEvery { sessionRepository.getActiveSessionSync() } returns activeSession

            every { PermissionChecker.isUsageAccessGranted(any()) } returns true
            every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
            every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
            every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

            watchdogService.onStartCommand(Intent(), 0, 1)
            runCurrent()

            advanceTimeBy(1_000L)
            runCurrent()

            val shadowApp = shadowOf(context as android.app.Application)
            val enforcementIntent = shadowApp.nextStartedService
            assertNull("Enforcement should not start when permissions are granted", enforcementIntent)

            // Revoke Usage Access
            every { PermissionChecker.isUsageAccessGranted(any()) } returns false

            advanceTimeBy(1_000L)
            runCurrent()

            var foundEnforcement = false
            var s = shadowApp.nextStartedService
            val startedList = mutableListOf<String>()
            while (s != null) {
                startedList.add(s.component?.className ?: "null")
                if (s.component?.className == PermissionEnforcementService::class.java.name) {
                    foundEnforcement = true
                    assertEquals("com.focuslock.action.START_ENFORCEMENT", s.action)
                    break
                }
                s = shadowApp.nextStartedService
            }

            if (!foundEnforcement) {
                val logs = TestLogTree.getLogs()
                throw RuntimeException("Enforcement not found! Started services: $startedList. Logs:\n${logs.joinToString("\n")}")
            }
        } finally {
            watchdogService.onDestroy()
        }
    }
}
