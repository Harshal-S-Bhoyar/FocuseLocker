package com.focuslock.data.session

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.notification.SessionNotificationManager
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionRuntimeControllerInstrumentedTest {

    @Test
    fun stopRuntimeClearsEnforcementState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val stateStore = FakeSessionEnforcementStateStore(isActive = true)
        val controller = SessionRuntimeController(
            context = context,
            notificationManager = SessionNotificationManager(context),
            enforcementStateStore = stateStore
        )

        controller.stopRuntime()

        assertFalse(stateStore.isSessionActive())
    }

    @Test
    fun sameBootRecoveryPreservesExistingMonotonicDeadlineAndNewBootReanchors() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 7)
        val store = PreferencesSessionEnforcementStateStore(context)
        val controller = SessionRuntimeController(
            context = context,
            notificationManager = SessionNotificationManager(context),
            enforcementStateStore = store
        )

        val t0Elapsed = android.os.SystemClock.elapsedRealtime()
        controller.startRuntime(3_600_000L)

        // Simulate wall-clock pushed forward 59m during same-boot recovery: must keep ~1h monotonic anchor.
        controller.startRuntime(60_000L)
        val sameBootRemaining = store.getEffectiveRemainingMillis(
            expiresAtWallMs = 1_000L + 60_000L,
            nowWallMs = 1_000L,
            nowElapsedMs = t0Elapsed,
            bootCount = 7
        )
        org.junit.Assert.assertTrue(sameBootRemaining >= 3_500_000L)

        // New boot establishes a fresh anchor.
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 8)
        controller.startRuntime(60_000L)
        val newBootRemaining = store.getEffectiveRemainingMillis(
            expiresAtWallMs = 1_000L + 60_000L,
            nowWallMs = 1_000L,
            nowElapsedMs = android.os.SystemClock.elapsedRealtime(),
            bootCount = 8
        )
        org.junit.Assert.assertTrue(newBootRemaining <= 60_000L)
    }

    @Test
    fun sameBootExtensionRefreshesMonotonicDeadlineAcrossWallClockJump() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        android.provider.Settings.Global.putInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, 9)
        val store = PreferencesSessionEnforcementStateStore(context)
        val controller = SessionRuntimeController(
            context = context,
            notificationManager = SessionNotificationManager(context),
            enforcementStateStore = store
        )

        val t0Elapsed = android.os.SystemClock.elapsedRealtime()
        controller.startRuntime(600_000L) // 10m initial session
        controller.refreshMonotonicDeadline(3_600_000L) // extended to 60m on same boot

        val remainingAfterWallJump = store.getEffectiveRemainingMillis(
            expiresAtWallMs = 1_000L,
            nowWallMs = 7_200_000L, // wall clock jumped +2h forward
            nowElapsedMs = t0Elapsed,
            bootCount = 9
        )
        org.junit.Assert.assertTrue(remainingAfterWallJump >= 3_500_000L)
    }

    @Test
    fun retryVpnIfPermittedStartsFocusVpnServiceWhenGrantedAndNotRunning() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        io.mockk.mockkObject(com.focuslock.util.PermissionChecker)
        try {
            io.mockk.every { com.focuslock.util.PermissionChecker.isVpnPermissionGranted(any()) } returns true
            com.focuslock.service.vpn.FocusVpnService.isVpnRunning = false

            SessionRuntimeController.retryVpnIfPermitted(context)

            val started = org.robolectric.Shadows.shadowOf(context as android.app.Application).nextStartedService
            org.junit.Assert.assertEquals(
                com.focuslock.service.vpn.FocusVpnService::class.java.name,
                started?.component?.className
            )
        } finally {
            io.mockk.unmockkObject(com.focuslock.util.PermissionChecker)
        }
    }

    @Test
    fun retryActiveServicesIfNeededStartsWatchdogWhenStopped() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        io.mockk.mockkObject(com.focuslock.util.PermissionChecker)
        try {
            io.mockk.every { com.focuslock.util.PermissionChecker.isVpnPermissionGranted(any()) } returns true
            com.focuslock.service.vpn.FocusVpnService.isVpnRunning = true
            com.focuslock.service.watchdog.PermissionWatchdogService.isWatchdogRunning = false

            SessionRuntimeController.retryActiveServicesIfNeeded(context)

            val started = org.robolectric.Shadows.shadowOf(context as android.app.Application).nextStartedService
            org.junit.Assert.assertEquals(
                com.focuslock.service.watchdog.PermissionWatchdogService::class.java.name,
                started?.component?.className
            )
        } finally {
            com.focuslock.service.vpn.FocusVpnService.isVpnRunning = false
            io.mockk.unmockkObject(com.focuslock.util.PermissionChecker)
        }
    }

    private class FakeSessionEnforcementStateStore(
        private var isActive: Boolean
    ) : SessionEnforcementStateStore {
        private var breachCount = 0
        private var penaltyEndTime = 0L
        private var browserForeground = false
        private var repairGraceUntilMs = 0L
        private var repairUiForeground = false
        private var privateDnsActive = false
        private val privateDnsFlow = kotlinx.coroutines.flow.MutableStateFlow(false)

        override fun isSessionActive(): Boolean = isActive

        override fun setSessionActive(isActive: Boolean) {
            this.isActive = isActive
        }

        override fun getBreachCount(): Int = breachCount
        override fun incrementBreachCount() { breachCount++ }
        override fun resetBreachCount() { breachCount = 0 }
        override fun getPenaltyEndTime(): Long = penaltyEndTime
        override fun setPenaltyEndTime(timeMillis: Long) { penaltyEndTime = timeMillis }
        override fun isBrowserForeground(): Boolean = browserForeground
        override fun setBrowserForeground(isForeground: Boolean) { browserForeground = isForeground }
        override fun getRepairGraceUntilMs(): Long = repairGraceUntilMs
        override fun setRepairGraceUntilMs(untilMs: Long) { repairGraceUntilMs = untilMs }
        override fun isRepairUiForeground(): Boolean = repairUiForeground
        override fun setRepairUiForeground(isForeground: Boolean) { repairUiForeground = isForeground }
        override fun isPrivateDnsActive(): Boolean = privateDnsActive
        override fun setPrivateDnsActive(active: Boolean) {
            privateDnsActive = active
            privateDnsFlow.value = active
        }
        override fun privateDnsActiveFlow(): kotlinx.coroutines.flow.StateFlow<Boolean> = privateDnsFlow
    }
}
