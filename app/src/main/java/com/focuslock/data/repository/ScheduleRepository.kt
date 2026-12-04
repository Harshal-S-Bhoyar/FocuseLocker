package com.focuslock.data.repository

import com.focuslock.data.local.dao.AppSettingDao
import com.focuslock.data.local.dao.ScheduleDao
import com.focuslock.data.local.entity.AppSettingEntity
import com.focuslock.data.local.entity.AppSettingKey
import com.focuslock.data.local.entity.ScheduleWindowEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.coroutineContext

@Singleton
class ScheduleRepository @Inject constructor(
    private val scheduleDao: ScheduleDao,
    private val appSettingDao: AppSettingDao
) {
    data class PendingUnlockCompletion(val expectedEndsAt: Long, val sessionId: Long?)

    private object ScheduleLockKey : CoroutineContext.Key<ScheduleLockElement>
    private class ScheduleLockElement : AbstractCoroutineContextElement(ScheduleLockKey)

    private val scheduleStateMutex = Mutex()

    suspend fun <T> withScheduleLock(block: suspend () -> T): T {
        if (coroutineContext[ScheduleLockKey] != null) return block()
        return scheduleStateMutex.withLock {
            withContext(ScheduleLockElement()) { block() }
        }
    }

    fun getWindows(): Flow<List<ScheduleWindowEntity>> = scheduleDao.getAllWindows()

    suspend fun getWindowsSync(): List<ScheduleWindowEntity> = scheduleDao.getAllWindowsSync()

    suspend fun upsertWindow(window: ScheduleWindowEntity): Long = scheduleDao.upsertWindow(window)

    suspend fun deleteWindow(id: Long) = scheduleDao.deleteWindow(id)

    suspend fun deleteAllWindows() = scheduleDao.deleteAllWindows()

    fun isScheduleEnabled(): Flow<Boolean> =
        appSettingDao.getSetting(AppSettingKey.SCHEDULE_ENABLED).map { it?.value == "true" }

    suspend fun isScheduleEnabledSync(): Boolean =
        appSettingDao.getSettingValue(AppSettingKey.SCHEDULE_ENABLED) == "true"

    suspend fun setScheduleEnabled(enabled: Boolean) {
        withScheduleLock {
            appSettingDao.insertSetting(
                AppSettingEntity(key = AppSettingKey.SCHEDULE_ENABLED, value = enabled.toString())
            )
        }
    }

    suspend fun getLastFiredSchedule(): String? =
        appSettingDao.getSettingValue(AppSettingKey.SCHEDULE_LAST_FIRED)

    suspend fun setLastFiredSchedule(value: String) {
        appSettingDao.insertSetting(
            AppSettingEntity(key = AppSettingKey.SCHEDULE_LAST_FIRED, value = value)
        )
    }

    fun getScheduleUnlockCooldownEndsAt(): Flow<Long?> =
        appSettingDao.getSetting(AppSettingKey.SCHEDULE_UNLOCK_COOLDOWN_ENDS_AT)
            .map { parseEpochMillis(it?.value) }

    suspend fun getScheduleUnlockCooldownEndsAtSync(): Long? =
        parseEpochMillis(appSettingDao.getSettingValue(AppSettingKey.SCHEDULE_UNLOCK_COOLDOWN_ENDS_AT))

    suspend fun setScheduleUnlockCooldownEndsAt(endsAt: Long?) {
        appSettingDao.insertSetting(
            AppSettingEntity(
                key = AppSettingKey.SCHEDULE_UNLOCK_COOLDOWN_ENDS_AT,
                value = endsAt?.toString() ?: ""
            )
        )
    }

    suspend fun getScheduleEmergencyEndsAtSync(): Long? =
        parseEpochMillis(appSettingDao.getSettingValue(AppSettingKey.SCHEDULE_EMERGENCY_ENDS_AT))

    suspend fun setScheduleEmergencyEndsAt(endsAt: Long?) {
        appSettingDao.insertSetting(
            AppSettingEntity(
                key = AppSettingKey.SCHEDULE_EMERGENCY_ENDS_AT,
                value = endsAt?.toString() ?: ""
            )
        )
    }

    suspend fun clearScheduleUnlockState() {
        withScheduleLock {
            setScheduleUnlockCooldownEndsAt(null)
            setScheduleEmergencyEndsAt(null)
        }
    }

    suspend fun getPendingUnlockCompletion(): PendingUnlockCompletion? {
        val raw = appSettingDao.getSettingValue(AppSettingKey.PENDING_UNLOCK_COMPLETION) ?: return null
        if (raw.isBlank()) return null
        val parts = raw.split(':', limit = 2)
        val endsAt = parts[0].toLongOrNull() ?: return null
        val sessionId = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.toLongOrNull()
        return PendingUnlockCompletion(endsAt, sessionId)
    }

    suspend fun setPendingUnlockCompletion(expectedEndsAt: Long, sessionId: Long?) {
        appSettingDao.insertSetting(
            AppSettingEntity(
                key = AppSettingKey.PENDING_UNLOCK_COMPLETION,
                value = "$expectedEndsAt:${sessionId?.toString() ?: ""}"
            )
        )
    }

    suspend fun clearPendingUnlockCompletion(expectedEndsAt: Long? = null) {
        if (expectedEndsAt == null || getPendingUnlockCompletion()?.expectedEndsAt == expectedEndsAt) {
            appSettingDao.insertSetting(
                AppSettingEntity(key = AppSettingKey.PENDING_UNLOCK_COMPLETION, value = "")
            )
        }
    }

    private fun parseEpochMillis(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return raw.toLongOrNull() ?: run {
            timber.log.Timber.w("ScheduleRepository: ignoring corrupt epoch value '%s'", raw)
            null
        }
    }
}
