package com.focuslock.notification

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.ForegroundInfo
import com.focuslock.R
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import java.util.concurrent.TimeUnit

@Singleton
class SessionNotificationManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    companion object {
        const val CHANNEL_ID = "focuslock_session_channel"
        const val NOTIFICATION_ID = 1001
        // 1002 is taken by BlockingOverlayService's foreground notification; a
        // collision there would silently replace the scheduled-start notice.
        const val SCHEDULE_NOTICE_ID = 1005
        const val SCHEDULE_CHECK_NOTIFICATION_ID = 1007
    }

    private val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    init {
        createChannel()
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = context.getString(R.string.notification_channel_description)
        }
        notificationManager.createNotificationChannel(channel)
    }

    fun getNotification(remainingMillis: Long): Notification {
        val hours = TimeUnit.MILLISECONDS.toHours(remainingMillis)
        val minutes = TimeUnit.MILLISECONDS.toMinutes(remainingMillis) % 60
        
        val remainingText = when {
            hours > 0 -> context.getString(R.string.notification_remaining_hours, hours, minutes)
            minutes > 0 -> context.getString(R.string.notification_remaining_minutes, minutes)
            remainingMillis > 0 -> context.getString(R.string.notification_remaining_less_than_minute)
            else -> context.getString(R.string.notification_expired)
        }

        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(context.getString(R.string.notification_text, remainingText))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
    }

    fun updateNotification(remainingMillis: Long) {
        if (!PermissionChecker.isNotificationPermissionGranted(context)) return
        notificationManager.notify(NOTIFICATION_ID, getNotification(remainingMillis))
    }

    fun getForegroundInfo(remainingMillis: Long): ForegroundInfo =
        ForegroundInfo(NOTIFICATION_ID, getNotification(remainingMillis))

    fun getScheduleCheckForegroundInfo(): ForegroundInfo {
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setContentTitle(context.getString(R.string.app_name))
            .setContentText(context.getString(R.string.notification_channel_name))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        return ForegroundInfo(SCHEDULE_CHECK_NOTIFICATION_ID, notification)
    }

    fun notifyScheduleFired(ruleLabel: String) {
        if (!PermissionChecker.isNotificationPermissionGranted(context)) return
        val notice = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setContentTitle(context.getString(R.string.notification_title))
            .setContentText(context.getString(R.string.notification_schedule_fired, ruleLabel))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        notificationManager.notify(SCHEDULE_NOTICE_ID, notice)
    }

    fun cancelNotification() {
        notificationManager.cancel(NOTIFICATION_ID)
    }
}
