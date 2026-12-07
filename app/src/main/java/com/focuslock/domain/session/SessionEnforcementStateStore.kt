package com.focuslock.domain.session

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Synchronous mirror of enforcement state for framework callbacks that cannot suspend.
 */
interface SessionEnforcementStateStore {
    fun isSessionActive(): Boolean
    fun setSessionActive(isActive: Boolean)
    fun getBreachCount(): Int
    fun incrementBreachCount()
    fun resetBreachCount()
    fun getPenaltyEndTime(): Long
    fun setPenaltyEndTime(timeMillis: Long)

    fun isBrowserForeground(): Boolean = false
    fun setBrowserForeground(isForeground: Boolean) {}

    fun getRepairGraceUntilMs(): Long = 0L
    fun setRepairGraceUntilMs(untilMs: Long) {}
    fun grantRepairGrace(durationMs: Long, nowMs: Long = System.currentTimeMillis()) {
        setRepairGraceUntilMs(nowMs + durationMs)
    }
    fun clearRepairGrace() {
        setRepairGraceUntilMs(0L)
    }

    fun isRepairUiForeground(): Boolean = false
    fun setRepairUiForeground(isForeground: Boolean) {}

    fun isPrivateDnsActive(): Boolean = false
    fun setPrivateDnsActive(active: Boolean) {}
    fun privateDnsActiveFlow(): StateFlow<Boolean> = MutableStateFlow(false)

    // Monotonic session expiry anchor prevents wall-clock tampering from ending sessions early.
    fun anchorMonotonicDeadline(durationMillis: Long, nowElapsedMs: Long, bootCount: Int) {}
    fun refreshMonotonicDeadline(durationMillis: Long, nowElapsedMs: Long, bootCount: Int) {}
    fun getEffectiveRemainingMillis(
        expiresAtWallMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        bootCount: Int
    ): Long = expiresAtWallMs - nowWallMs
    fun clearMonotonicDeadline() {}
}
