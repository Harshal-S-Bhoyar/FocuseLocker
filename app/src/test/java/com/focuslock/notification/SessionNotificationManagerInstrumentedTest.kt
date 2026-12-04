package com.focuslock.notification

import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SessionNotificationManagerInstrumentedTest {

    @Test
    fun notificationUsesAppOwnedSmallIcon() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val notification = SessionNotificationManager(context).getNotification(60_000L)

        assertNotEquals(0, notification.smallIcon.resId)
    }

    @Test
    fun scheduleCheckForegroundInfoBuildsValidLowPriorityNotification() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val info = SessionNotificationManager(context).getScheduleCheckForegroundInfo()
        val notification = info.notification

        assertEquals(SessionNotificationManager.SCHEDULE_CHECK_NOTIFICATION_ID, info.notificationId)
        assertEquals(1007, info.notificationId)
        assertEquals(SessionNotificationManager.CHANNEL_ID, notification.channelId)
        assertNotEquals(0, notification.smallIcon?.resId ?: 0)
        val title = notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
        assertFalse(title.isNullOrBlank())
        assertFalse(text.isNullOrBlank())
    }
}
