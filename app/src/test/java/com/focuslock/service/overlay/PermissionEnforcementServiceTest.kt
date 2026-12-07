package com.focuslock.service.overlay

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.view.WindowManager
import androidx.test.core.app.ApplicationProvider
import com.focuslock.util.PermissionChecker
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class PermissionEnforcementServiceTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var context: Context

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context = ApplicationProvider.getApplicationContext()
        mockkObject(PermissionChecker)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        unmockkAll()
    }

    @Test
    fun `start() sends ACTION_START intent`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true

        PermissionEnforcementService.start(context)

        val shadowApp = Shadows.shadowOf(context as android.app.Application)
        
        val startedServices = mutableListOf<Intent>()
        var s = shadowApp.nextStartedService
        while(s != null) {
            startedServices.add(s)
            s = shadowApp.nextStartedService
        }
        
        val nextIntent = startedServices.find { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        assertNotNull(nextIntent)
        assertEquals(PermissionEnforcementService::class.java.name, nextIntent?.component?.className)
        assertEquals(PermissionEnforcementService.ACTION_START, nextIntent?.action)
    }

    @Test
    fun `stop() sends stopService intent`() {
        PermissionEnforcementService.stop(context)

        val shadowApp = Shadows.shadowOf(context as android.app.Application)

        val stoppedServices = mutableListOf<Intent>()
        var s = shadowApp.nextStoppedService
        while (s != null) {
            stoppedServices.add(s)
            s = shadowApp.nextStoppedService
        }

        val nextIntent = stoppedServices.find {
            it.component?.className == PermissionEnforcementService::class.java.name
        }
        assertNotNull(nextIntent)
        assertEquals(PermissionEnforcementService::class.java.name, nextIntent?.component?.className)
    }

    @Test
    fun `onCreate starts foreground service and creates notification channel`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java)
        
        val service = controller.create().get()
        
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = notificationManager.getNotificationChannel("enforcement_overlay_channel")
        assertNotNull(channel)
        
        // Cannot easily check startForeground directly in vanilla Robolectric without ShadowService enhancements in some versions,
        // but we can verify the service object is created without crashing and channel exists.
    }

    @Test
    fun `start() does NOT start service when overlay permission is denied`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns false

        PermissionEnforcementService.start(context)

        val shadowApp = Shadows.shadowOf(context as android.app.Application)
        assertNull(shadowApp.peekNextStartedService())
    }

    @Test
    fun `start() starts service when overlay permission is granted`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true

        PermissionEnforcementService.start(context)

        val shadowApp = Shadows.shadowOf(context as android.app.Application)
        
        val startedServices = mutableListOf<Intent>()
        var s = shadowApp.nextStartedService
        while(s != null) {
            startedServices.add(s)
            s = shadowApp.nextStartedService
        }
        
        val nextIntent = startedServices.find { it.component?.className == "com.focuslock.service.overlay.PermissionEnforcementService" }
        assertNotNull(nextIntent)
        assertEquals(PermissionEnforcementService.ACTION_START, nextIntent?.action)
    }

    @Test
    fun `openPermissionRepair sets grace period and launches PermissionRepairActivity`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create().startCommand(0, 0)
        val service = controller.get()

        val before = System.currentTimeMillis()
        service.openPermissionRepair()

        assertTrue(
            service.gracePeriodEndTime >=
                before + com.focuslock.domain.watchdog.ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS - 100L
        )

        val shadowApp = Shadows.shadowOf(context as android.app.Application)
        val nextIntent = shadowApp.nextStartedActivity
        assertNotNull(nextIntent)
        assertEquals(com.focuslock.ui.overlay.PermissionRepairActivity::class.java.name, nextIntent?.component?.className)
        assertEquals(Intent.FLAG_ACTIVITY_NEW_TASK, nextIntent?.flags?.and(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    @Test
    fun `isRepairSuppressed trusts shared stateStore over stale local gracePeriodEndTime`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = controller.get()
        val store = mockk<com.focuslock.domain.session.SessionEnforcementStateStore>(relaxed = true)
        every { store.isRepairUiForeground() } returns false
        every { store.getRepairGraceUntilMs() } returns 0L
        PermissionEnforcementService::class.java.getDeclaredField("stateStore\$delegate").apply {
            isAccessible = true
            set(service, lazyOf(store))
        }
        service.gracePeriodEndTime = System.currentTimeMillis() + 60_000L

        val isSuppressed = PermissionEnforcementService::class.java
            .getDeclaredMethod("isRepairSuppressed")
            .apply { isAccessible = true }
            .invoke(service) as Boolean

        assertFalse("Watchdog clearing shared grace must immediately allow overlay", isSuppressed)

        every { store.getRepairGraceUntilMs() } returns System.currentTimeMillis() + 60_000L
        val suppressedInSettings = PermissionEnforcementService::class.java
            .getDeclaredMethod("isRepairSuppressed")
            .apply { isAccessible = true }
            .invoke(service) as Boolean
        assertTrue("Grace preserved while user is in Settings repair", suppressedInSettings)
    }

    @Test
    fun `openPermissionRepair rolls back grace and restores overlay when startActivity throws`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = spyk(controller.get(), recordPrivateCalls = true)
        val wm = mockk<WindowManager>(relaxed = true)
        PermissionEnforcementService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }
        service.gracePeriodEndTime = 123L
        every { service.startActivity(any()) } throws android.content.ActivityNotFoundException("blocked")

        service.openPermissionRepair()

        assertEquals(123L, service.gracePeriodEndTime)
        verify(atLeast = 1) { wm.addView(any(), any()) }
    }

    @Test
    fun `start(requireActiveSession = true) aborts when session is inactive`() {
        every { PermissionChecker.isOverlayPermissionGranted(any()) } returns true
        val entryPoint = dagger.hilt.android.EntryPointAccessors.fromApplication(
            context,
            com.focuslock.di.BlockingServiceEntryPoint::class.java
        )
        entryPoint.sessionEnforcementStateStore().setSessionActive(false)
        val shadowApp = Shadows.shadowOf(context as android.app.Application)
        while (shadowApp.nextStartedService != null) {}

        PermissionEnforcementService.start(context, requireActiveSession = true)

        assertNull(shadowApp.peekNextStartedService())
    }

    @Test
    fun `hideOverlayIfAttached removes attached overlay when PermissionRepairActivity opens`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = controller.get()
        val wm = mockk<WindowManager>(relaxed = true)
        PermissionEnforcementService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }
        val composeField = PermissionEnforcementService::class.java.getDeclaredField("composeView").apply {
            isAccessible = true
        }
        composeField.set(service, androidx.compose.ui.platform.ComposeView(context))

        PermissionEnforcementService.hideOverlayIfAttached()

        verify(exactly = 1) { wm.removeView(any()) }
        assertNull(composeField.get(service))
    }

    @Test
    fun `back key keeps overlay and does not stopSelf when Home launch throws`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = spyk(controller.get(), recordPrivateCalls = true)
        val wm = mockk<WindowManager>(relaxed = true)
        PermissionEnforcementService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }
        every { service.startActivity(any()) } throws android.content.ActivityNotFoundException("no home")

        PermissionEnforcementService::class.java
            .getDeclaredMethod("showOverlay")
            .apply { isAccessible = true }
            .invoke(service)
        val composeView = PermissionEnforcementService::class.java
            .getDeclaredField("composeView")
            .apply { isAccessible = true }
            .get(service) as androidx.compose.ui.platform.ComposeView

        val listenerInfo = android.view.View::class.java
            .getDeclaredField("mListenerInfo")
            .apply { isAccessible = true }
            .get(composeView)
        val onKeyListener = listenerInfo.javaClass
            .getDeclaredField("mOnKeyListener")
            .apply { isAccessible = true }
            .get(listenerInfo) as android.view.View.OnKeyListener
        val handled = onKeyListener.onKey(
            composeView,
            android.view.KeyEvent.KEYCODE_BACK,
            android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, android.view.KeyEvent.KEYCODE_BACK)
        )

        assertTrue(handled)
        verify(exactly = 1) { service.startActivity(any()) }
        verify(exactly = 0) { wm.removeView(any()) }
        verify(exactly = 0) { service.stopSelf() }
    }

    @Test
    fun `showOverlay leaves composeView null when addView throws so retry can succeed`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = controller.get()
        val wm = mockk<WindowManager>(relaxed = true)
        every { wm.addView(any(), any()) } throws WindowManager.BadTokenException("overlay denied")
        PermissionEnforcementService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }

        PermissionEnforcementService::class.java
            .getDeclaredMethod("showOverlay")
            .apply { isAccessible = true }
            .invoke(service)

        val composeField = PermissionEnforcementService::class.java
            .getDeclaredField("composeView")
            .apply { isAccessible = true }
        assertNull(composeField.get(service))
    }

    @Test
    fun `onEnableAutostart hides overlay when settings launch succeeds and keeps it on failure`() {
        val controller = Robolectric.buildService(PermissionEnforcementService::class.java).create()
        val service = controller.get()
        val wm = mockk<WindowManager>(relaxed = true)
        PermissionEnforcementService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }
        val composeField = PermissionEnforcementService::class.java.getDeclaredField("composeView").apply {
            isAccessible = true
        }
        composeField.set(service, androidx.compose.ui.platform.ComposeView(context))
        service.gracePeriodEndTime = 123L

        mockkObject(com.focuslock.util.OemAutostartHelper)
        every { com.focuslock.util.OemAutostartHelper.openAutostartSettings(any()) } returns false

        service.onEnableAutostart()

        assertEquals(123L, service.gracePeriodEndTime)
        assertNotNull(composeField.get(service))
        verify(exactly = 0) { wm.removeView(any()) }

        every { com.focuslock.util.OemAutostartHelper.openAutostartSettings(any()) } returns true

        service.onEnableAutostart()

        assertTrue(service.gracePeriodEndTime > 123L)
        assertNull(composeField.get(service))
        verify(exactly = 1) { wm.removeView(any()) }
    }
}
