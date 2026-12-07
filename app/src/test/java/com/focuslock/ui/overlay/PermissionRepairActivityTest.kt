package com.focuslock.ui.overlay

import android.content.Intent
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import com.focuslock.MainActivity
import com.focuslock.util.PermissionChecker
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class PermissionRepairActivityTest {

    @Before
    fun setup() {
        mockkObject(PermissionChecker)
    }

    @After
    fun teardown() {
        unmockkAll()
    }

    @Test
    fun `onResume finishes activity if all permissions are granted`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        every { PermissionChecker.isBatteryOptimizationIgnored(any()) } returns true

        val controller = Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()
        val activity = controller.get()

        assertTrue(activity.isFinishing)
    }

    @Test
    fun `onResume keeps activity open if overlay is denied`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns false
        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        every { PermissionChecker.isBatteryOptimizationIgnored(any()) } returns true

        val controller = Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()
        val activity = controller.get()

        assertFalse(activity.isFinishing)
    }

    @Test
    fun `onResume keeps activity open if usage access is denied`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isUsageAccessGranted(any()) } returns false
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        every { PermissionChecker.isBatteryOptimizationIgnored(any()) } returns true

        val controller = Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()
        val activity = controller.get()

        assertFalse(activity.isFinishing)
    }

    @Test
    fun `repair completion returns to MainActivity so it restores the destination`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true
        every { PermissionChecker.isBatteryOptimizationIgnored(any()) } returns true

        val controller = Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()
        val started = shadowOf(controller.get()).nextStartedActivity

        assertNotNull("repair completion must relaunch MainActivity", started)
        assertEquals(MainActivity::class.java.name, started.component?.className)
    }

    @Test
    fun `createIntent returns correct flags`() {
        val intent = PermissionRepairActivity.createIntent(ApplicationProvider.getApplicationContext())
        assertEquals(PermissionRepairActivity::class.java.name, intent.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK, intent.flags)
    }

    @Test
    fun `onResume stops active BlockingOverlayService when a required permission is missing`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isUsageAccessGranted(any()) } returns false
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        val controller = Robolectric.buildActivity(
            PermissionRepairActivity::class.java,
            PermissionRepairActivity.createIntent(ApplicationProvider.getApplicationContext())
        ).setup()
        val activity = controller.get()

        assertFalse(activity.isFinishing)
        val stoppedService = shadowOf(activity.application).nextStoppedService
        assertEquals(
            com.focuslock.service.overlay.BlockingOverlayService::class.java.name,
            stoppedService?.component?.className
        )
    }

    @Test
    fun `launchSettingsSafely ignores ActivityNotFoundException without crashing`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns false
        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        val controller = Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()
        val activity = io.mockk.spyk(controller.get())
        every { activity.startActivity(any()) } throws android.content.ActivityNotFoundException("missing handler")

        PermissionRepairActivity::class.java
            .getDeclaredMethod("launchSettingsSafely", Intent::class.java)
            .apply { isAccessible = true }
            .invoke(activity, Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION))

        io.mockk.verify(exactly = 1) { activity.startActivity(any()) }
    }

    @Test
    fun `finishRepairCleanly restarts active watchdog and vpn services when session is active`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        every { PermissionChecker.isUsageAccessGranted(any()) } returns true
        every { PermissionChecker.isDeviceAdminEnabled(any()) } returns true
        every { PermissionChecker.isVpnPermissionGranted(any()) } returns true

        val stateStore = io.mockk.mockk<com.focuslock.domain.session.SessionEnforcementStateStore>(relaxed = true)
        every { stateStore.isSessionActive() } returns true
        val entryPoint = io.mockk.mockk<com.focuslock.di.BlockingServiceEntryPoint>()
        every { entryPoint.sessionEnforcementStateStore() } returns stateStore

        io.mockk.mockkStatic(dagger.hilt.android.EntryPointAccessors::class)
        every {
            dagger.hilt.android.EntryPointAccessors.fromApplication(
                any(),
                com.focuslock.di.BlockingServiceEntryPoint::class.java
            )
        } returns entryPoint

        mockkObject(com.focuslock.data.session.SessionRuntimeController.Companion)
        io.mockk.justRun { com.focuslock.data.session.SessionRuntimeController.retryActiveServicesIfNeeded(any()) }

        Robolectric.buildActivity(PermissionRepairActivity::class.java).setup()

        io.mockk.verify(exactly = 1) {
            com.focuslock.data.session.SessionRuntimeController.retryActiveServicesIfNeeded(any())
        }
    }
}
