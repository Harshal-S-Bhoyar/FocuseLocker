package com.focuslock.service.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.IBinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.compose.ui.platform.ComposeView
import androidx.core.app.NotificationCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.focuslock.MainActivity
import com.focuslock.R
import com.focuslock.ui.overlay.BlockingOverlayScreen
import com.focuslock.ui.overlay.PermissionRepairActivity
import com.focuslock.ui.theme.FocusLockTheme
import timber.log.Timber

/**
 * BlockingOverlayService manages the full-screen overlay UI that is shown to the user
 * when they attempt to open a blocked app, access a keyword-blocked domain, or enter
 * protected system settings during an active FocusLock session.
 */
class BlockingOverlayService : Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    companion object {
        const val EXTRA_MATCHED_TERM = OverlayContract.EXTRA_MATCHED_TERM
        const val EXTRA_BLOCK_REASON = OverlayContract.EXTRA_BLOCK_REASON
        const val EXTRA_TIME_REMAINING = OverlayContract.EXTRA_TIME_REMAINING
        const val ACTION_SHOW_OVERLAY = OverlayContract.ACTION_SHOW_OVERLAY
        const val ACTION_HIDE_OVERLAY = OverlayContract.ACTION_HIDE_OVERLAY
        private const val NOTIFICATION_ID = 1002
        private const val CHANNEL_ID = "blocking_overlay_channel"
        private const val TAG = "SVC_OVERLAY"
    }

    private lateinit var windowManager: WindowManager
    private var composeView: ComposeView? = null

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        createNotificationChannel()
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                createNotification(),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, createNotification())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE_OVERLAY) {
            hideOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_SHOW_OVERLAY) {
            val matchedTerm = intent.getStringExtra(EXTRA_MATCHED_TERM)
                ?.take(256)?.replace(Regex("[^\\p{L}\\p{N}\\s.\\-_/]"), "")
                ?: "Unknown"
            val blockReason = intent.getStringExtra(EXTRA_BLOCK_REASON)
                ?.take(256)?.replace(Regex("[^\\p{L}\\p{N}\\s.\\-_/]"), "")
                ?: "Unknown"
            val timeRemaining = intent.getLongExtra(EXTRA_TIME_REMAINING, 0L)
                .coerceIn(0L, 168L * 60L * 60L * 1_000L)
            showOverlay(matchedTerm, blockReason, timeRemaining)
        }

        return START_NOT_STICKY
    }

    private fun showOverlay(matchedTerm: String, blockReason: String, timeRemaining: Long) {
        composeView?.let { existingView ->
            existingView.setContent {
                FocusLockTheme {
                    BlockingOverlayScreen(
                        matchedTerm = matchedTerm,
                        blockReason = blockReason,
                        timeRemainingMillis = timeRemaining,
                        onReturnToApp = { openMainActivity() },
                        onRequestEarlyUnlock = { openUnlockFlow() }
                    )
                }
            }
            if (blockReason != "KEYWORD_MATCH") {
                launchHome()
            }
            return
        }

        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@BlockingOverlayService)
            setViewTreeSavedStateRegistryOwner(this@BlockingOverlayService)
            setViewTreeViewModelStoreOwner(this@BlockingOverlayService)

            setContent {
                FocusLockTheme {
                    BlockingOverlayScreen(
                        matchedTerm = matchedTerm,
                        blockReason = blockReason,
                        timeRemainingMillis = timeRemaining,
                        onReturnToApp = { openMainActivity() },
                        onRequestEarlyUnlock = { openUnlockFlow() }
                    )
                }
            }
        }

        view.isFocusableInTouchMode = true
        view.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                launchHome()
                hideOverlay()
                stopSelf()
                true
            } else {
                false
            }
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.CENTER
        }

        try {
            windowManager.addView(view, params)
            composeView = view
            // Post-addView Home dispatch moves blocked apps out of foreground; skip for domain blocks
            // so a background DNS query cannot bounce an unrelated foreground task to Home.
            if (blockReason != "KEYWORD_MATCH") {
                launchHome()
            }
        } catch (e: Exception) {
            view.disposeComposition()
            Timber.tag(TAG).e(e, "Unable to show blocking overlay")
        }
    }

    private fun launchHome() {
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        try {
            startActivity(homeIntent)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Failed to launch Home from overlay")
        }
    }

    private fun hideOverlay() {
        composeView?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Unable to remove blocking overlay")
            }
            composeView = null
        }
    }

    private fun openMainActivity() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", "active_session")
        }
        startActivity(intent)
        hideOverlay()
        stopSelf()
    }

    private fun openUnlockFlow() {
        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("navigate_to", "early_unlock")
        }
        startActivity(intent)
        hideOverlay()
        stopSelf()
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        hideOverlay()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.overlay_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.overlay_notification_channel_description)
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }

    private fun createNotification(): Notification {
        // ponytail: no-op PendingIntent prevents default tap→App Info navigation
        val noOpIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE
        )

        val repairPendingIntent = PendingIntent.getActivity(
            this,
            1,
            PermissionRepairActivity.createIntent(this),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.overlay_notification_title))
            .setContentText(getString(R.string.overlay_notification_text))
            .setSmallIcon(R.drawable.ic_focuslock_blocking)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(noOpIntent)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .addAction(0, "Repair Permissions", repairPendingIntent)
            .build()
    }
}
