package com.focuslock.domain.watchdog

import com.focuslock.domain.apps.BlockedAppExclusions

/**
 * Pure Kotlin foreground enforcement evaluator (no Android/data/Timber dependencies).
 * Maps UsageEvents into resumedPackages, enforces repair grace, and picks block/repair actions.
 */
object ForegroundPolicyEvaluator {

    const val WATCHDOG_POLL_INTERVAL_MS = 500L
    const val OVERLAY_COOLDOWN_MS = 1_500L
    const val REPAIR_GRACE_CEILING_MS = 30_000L
    const val WAKE_BACKFILL_MS = 60_000L
    const val STEADY_OVERLAP_MS = 1_000L
    const val STEADY_FALLBACK_WINDOW_MS = 5_000L
    const val USAGE_STATS_LOOKBACK_MS = 3_600_000L

    // API 26-28: MOVE_TO_FOREGROUND (1), MOVE_TO_BACKGROUND (2), KEYGUARD_SHOWN (17, API 28+)
    // API 29+: ACTIVITY_RESUMED (1), ACTIVITY_PAUSED (2), ACTIVITY_STOPPED (23)
    const val EVENT_ACTIVITY_RESUMED = 1
    const val EVENT_ACTIVITY_PAUSED = 2
    const val EVENT_KEYGUARD_SHOWN = 17
    const val EVENT_ACTIVITY_STOPPED = 23

    val PERMISSION_CONTROLLER_PACKAGES = setOf(
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller"
    )
    const val VPN_DIALOGS_PACKAGE = "com.android.vpndialogs"

    private val ALWAYS_EXCLUDED_SYSTEM_PACKAGES = setOf(
        "com.android.systemui",
        "com.android.phone",
        "android"
    )

    data class UsageEventSample(
        val packageName: String,
        val eventType: Int,
        val timestampMs: Long,
        val className: String? = null
    )

    data class UsageStatSample(
        val packageName: String,
        val lastTimeUsedMs: Long
    )

    data class EventCursor(
        val lastProcessedTs: Long = 0L,
        val countProcessedAtTs: Int = 0
    )

    data class ActivityInstanceState(
        val packageName: String,
        var resumeCount: Int = 1,
        var paused: Boolean = false
    )

    data class QueryPlan(
        val startMs: Long,
        val cursor: EventCursor,
        val rebuildForegroundState: Boolean = false
    )

    data class EvalInput(
        // Monotonic (SystemClock.elapsedRealtime) time used for overlay cooldown.
        val nowMs: Long,
        // Wall-clock time used for repair-grace comparisons.
        val nowWallClockMs: Long = nowMs,
        val isInteractive: Boolean,
        val sessionActive: Boolean,
        val resumedPackages: Set<String>,
        val resumedActivityClasses: Set<String> = emptySet(),
        val singleShotFallbackPkg: String? = null,
        val blockedApps: Set<String>,
        val guardedSettingsPackages: Set<String>,
        val settingsPackages: Set<String>,
        val browserPackages: Set<String>,
        val selfPackage: String,
        val launcherPackage: String?,
        val usageAccessGranted: Boolean,
        val overlayGranted: Boolean,
        val deviceAdminGranted: Boolean,
        val vpnGranted: Boolean,
        val repairGraceUntilMs: Long,
        val repairUiForeground: Boolean,
        val lastOverlayLaunchMs: Long
    )

    data class ForegroundDecision(
        val shouldStartEnforcementOverlay: Boolean,
        val shouldPostCriticalNotification: Boolean,
        val shouldClearRepairGrace: Boolean,
        val isBrowserForeground: Boolean,
        val blockedForegroundPackage: String?,
        val blockReason: String?
    )

    fun computeQueryStartMs(
        nowMs: Long,
        isWakeOrStart: Boolean,
        cursor: EventCursor,
        lastPollMs: Long = cursor.lastProcessedTs
    ): QueryPlan {
        if (isWakeOrStart || cursor.lastProcessedTs <= 0L) {
            return QueryPlan(maxOf(0L, nowMs - WAKE_BACKFILL_MS), cursor)
        }
        // Reset watermark if wall-clock jumped backwards.
        if (nowMs < lastPollMs) {
            val reset = EventCursor(0L, 0)
            return QueryPlan(
                startMs = maxOf(0L, nowMs - STEADY_FALLBACK_WINDOW_MS),
                cursor = reset,
                rebuildForegroundState = true
            )
        }
        // A successful event-free poll advances lastPollMs, so an idle foreground app is not a stall.
        if (nowMs - lastPollMs <= WAKE_BACKFILL_MS) {
            val startMs = maxOf(0L, cursor.lastProcessedTs - STEADY_OVERLAP_MS)
            return QueryPlan(startMs, cursor)
        }
        // A real stall exceeds the replayable range; rebuild from the full lookback so a
        // still-foreground browser (resumed before the stall) is replayed from its resume event.
        val reset = EventCursor(0L, 0)
        return QueryPlan(
            startMs = maxOf(0L, nowMs - USAGE_STATS_LOOKBACK_MS),
            cursor = reset,
            rebuildForegroundState = true
        )
    }

    fun applyEvents(
        events: List<UsageEventSample>,
        resumedPackages: MutableSet<String>,
        cursor: EventCursor,
        resumedActivities: MutableMap<String, ActivityInstanceState>? = null,
        pausedMeansBackground: Boolean = true
    ): EventCursor {
        var lastTs = cursor.lastProcessedTs
        var countAtLastTs = cursor.countProcessedAtTs
        var skippedAtEntryTs = 0

        for (event in events) {
            if (event.timestampMs < cursor.lastProcessedTs) {
                continue
            }
            if (event.timestampMs == cursor.lastProcessedTs && skippedAtEntryTs < cursor.countProcessedAtTs) {
                skippedAtEntryTs++
                continue
            }

            if (event.timestampMs > lastTs) {
                lastTs = event.timestampMs
                countAtLastTs = 1
            } else {
                countAtLastTs++
            }

            when (event.eventType) {
                EVENT_ACTIVITY_RESUMED -> {
                    if (event.packageName.isNotBlank()) {
                        if (resumedActivities != null) {
                            val activity = event.className?.takeIf { it.isNotBlank() }
                            if (activity != null) {
                                val state = resumedActivities[activity]
                                if (state == null || state.packageName != event.packageName) {
                                    resumedActivities[activity] = ActivityInstanceState(event.packageName)
                                } else if (state.paused) {
                                    // Resume after pause is a new instance; keep the old count so its
                                    // late STOP cannot remove the replacement.
                                    state.resumeCount++
                                    state.paused = false
                                }
                            }
                        }
                        resumedPackages.add(event.packageName)
                    }
                }
                EVENT_ACTIVITY_PAUSED -> {
                    if (pausedMeansBackground) {
                        removeResumedActivity(
                            packageName = event.packageName,
                            className = event.className,
                            resumedPackages = resumedPackages,
                            resumedActivities = resumedActivities
                        )
                    } else {
                        markActivityPaused(
                            packageName = event.packageName,
                            className = event.className,
                            resumedActivities = resumedActivities
                        )
                    }
                }
                EVENT_ACTIVITY_STOPPED -> {
                    removeResumedActivity(
                        packageName = event.packageName,
                        className = event.className,
                        resumedPackages = resumedPackages,
                        resumedActivities = resumedActivities
                    )
                }
                EVENT_KEYGUARD_SHOWN -> {
                    resumedPackages.clear()
                    resumedActivities?.clear()
                }
            }
        }
        return EventCursor(lastProcessedTs = lastTs, countProcessedAtTs = countAtLastTs)
    }

    private fun markActivityPaused(
        packageName: String,
        className: String?,
        resumedActivities: MutableMap<String, ActivityInstanceState>?
    ) {
        val activity = className?.takeIf { it.isNotBlank() } ?: return
        val state = resumedActivities?.get(activity) ?: return
        if (state.packageName == packageName) {
            state.paused = true
        }
    }

    private fun removeResumedActivity(
        packageName: String,
        className: String?,
        resumedPackages: MutableSet<String>,
        resumedActivities: MutableMap<String, ActivityInstanceState>?
    ) {
        if (resumedActivities == null) {
            resumedPackages.remove(packageName)
            return
        }
        val activity = className?.takeIf { it.isNotBlank() }
        if (activity != null) {
            val state = resumedActivities[activity]
            if (state != null && state.packageName == packageName) {
                if (!state.paused && state.resumeCount > 1) {
                    // Late STOP from an old paused instance while a newer instance is actively resumed.
                    state.resumeCount--
                } else {
                    resumedActivities.remove(activity)
                }
            }
        } else {
            resumedActivities.values.removeAll { it.packageName == packageName }
        }
        // Keep the package while any other activity instance of that package is still live.
        if (resumedActivities.values.none { it.packageName == packageName }) {
            resumedPackages.remove(packageName)
        }
    }

    fun selectFallbackForegroundPackage(
        stats: List<UsageStatSample>,
        launcherPackage: String?
    ): String? {
        var launcherLastTimeUsed = 0L
        if (!launcherPackage.isNullOrBlank()) {
            for (stat in stats) {
                if (stat.packageName == launcherPackage && stat.lastTimeUsedMs > launcherLastTimeUsed) {
                    launcherLastTimeUsed = stat.lastTimeUsedMs
                }
            }
        }
        val latest = stats.maxByOrNull { it.lastTimeUsedMs } ?: return null
        if (latest.packageName.isBlank()) return null
        // Do NOT require lastTimeUsed >= sessionStartedAtMs: an app that was already
        // foreground when the session activated keeps its pre-session lastTimeUsed.
        if (latest.lastTimeUsedMs <= launcherLastTimeUsed) return null
        return latest.packageName
    }

    fun isRepairGraceActive(nowMs: Long, repairGraceUntilMs: Long): Boolean {
        return repairGraceUntilMs > 0L && nowMs < repairGraceUntilMs
    }

    fun isAllowedDuringRepairGrace(
        pkg: String,
        selfPackage: String,
        launcherPackage: String?,
        settingsPackages: Set<String>
    ): Boolean {
        return pkg == selfPackage ||
            pkg == launcherPackage ||
            pkg in settingsPackages ||
            pkg == VPN_DIALOGS_PACKAGE ||
            pkg in PERMISSION_CONTROLLER_PACKAGES
    }

    fun shouldSnapRepairGrace(
        resumedPackages: Set<String>,
        selfPackage: String,
        launcherPackage: String?,
        settingsPackages: Set<String>,
        resumedActivityClasses: Set<String> = emptySet()
    ): Boolean {
        for (pkg in resumedPackages) {
            if (!isAllowedDuringRepairGrace(pkg, selfPackage, launcherPackage, settingsPackages)) {
                return true
            }
        }
        // Snap grace if the user enters non-repair system subscreens (clock, VPN disconnect, App Info).
        for (cls in resumedActivityClasses) {
            val lower = cls.lowercase()
            if ("datetime" in lower || "installedappdetails" in lower || "vpnsettings" in lower) {
                return true
            }
        }
        return false
    }

    fun isExplicitlyExcluded(
        pkg: String,
        selfPackage: String,
        launcherPackage: String?,
        graceOrRepairUiActive: Boolean
    ): Boolean {
        if (pkg == selfPackage || pkg == launcherPackage) return true
        if (pkg in ALWAYS_EXCLUDED_SYSTEM_PACKAGES) return true
        if (pkg in PERMISSION_CONTROLLER_PACKAGES) return true
        if (graceOrRepairUiActive && pkg == VPN_DIALOGS_PACKAGE) return true
        return false
    }

    // ponytail: matches MIUI AppLock class prefix; ceiling: misses if UsageEvents omits className or ROM renames class; upgrade: drop com.miui.securitycenter from GUARDED_SETTINGS_PACKAGES
    private fun isMiuiAppLockForeground(resumedActivityClasses: Set<String>): Boolean {
        return resumedActivityClasses.any { cls ->
            val lower = cls.lowercase()
            "com.miui.applicationlock" in lower || "com.miui.applock" in lower
        }
    }

    fun evaluate(input: EvalInput): ForegroundDecision {
        val allCriticalOk = input.usageAccessGranted &&
            input.overlayGranted &&
            input.deviceAdminGranted &&
            input.vpnGranted

        val graceActive = isRepairGraceActive(input.nowWallClockMs, input.repairGraceUntilMs)
        val snapGrace = graceActive && shouldSnapRepairGrace(
            resumedPackages = input.resumedPackages,
            selfPackage = input.selfPackage,
            launcherPackage = input.launcherPackage,
            settingsPackages = input.settingsPackages,
            resumedActivityClasses = input.resumedActivityClasses
        )
        val effectiveGraceOrUi = (graceActive && !snapGrace) || input.repairUiForeground

        val shouldStartEnforcementOverlay = input.sessionActive &&
            !allCriticalOk && input.overlayGranted && !effectiveGraceOrUi
        val shouldPostCriticalNotification = input.sessionActive &&
            !allCriticalOk && !input.overlayGranted && !effectiveGraceOrUi

        val isBrowserForeground = input.isInteractive &&
            input.sessionActive &&
            input.resumedPackages.any { it in input.browserPackages }

        var blockedPackage: String? = null
        var blockReason: String? = null

        val cooldownElapsed = input.nowMs - input.lastOverlayLaunchMs >= OVERLAY_COOLDOWN_MS
        if (input.isInteractive && input.sessionActive && allCriticalOk && cooldownElapsed) {
            val candidates = LinkedHashSet<String>(input.resumedPackages)
            if (!input.singleShotFallbackPkg.isNullOrBlank()) {
                candidates.add(input.singleShotFallbackPkg)
            }
            for (pkg in candidates) {
                if (isExplicitlyExcluded(pkg, input.selfPackage, input.launcherPackage, effectiveGraceOrUi)) {
                    continue
                }
                if (pkg in input.blockedApps) {
                    blockedPackage = pkg
                    blockReason = "APP_BLOCKED"
                    break
                }
                if (!effectiveGraceOrUi && pkg in input.guardedSettingsPackages) {
                    if (pkg == BlockedAppExclusions.MIUI_SECURITY_CENTER_PACKAGE && isMiuiAppLockForeground(input.resumedActivityClasses)) {
                        continue
                    }
                    blockedPackage = pkg
                    blockReason = "SETTINGS_PROTECTED"
                    break
                }
            }
        }

        return ForegroundDecision(
            shouldStartEnforcementOverlay = shouldStartEnforcementOverlay,
            shouldPostCriticalNotification = shouldPostCriticalNotification,
            shouldClearRepairGrace = snapGrace,
            isBrowserForeground = isBrowserForeground,
            blockedForegroundPackage = blockedPackage,
            blockReason = blockReason
        )
    }
}
