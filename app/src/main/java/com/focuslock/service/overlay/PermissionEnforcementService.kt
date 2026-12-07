package com.focuslock.service.overlay

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import androidx.annotation.VisibleForTesting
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
import com.focuslock.di.BlockingServiceEntryPoint
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.service.watchdog.PermissionWatchdogService
import com.focuslock.ui.overlay.PermissionEnforcementScreen
import com.focuslock.ui.overlay.PermissionRepairActivity
import com.focuslock.ui.theme.FocusLockTheme
import com.focuslock.util.OemAutostartHelper
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import timber.log.Timber

class PermissionEnforcementService : Service(), LifecycleOwner, ViewModelStoreOwner, SavedStateRegistryOwner {

    companion object {
        const val ACTION_START = "com.focuslock.action.START_ENFORCEMENT"
        const val ACTION_STOP = "com.focuslock.action.STOP_ENFORCEMENT"
        const val EXTRA_REQUIRE_ACTIVE_SESSION = "com.focuslock.extra.REQUIRE_ACTIVE_SESSION"
        private const val NOTIFICATION_ID = 1004
        private const val CHANNEL_ID = "enforcement_overlay_channel"
        private const val TAG = "SVC_ENFORCEMENT"

        @Volatile
        private var activeInstance: java.lang.ref.WeakReference<PermissionEnforcementService>? = null

        fun hideOverlayIfAttached() {
            val instance = activeInstance?.get() ?: return
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                instance.hideOverlay()
            } else {
                instance.serviceScope.launch { instance.hideOverlay() }
            }
        }

        fun start(context: Context, requireActiveSession: Boolean = false): Boolean {
            if (!PermissionChecker.isOverlayPermissionGranted(context)) {
                Timber.tag(TAG).w("start: Overlay permission not granted. Aborting service start.")
                return PermissionWatchdogService.postCriticalRepairNotification(context)
            }
            if (requireActiveSession) {
                val store = runCatching {
                    EntryPointAccessors.fromApplication(context.applicationContext, BlockingServiceEntryPoint::class.java)
                        .sessionEnforcementStateStore()
                }.getOrNull()
                if (store != null && !store.isSessionActive()) {
                    Timber.tag(TAG).d("start: Session no longer active. Aborting service start.")
                    return false
                }
            }
            val intent = Intent(context, PermissionEnforcementService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_REQUIRE_ACTIVE_SESSION, requireActiveSession)
            }
            return try {
                context.startForegroundService(intent)
                true
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is android.app.ForegroundServiceStartNotAllowedException) {
                    Timber.tag(TAG).e(e, "start: foreground service rejected on Android 12+")
                } else {
                    Timber.tag(TAG).e(e, "start: foreground service rejected")
                }
                PermissionWatchdogService.postCriticalRepairNotification(context)
            }
        }

        fun stop(context: Context) {
            Timber.tag(TAG).d("stop: Stopping PermissionEnforcementService")
            context.stopService(Intent(context, PermissionEnforcementService::class.java))
        }
    }

    private lateinit var windowManager: WindowManager
    private var composeView: ComposeView? = null

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val store = ViewModelStore()
    private val savedStateRegistryController = SavedStateRegistryController.create(this)

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val viewModelStore: ViewModelStore get() = store
    override val savedStateRegistry: SavedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private val serviceScope = CoroutineScope(Dispatchers.Main + Job())
    private var pollingJob: Job? = null

    @VisibleForTesting
    internal var gracePeriodEndTime = 0L

    private var requireActiveSession = false

    private val stateStore: SessionEnforcementStateStore? by lazy { resolveStateStore() }

    private fun currentStateStore(): SessionEnforcementStateStore? = stateStore ?: resolveStateStore()

    private fun resolveStateStore(): SessionEnforcementStateStore? {
        return runCatching {
            EntryPointAccessors.fromApplication(applicationContext, BlockingServiceEntryPoint::class.java)
                .sessionEnforcementStateStore()
        }.onFailure {
            Timber.tag(TAG).e(it, "resolveStateStore: failed to resolve EntryPoint")
        }.getOrNull()
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = java.lang.ref.WeakReference(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager

        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        createNotificationChannel()
        if (Build.VERSION.SDK_INT >= 34) {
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
        if (intent?.action == ACTION_STOP) {
            hideOverlay()
            stopSelf()
            return START_NOT_STICKY
        }

        if (intent?.action == ACTION_START) {
            requireActiveSession = intent.getBooleanExtra(EXTRA_REQUIRE_ACTIVE_SESSION, false)
            if (requireActiveSession && currentStateStore()?.isSessionActive() == false) {
                Timber.tag(TAG).d("onStartCommand: Session no longer active. Stopping enforcement.")
                hideOverlay()
                stopSelf()
                return START_NOT_STICKY
            }
            if (!isRepairSuppressed()) {
                showOverlay()
            }
            startPolling()
        }

        return START_NOT_STICKY
    }

    private fun allCriticalPermissionsGranted(): Boolean {
        return PermissionChecker.areAllCriticalPermissionsGranted(this)
    }

    private fun isRepairSuppressed(): Boolean {
        val nowMs = System.currentTimeMillis()
        val storeRef = currentStateStore()
        if (storeRef != null) {
            return storeRef.isRepairUiForeground() ||
                ForegroundPolicyEvaluator.isRepairGraceActive(nowMs, storeRef.getRepairGraceUntilMs())
        }
        return nowMs < gracePeriodEndTime
    }

    private fun startPolling() {
        if (pollingJob?.isActive == true) return

        pollingJob = serviceScope.launch {
            while (isActive) {
                if (allCriticalPermissionsGranted() ||
                    (requireActiveSession && currentStateStore()?.isSessionActive() == false)
                ) {
                    hideOverlay()
                    stopSelf()
                    break
                } else if (composeView != null && isRepairSuppressed()) {
                    hideOverlay()
                } else if (composeView == null && !isRepairSuppressed()) {
                    showOverlay()
                }
                delay(2000L)
            }
        }
    }

    private fun showOverlay() {
        if (composeView != null) return

        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.STARTED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        }
        if (!lifecycleRegistry.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        }

        val view = ComposeView(this).apply {
            setViewTreeLifecycleOwner(this@PermissionEnforcementService)
            setViewTreeSavedStateRegistryOwner(this@PermissionEnforcementService)
            setViewTreeViewModelStoreOwner(this@PermissionEnforcementService)

            setContent {
                FocusLockTheme {
                    PermissionEnforcementScreen(
                        showAutostartOption = OemAutostartHelper.getAutostartIntentsList(this@PermissionEnforcementService).isNotEmpty(),
                        onRepairPermissions = { openPermissionRepair() },
                        onEnableAutostart = { onEnableAutostart() }
                    )
                }
            }
        }

        view.isFocusableInTouchMode = true
        view.setOnKeyListener { _, keyCode, event ->
            if (keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP) {
                val homeIntent = Intent(Intent.ACTION_MAIN).apply {
                    addCategory(Intent.CATEGORY_HOME)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                }
                try {
                    startActivity(homeIntent)
                    hideOverlay()
                    if (PermissionChecker.areAllCriticalPermissionsGranted(this)) {
                        stopSelf()
                    }
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "Failed to launch Home from enforcement overlay")
                }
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
        } catch (e: Exception) {
            view.disposeComposition()
            Timber.tag(TAG).e(e, "Unable to show enforcement overlay")
        }
    }

    @VisibleForTesting
    internal fun openPermissionRepair() {
        val storeRef = currentStateStore()
        val prevLocalGrace = gracePeriodEndTime
        val prevStoreGrace = storeRef?.getRepairGraceUntilMs() ?: 0L
        try {
            val nowMs = System.currentTimeMillis()
            gracePeriodEndTime = nowMs + ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS
            storeRef?.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS, nowMs)
            // Launch while the overlay window is still attached to keep Android 14/15 BAL exemption.
            startActivity(PermissionRepairActivity.createIntent(this))
            hideOverlay()
        } catch (e: Exception) {
            gracePeriodEndTime = prevLocalGrace
            storeRef?.setRepairGraceUntilMs(prevStoreGrace)
            showOverlay()
            Timber.tag(TAG).e(e, "Failed to open PermissionRepairActivity")
        }
    }

    @VisibleForTesting
    internal fun onEnableAutostart() {
        val storeRef = currentStateStore()
        val prevLocalGrace = gracePeriodEndTime
        val prevStoreGrace = storeRef?.getRepairGraceUntilMs() ?: 0L
        val nowMs = System.currentTimeMillis()
        gracePeriodEndTime = nowMs + ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS
        storeRef?.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS, nowMs)
        // Hide overlay only if settings actually launched; keep BAL exemption during startActivity.
        if (OemAutostartHelper.openAutostartSettings(this)) {
            hideOverlay()
        } else {
            gracePeriodEndTime = prevLocalGrace
            storeRef?.setRepairGraceUntilMs(prevStoreGrace)
            Timber.tag(TAG).e("Failed to open autostart settings")
        }
    }

    private fun hideOverlay() {
        composeView?.let {
            try {
                windowManager.removeView(it)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Unable to remove enforcement overlay")
            }
            composeView = null
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (activeInstance?.get() === this) {
            activeInstance = null
        }
        serviceScope.cancel()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
        hideOverlay()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.enforcement_notification_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = getString(R.string.enforcement_notification_channel_desc)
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
            .setContentTitle(getString(R.string.enforcement_overlay_title))
            .setContentText(getString(R.string.enforcement_overlay_description))
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(noOpIntent)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .addAction(0, "Repair Permissions", repairPendingIntent)
            .build()
    }
}
