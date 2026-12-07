package com.focuslock.service.watchdog

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationCompat
import com.focuslock.R
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.di.BlockingServiceEntryPoint
import com.focuslock.di.IoDispatcher
import com.focuslock.domain.apps.BlockedAppExclusions
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.service.vpn.FocusVpnService
import com.focuslock.ui.overlay.PermissionRepairActivity
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import timber.log.Timber
import javax.inject.Inject

@AndroidEntryPoint
class PermissionWatchdogService : Service() {

    @Inject
    lateinit var sessionRepository: SessionRepository

    @Inject
    @IoDispatcher
    lateinit var ioDispatcher: CoroutineDispatcher

    @Inject
    lateinit var enforcementStateStore: SessionEnforcementStateStore

    private lateinit var serviceScope: CoroutineScope
    private val pollingJob = java.util.concurrent.atomic.AtomicReference<Job?>(null)

    @Volatile
    @VisibleForTesting
    internal var isInteractive: Boolean = true

    private val resumedPackages = mutableSetOf<String>()
    private val resumedActivities = mutableMapOf<String, ForegroundPolicyEvaluator.ActivityInstanceState>()
    private var eventCursor = ForegroundPolicyEvaluator.EventCursor()
    private var lastPollWallMs = 0L
    private var needsWakeBackfill = true
    private var needsFallbackCheck = true
    private var lastOverlayLaunchMs = 0L
    private val pollGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val pollMutex = kotlinx.coroutines.sync.Mutex()
    private val pendingResetState = java.util.concurrent.atomic.AtomicBoolean(false)
    private val pendingWakeRefresh = java.util.concurrent.atomic.AtomicBoolean(true)
    private var lastRepairNotificationElapsedMs = 0L
    private var lastVpnRetryElapsedMs = 0L

    private val screenStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> onScreenOff()
                Intent.ACTION_SCREEN_ON -> onScreenOn()
            }
        }
    }
    private var receiverRegistered = false

    companion object {
        private const val NOTIFICATION_ID = 4002
        private const val CRITICAL_NOTIFICATION_ID = 4003
        private const val CHANNEL_ID = "watchdog_channel"
        private const val CRITICAL_CHANNEL_ID = "critical_failure_channel"
        private const val TAG = "SVC_WATCHDOG"
        private const val REPAIR_ALERT_COOLDOWN_MS = 60_000L
        private const val VPN_RETRY_COOLDOWN_MS = 10_000L
        private const val MAX_BACKOFF_POLL_MS = 30_000L

        @Volatile
        internal var isWatchdogRunning: Boolean = false

        @Volatile
        internal var isPollingActive: Boolean = false

        fun start(context: Context) {
            Timber.tag(TAG).v("start: Starting PermissionWatchdogService")
            val intent = Intent(context, PermissionWatchdogService::class.java)
            try {
                context.startForegroundService(intent)
            } catch (e: Exception) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && e is ForegroundServiceStartNotAllowedException) {
                    Timber.tag(TAG).e(e, "start: FGS start not allowed on Android 12+")
                } else {
                    Timber.tag(TAG).e(e, "start: Failed to start watchdog FGS")
                }
                postCriticalRepairNotification(context)
            }
        }

        fun stop(context: Context) {
            Timber.tag(TAG).v("stop: Stopping PermissionWatchdogService")
            val intent = Intent(context, PermissionWatchdogService::class.java)
            context.stopService(intent)
        }

        internal fun postCriticalRepairNotification(context: Context): Boolean {
            return try {
                val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                if (manager == null) {
                    Timber.tag(TAG).e("NotificationManager missing; cannot post critical repair alert")
                    return false
                }
                val criticalChannel = NotificationChannel(
                    CRITICAL_CHANNEL_ID,
                    "Critical Alerts",
                    NotificationManager.IMPORTANCE_HIGH
                )
                manager.createNotificationChannel(criticalChannel)

                val repairIntent = PermissionRepairActivity.createIntent(context)
                val repairPendingIntent = PendingIntent.getActivity(
                    context,
                    1,
                    repairIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )

                val notification = NotificationCompat.Builder(context, CRITICAL_CHANNEL_ID)
                    .setContentTitle("FocusLock is Compromised")
                    .setContentText("Please re-grant required permissions to resume protection.")
                    .setSmallIcon(R.drawable.ic_focuslock_secure)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setAutoCancel(true)
                    .setOnlyAlertOnce(true)
                    .setContentIntent(repairPendingIntent)
                    .addAction(0, "Repair", repairPendingIntent)
                    .build()

                manager.notify(CRITICAL_NOTIFICATION_ID, notification)
                PermissionChecker.isNotificationPermissionGranted(context)
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "Failed to post critical repair notification")
                false
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        serviceScope = CoroutineScope(SupervisorJob() + ioDispatcher)
        val powerManager = getSystemService(PowerManager::class.java)
        isInteractive = powerManager?.isInteractive ?: true

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(screenStateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(screenStateReceiver, filter)
        }
        receiverRegistered = true

        createNotificationChannel()
        val noOpIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, com.focuslock.MainActivity::class.java).apply {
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

        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("FocusLock Protection Active")
            .setContentText("Monitoring active session and permissions...")
            .setSmallIcon(R.drawable.ic_focuslock_secure)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(noOpIntent)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .addAction(0, "Repair Permissions", repairPendingIntent)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        isWatchdogRunning = true
        Timber.tag(TAG).d("PermissionWatchdogService created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        isWatchdogRunning = true
        pollGeneration.incrementAndGet()
        pendingWakeRefresh.set(true)
        Timber.tag(TAG).d("PermissionWatchdogService starting (interactive=%s)", isInteractive)
        if (isInteractive) {
            startPolling()
        }
        return START_STICKY
    }

    @VisibleForTesting
    internal fun onScreenOff() {
        // Flip interactivity before the generation bump so a poll that captures the
        // new generation can never observe a stale "interactive" state.
        isInteractive = false
        pollGeneration.incrementAndGet()
        pendingResetState.set(true)
        resolveStateStore()?.setBrowserForeground(false)
        pollingJob.getAndSet(null)?.cancel()
    }

    @VisibleForTesting
    internal fun onScreenOn() {
        isInteractive = true
        pendingWakeRefresh.set(true)
        startPolling()
    }

    private fun resolveStateStore(): SessionEnforcementStateStore? {
        if (::enforcementStateStore.isInitialized) return enforcementStateStore
        return runCatching {
            EntryPointAccessors.fromApplication(applicationContext, BlockingServiceEntryPoint::class.java)
                .sessionEnforcementStateStore()
        }.onFailure {
            Timber.tag(TAG).e(it, "resolveStateStore: failed to resolve EntryPoint")
        }.getOrNull()
    }

    private fun startPolling() {
        val currentJob = pollingJob.get()
        if (currentJob?.isActive == true) return

        val newJob = serviceScope.launch {
            isPollingActive = true
            try {
                var consecutiveFailures = 0
                while (isActive && isInteractive) {
                    var nextDelayMs = ForegroundPolicyEvaluator.WATCHDOG_POLL_INTERVAL_MS
                    try {
                        val shouldContinue = pollMutex.withLock { pollOnce() }
                        if (!shouldContinue) break
                        consecutiveFailures = 0
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        consecutiveFailures++
                        Timber.tag(TAG).e(e, "startPolling: iteration failed (count=%d)", consecutiveFailures)
                        if (consecutiveFailures % 5 == 0) {
                            postCriticalRepairNotification(this@PermissionWatchdogService)
                        }
                        val shift = (consecutiveFailures - 1).coerceAtMost(6)
                        nextDelayMs = (ForegroundPolicyEvaluator.WATCHDOG_POLL_INTERVAL_MS shl shift)
                            .coerceAtMost(MAX_BACKOFF_POLL_MS)
                    }
                    delay(nextDelayMs)
                }
            } finally {
                if (pollingJob.compareAndSet(coroutineContext[Job], null)) {
                    isPollingActive = false
                }
            }
        }
        if (!pollingJob.compareAndSet(currentJob, newJob)) {
            newJob.cancel()
        }
    }

    private fun resetForegroundTrackingLocked() {
        resumedPackages.clear()
        resumedActivities.clear()
        eventCursor = ForegroundPolicyEvaluator.EventCursor()
        lastPollWallMs = 0L
        needsWakeBackfill = true
        needsFallbackCheck = true
    }

    private suspend fun pollOnce(): Boolean {
        if (pendingResetState.compareAndSet(true, false)) {
            resetForegroundTrackingLocked()
        }
        if (pendingWakeRefresh.compareAndSet(true, false)) {
            needsWakeBackfill = true
            needsFallbackCheck = true
        }
        val generation = pollGeneration.get()
        val nowWallMs = System.currentTimeMillis()
        val nowElapsedMs = SystemClock.elapsedRealtime()
        val stateStore = resolveStateStore()
        val session = sessionRepository.getActiveSessionSync()
        val effectiveRemaining = session?.let {
            stateStore?.getEffectiveRemainingMillis(
                expiresAtWallMs = it.expiresAt,
                nowWallMs = nowWallMs,
                nowElapsedMs = nowElapsedMs,
                bootCount = SessionRuntimeController.currentBootCount(this)
            ) ?: (it.expiresAt - nowWallMs)
        } ?: -1L
        val isExpired = session != null && effectiveRemaining <= 0L

        if (session == null || isExpired) {
            Timber.tag(TAG).d("pollOnce: session ended/expired; stopping watchdog")
            stateStore?.setBrowserForeground(false)
            stopSelf()
            return false
        }

        val usageAccessOk = PermissionChecker.isUsageAccessGranted(this)
        val overlayOk = PermissionChecker.isOverlayPermissionGranted(this)
        if (overlayOk) lastRepairNotificationElapsedMs = 0L
        val deviceAdminOk = PermissionChecker.isDeviceAdminEnabled(this)
        val vpnOk = PermissionChecker.isVpnPermissionGranted(this)

        if (stateStore?.isSessionActive() == true &&
            vpnOk &&
            !FocusVpnService.isVpnRunning &&
            (lastVpnRetryElapsedMs == 0L || nowElapsedMs - lastVpnRetryElapsedMs >= VPN_RETRY_COOLDOWN_MS)
        ) {
            lastVpnRetryElapsedMs = nowElapsedMs
            Timber.tag(TAG).w("pollOnce: FocusVpnService not running during active session; retrying start")
            SessionRuntimeController.retryVpnIfPermitted(this)
        }

        val launcherPkg = resolveLauncherPackage()
        var singleShotFallbackPkg: String? = null

        if (isInteractive && usageAccessOk) {
            val usm = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usm != null) {
                val plan = ForegroundPolicyEvaluator.computeQueryStartMs(
                    nowMs = nowWallMs,
                    isWakeOrStart = needsWakeBackfill,
                    cursor = eventCursor,
                    lastPollMs = lastPollWallMs
                )
                eventCursor = plan.cursor
                if (plan.rebuildForegroundState) {
                    resumedPackages.clear()
                    resumedActivities.clear()
                }
                val events = queryUsageEventsList(usm, plan.startMs, nowWallMs)
                if (generation != pollGeneration.get() || !isInteractive) return true
                eventCursor = ForegroundPolicyEvaluator.applyEvents(
                    events = events,
                    resumedPackages = resumedPackages,
                    cursor = eventCursor,
                    resumedActivities = resumedActivities,
                    pausedMeansBackground = Build.VERSION.SDK_INT < Build.VERSION_CODES.Q
                )
                lastPollWallMs = nowWallMs
                needsWakeBackfill = false

                if (needsFallbackCheck && resumedPackages.isEmpty()) {
                    // Query the full lookback, not from session start: an app already
                    // foreground at activation keeps a lastTimeUsed before session start.
                    val lookbackStart =
                        nowWallMs - ForegroundPolicyEvaluator.USAGE_STATS_LOOKBACK_MS
                    val stats = queryUsageStatsList(usm, lookbackStart, nowWallMs)
                    singleShotFallbackPkg = ForegroundPolicyEvaluator.selectFallbackForegroundPackage(
                        stats = stats,
                        launcherPackage = launcherPkg
                    )
                }
                // A cooldown-suppressed candidate must stay available for the next poll.
                needsFallbackCheck = singleShotFallbackPkg != null &&
                    nowElapsedMs - lastOverlayLaunchMs < ForegroundPolicyEvaluator.OVERLAY_COOLDOWN_MS
            } else {
                Timber.tag(TAG).e("pollOnce: UsageStatsManager unavailable while usageAccessOk=true")
                resetForegroundTrackingLocked()
            }
        } else if (isInteractive) {
            // Usage Access lost: stale foreground state and cursor must not survive.
            resetForegroundTrackingLocked()
        }

        val decision = ForegroundPolicyEvaluator.evaluate(
            ForegroundPolicyEvaluator.EvalInput(
                nowMs = nowElapsedMs,
                nowWallClockMs = nowWallMs,
                isInteractive = isInteractive,
                sessionActive = true,
                resumedPackages = resumedPackages.toSet(),
                resumedActivityClasses = resumedActivities.keys.toSet(),
                singleShotFallbackPkg = singleShotFallbackPkg,
                blockedApps = session.selectedAppKeys.toSet(),
                guardedSettingsPackages = BlockedAppExclusions.GUARDED_SETTINGS_PACKAGES,
                settingsPackages = BlockedAppExclusions.SETTINGS_PACKAGES,
                browserPackages = BlockedAppExclusions.SUPPORTED_BROWSERS,
                selfPackage = packageName,
                launcherPackage = launcherPkg,
                usageAccessGranted = usageAccessOk,
                overlayGranted = overlayOk,
                deviceAdminGranted = deviceAdminOk,
                vpnGranted = vpnOk,
                repairGraceUntilMs = stateStore?.getRepairGraceUntilMs() ?: 0L,
                repairUiForeground = stateStore?.isRepairUiForeground() ?: false,
                lastOverlayLaunchMs = lastOverlayLaunchMs
            )
        )

        if (generation != pollGeneration.get() || !isInteractive) return true
        stateStore?.setBrowserForeground(decision.isBrowserForeground)
        if (decision.shouldClearRepairGrace) {
            stateStore?.clearRepairGrace()
        }

        dispatchDecision(decision, nowElapsedMs, effectiveRemaining.coerceAtLeast(0L), singleShotFallbackPkg != null)
        return true
    }

    private fun dispatchDecision(
        decision: ForegroundPolicyEvaluator.ForegroundDecision,
        nowElapsedMs: Long,
        remainingMillis: Long,
        usedFallbackCandidate: Boolean = false
    ) {
        if (decision.shouldStartEnforcementOverlay) {
            PermissionEnforcementService.start(this)
        } else if (decision.shouldPostCriticalNotification) {
            val alertDue = lastRepairNotificationElapsedMs == 0L ||
                nowElapsedMs - lastRepairNotificationElapsedMs >= REPAIR_ALERT_COOLDOWN_MS
            if (alertDue && postCriticalRepairNotification(this)) {
                lastRepairNotificationElapsedMs = nowElapsedMs
            }
        } else if (decision.blockedForegroundPackage != null && decision.blockReason != null) {
            Timber.tag(TAG).d(
                "Launching BlockingOverlayService: term=%s reason=%s",
                decision.blockedForegroundPackage,
                decision.blockReason
            )
            if (SessionRuntimeController.startBlockingOverlay(
                    context = this,
                    matchedTerm = decision.blockedForegroundPackage,
                    blockReason = decision.blockReason,
                    remainingMillis = remainingMillis
                )
            ) {
                lastOverlayLaunchMs = nowElapsedMs
            } else {
                if (usedFallbackCandidate) {
                    needsFallbackCheck = true
                }
                postCriticalRepairNotification(this)
            }
        }
    }

    private fun queryUsageEventsList(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): List<ForegroundPolicyEvaluator.UsageEventSample> {
        return try {
            val result = mutableListOf<ForegroundPolicyEvaluator.UsageEventSample>()
            val usageEvents = usm.queryEvents(startMs, endMs) ?: return result
            val event = android.app.usage.UsageEvents.Event()
            while (usageEvents.hasNextEvent()) {
                usageEvents.getNextEvent(event)
                result.add(
                    ForegroundPolicyEvaluator.UsageEventSample(
                        packageName = event.packageName ?: "",
                        eventType = event.eventType,
                        timestampMs = event.timeStamp,
                        className = event.className
                    )
                )
            }
            result
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "queryUsageEventsList failed")
            emptyList()
        }
    }

    private fun queryUsageStatsList(
        usm: UsageStatsManager,
        startMs: Long,
        endMs: Long
    ): List<ForegroundPolicyEvaluator.UsageStatSample> {
        return try {
            val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startMs, endMs) ?: return emptyList()
            stats.map {
                ForegroundPolicyEvaluator.UsageStatSample(
                    packageName = it.packageName ?: "",
                    lastTimeUsedMs = it.lastTimeUsed
                )
            }
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "queryUsageStatsList failed")
            emptyList()
        }
    }

    private fun resolveLauncherPackage(): String? {
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager?.resolveActivity(home, PackageManager.ResolveInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            packageManager?.resolveActivity(home, 0)
        }
        return info?.activityInfo?.packageName
    }

    override fun onDestroy() {
        isWatchdogRunning = false
        isPollingActive = false
        Timber.tag(TAG).d("PermissionWatchdogService destroyed")
        super.onDestroy()
        pollGeneration.incrementAndGet()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenStateReceiver) }
            receiverRegistered = false
        }
        resolveStateStore()?.setBrowserForeground(false)
        if (::serviceScope.isInitialized) {
            serviceScope.cancel()
        }
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Protection Watchdog",
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(channel)
    }
}
