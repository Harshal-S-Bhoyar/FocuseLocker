package com.focuslock.data.session

import android.content.Context
import com.focuslock.domain.session.SessionEnforcementStateStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class PreferencesSessionEnforcementStateStore @Inject constructor(
    @ApplicationContext context: Context
) : SessionEnforcementStateStore {

    // Lazy so Direct Boot (LOCKED_BOOT_COMPLETED) injection does not touch CE storage before unlock.
    private val preferences by lazy {
        try {
            androidx.security.crypto.EncryptedSharedPreferences.create(
                context,
                PREFERENCES_NAME,
                androidx.security.crypto.MasterKey.Builder(context).setKeyScheme(androidx.security.crypto.MasterKey.KeyScheme.AES256_GCM).build(),
                androidx.security.crypto.EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                androidx.security.crypto.EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Timber.w(e, "EncryptedSharedPreferences unavailable; falling back to plain SharedPreferences")
            context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        }
    }

    // Hot-path flags live in memory so 500ms watchdog ticks and VPN packet callbacks never hit AES disk I/O.
    @Volatile
    private var browserForeground: Boolean = false

    @Volatile
    private var repairGraceUntilMs: Long = 0L

    @Volatile
    private var repairUiForeground: Boolean = false

    @Volatile
    private var privateDnsActive: Boolean = false

    private val _privateDnsActiveFlow = MutableStateFlow(false)

    override fun isSessionActive(): Boolean = preferences.getBoolean(KEY_SESSION_ACTIVE, false)

    override fun setSessionActive(isActive: Boolean) {
        preferences.edit().putBoolean(KEY_SESSION_ACTIVE, isActive).apply()
        if (!isActive) {
            browserForeground = false
            repairGraceUntilMs = 0L
            repairUiForeground = false
            setPrivateDnsActive(false)
        }
    }

    override fun getBreachCount(): Int = preferences.getInt(KEY_BREACH_COUNT, 0)

    override fun incrementBreachCount() {
        val current = getBreachCount()
        preferences.edit().putInt(KEY_BREACH_COUNT, current + 1).apply()
    }

    override fun resetBreachCount() {
        preferences.edit().putInt(KEY_BREACH_COUNT, 0).apply()
    }

    override fun getPenaltyEndTime(): Long = preferences.getLong(KEY_PENALTY_END_TIME, 0L)

    override fun setPenaltyEndTime(timeMillis: Long) {
        preferences.edit().putLong(KEY_PENALTY_END_TIME, timeMillis).apply()
    }

    override fun isBrowserForeground(): Boolean = browserForeground

    override fun setBrowserForeground(isForeground: Boolean) {
        browserForeground = isForeground
    }

    override fun getRepairGraceUntilMs(): Long = repairGraceUntilMs

    override fun setRepairGraceUntilMs(untilMs: Long) {
        repairGraceUntilMs = untilMs
    }

    override fun isRepairUiForeground(): Boolean = repairUiForeground

    override fun setRepairUiForeground(isForeground: Boolean) {
        repairUiForeground = isForeground
    }

    override fun isPrivateDnsActive(): Boolean = privateDnsActive

    override fun setPrivateDnsActive(active: Boolean) {
        privateDnsActive = active
        _privateDnsActiveFlow.value = active
    }

    override fun privateDnsActiveFlow(): StateFlow<Boolean> = _privateDnsActiveFlow.asStateFlow()

    override fun anchorMonotonicDeadline(durationMillis: Long, nowElapsedMs: Long, bootCount: Int) {
        val storedBoot = preferences.getInt(KEY_MONOTONIC_BOOT_COUNT, -1)
        val existingDeadline = preferences.getLong(KEY_MONOTONIC_DEADLINE_ELAPSED, 0L)
        if (bootCount >= 0 && storedBoot == bootCount && existingDeadline > nowElapsedMs) {
            return
        }
        writeMonotonicDeadline(durationMillis, nowElapsedMs, bootCount)
    }

    override fun refreshMonotonicDeadline(durationMillis: Long, nowElapsedMs: Long, bootCount: Int) {
        writeMonotonicDeadline(durationMillis, nowElapsedMs, bootCount)
    }

    private fun writeMonotonicDeadline(durationMillis: Long, nowElapsedMs: Long, bootCount: Int) {
        val deadlineElapsed = nowElapsedMs + durationMillis.coerceAtLeast(0L)
        preferences.edit()
            .putLong(KEY_MONOTONIC_DEADLINE_ELAPSED, deadlineElapsed)
            .putInt(KEY_MONOTONIC_BOOT_COUNT, bootCount)
            .apply()
    }

    override fun getEffectiveRemainingMillis(
        expiresAtWallMs: Long,
        nowWallMs: Long,
        nowElapsedMs: Long,
        bootCount: Int
    ): Long {
        val wallRemaining = expiresAtWallMs - nowWallMs
        val storedBoot = preferences.getInt(KEY_MONOTONIC_BOOT_COUNT, -1)
        val deadlineElapsed = preferences.getLong(KEY_MONOTONIC_DEADLINE_ELAPSED, 0L)
        if (bootCount >= 0 && storedBoot == bootCount && deadlineElapsed > 0L) {
            val monotonicRemaining = deadlineElapsed - nowElapsedMs
            // If wall clock was pushed forward >60s past monotonic clock, keep the monotonic remaining time.
            if (monotonicRemaining - wallRemaining > 60_000L) {
                return monotonicRemaining
            }
        }
        return wallRemaining
    }

    override fun clearMonotonicDeadline() {
        preferences.edit()
            .remove(KEY_MONOTONIC_DEADLINE_ELAPSED)
            .remove(KEY_MONOTONIC_BOOT_COUNT)
            .apply()
    }

    private companion object {
        const val PREFERENCES_NAME = "focuslock_enforcement_state"
        const val KEY_SESSION_ACTIVE = "session_active"
        const val KEY_BREACH_COUNT = "breach_count"
        const val KEY_PENALTY_END_TIME = "penalty_end_time"
        const val KEY_MONOTONIC_DEADLINE_ELAPSED = "monotonic_deadline_elapsed"
        const val KEY_MONOTONIC_BOOT_COUNT = "monotonic_boot_count"
    }
}
