package com.focuslock.service.overlay

import android.app.NotificationManager
import android.content.Intent
import android.os.Build
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import com.focuslock.ui.overlay.PermissionRepairActivity
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class BlockingOverlayServiceTest {

    private fun overlayIntent(reason: String, term: String): Intent {
        return Intent(ApplicationProvider.getApplicationContext(), BlockingOverlayService::class.java).apply {
            action = BlockingOverlayService.ACTION_SHOW_OVERLAY
            putExtra(BlockingOverlayService.EXTRA_MATCHED_TERM, term)
            putExtra(BlockingOverlayService.EXTRA_BLOCK_REASON, reason)
            putExtra(BlockingOverlayService.EXTRA_TIME_REMAINING, 60_000L)
        }
    }

    @Test
    fun `initial KEYWORD_MATCH display does not launch Home while APP_BLOCKED does`() {
        val keywordService = spyk(Robolectric.buildService(BlockingOverlayService::class.java).create().get(), recordPrivateCalls = true)
        BlockingOverlayService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(keywordService, mockk<WindowManager>(relaxed = true))
        }
        keywordService.onStartCommand(overlayIntent("KEYWORD_MATCH", "bet"), 0, 1)
        verify(exactly = 0) { keywordService.startActivity(any()) }

        // Updating attached overlay with APP_BLOCKED must launch Home, while KEYWORD_MATCH update does not.
        keywordService.onStartCommand(overlayIntent("KEYWORD_MATCH", "poker"), 0, 2)
        verify(exactly = 0) { keywordService.startActivity(any()) }

        keywordService.onStartCommand(overlayIntent("APP_BLOCKED", "com.example.app"), 0, 3)
        verify(exactly = 1) { keywordService.startActivity(any()) }
        verify(exactly = 1) {
            BlockingOverlayService::class.java.getDeclaredField("windowManager").let {
                it.isAccessible = true
                (it.get(keywordService) as WindowManager)
            }.addView(any(), any())
        }
    }

    @Test
    fun `failed addView does not mark composeView attached and retries attach on next show`() {
        val service = spyk(Robolectric.buildService(BlockingOverlayService::class.java).create().get(), recordPrivateCalls = true)
        val wm = mockk<WindowManager>(relaxed = true)
        var attempts = 0
        every { wm.addView(any(), any()) } answers {
            attempts++
            if (attempts == 1) throw WindowManager.BadTokenException("window unavailable")
        }
        BlockingOverlayService::class.java.getDeclaredField("windowManager").apply {
            isAccessible = true
            set(service, wm)
        }
        val composeField = BlockingOverlayService::class.java.getDeclaredField("composeView").apply {
            isAccessible = true
        }

        service.onStartCommand(overlayIntent("APP_BLOCKED", "com.example.app"), 0, 1)
        assertNull(composeField.get(service))
        verify(exactly = 0) { service.startActivity(any()) }

        service.onStartCommand(overlayIntent("APP_BLOCKED", "com.example.app"), 0, 2)
        assertNotNull(composeField.get(service))
        verify(exactly = 2) { wm.addView(any(), any()) }
        verify(exactly = 1) { service.startActivity(any()) }
    }

    @Test
    fun `notification repair action targets PermissionRepairActivity`() {
        val service = Robolectric.buildService(BlockingOverlayService::class.java).create().get()
        val notification = BlockingOverlayService::class.java
            .getDeclaredMethod("createNotification")
            .apply { isAccessible = true }
            .invoke(service) as android.app.Notification

        val repairAction = (0 until NotificationCompat.getActionCount(notification))
            .mapNotNull { NotificationCompat.getAction(notification, it) }
            .firstOrNull { it.title == "Repair Permissions" }
        assertNotNull(repairAction)
        val pendingIntent = repairAction!!.actionIntent
        val savedIntent = shadowOf(pendingIntent).savedIntent
        assertEquals(PermissionRepairActivity::class.java.name, savedIntent.component?.className)
        assertEquals(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK,
            savedIntent.flags
        )
    }
}
