package com.focuslock.ui.session

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.focuslock.data.local.entity.ScheduleWindowEntity
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.model.SessionStatus
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.session.SessionProtectionStatus
import com.focuslock.domain.session.SessionProtectionStatusProvider
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import com.focuslock.domain.usecase.GetSessionRemainingTimeUseCase
import com.focuslock.domain.usecase.NextScheduleStart
import com.focuslock.domain.usecase.ScheduleEngine
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.util.OemBatteryOptimizationHelper
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.format.TextStyle
import java.util.Locale
import javax.inject.Inject

data class ActiveUnlockInfo(
    val status: UnlockRequestStatus,
    val cooldownEndsAt: Long?
)

@HiltViewModel
class ActiveSessionViewModel @Inject constructor(
    getSessionRemainingTimeUseCase: GetSessionRemainingTimeUseCase,
    private val protectionStatusProvider: SessionProtectionStatusProvider,
    private val sessionRepository: SessionRepository,
    unlockRepository: UnlockRepository,
    private val deactivateSessionUseCase: DeactivateSessionUseCase,
    private val enforcementStateStore: SessionEnforcementStateStore,
    private val scheduleRepository: ScheduleRepository,
    private val scheduleEngine: ScheduleEngine,
    private val workScheduler: WorkScheduler
) : ViewModel() {

    val remainingTimeMillis: StateFlow<Long> = getSessionRemainingTimeUseCase()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5000),
            initialValue = -1L
        )

    private var repairExcursionPending = false

    private val _protectionStatus = MutableStateFlow(protectionStatusProvider.getStatus())
    val protectionStatus: StateFlow<SessionProtectionStatus> = _protectionStatus.asStateFlow()

    init {
        viewModelScope.launch {
            enforcementStateStore.privateDnsActiveFlow().collect { active ->
                _protectionStatus.value = _protectionStatus.value.copy(privateDnsActive = active)
            }
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeUnlockInfo: StateFlow<ActiveUnlockInfo?> =
        sessionRepository.getActiveSession()
            .flatMapLatest { session ->
                if (session == null) {
                    scheduleRepository.getScheduleUnlockCooldownEndsAt().map { endsAt ->
                        endsAt?.let { ActiveUnlockInfo(UnlockRequestStatus.COOLDOWN, it) }
                    }
                } else {
                    unlockRepository.getLatestRequest(session.id).map { req ->
                        req?.let { ActiveUnlockInfo(it.status, it.cooldownEndsAt) }
                    }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = null
            )

    val sessionActive: StateFlow<Boolean?> =
        sessionRepository.getActiveSession()
            .map { it != null }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = null
            )

    val scheduleEnabled: StateFlow<Boolean?> =
        scheduleRepository.isScheduleEnabled()
            .map<Boolean, Boolean?> { it }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = null
            )

    val scheduleWindows: StateFlow<List<ScheduleWindowEntity>> =
        scheduleRepository.getWindows()
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = emptyList()
            )

    fun dueScheduledWindow(
        windows: List<ScheduleWindowEntity>,
        now: LocalDateTime = LocalDateTime.now()
    ): Pair<ScheduleWindowEntity, Long>? {
        val due = scheduleEngine.dueWindow(windows, now.dayOfWeek.value, now.hour * 60 + now.minute)
            ?: return null
        return due to scheduleEngine.endEpochMillis(due, now)
    }

    fun nextScheduledWindow(
        windows: List<ScheduleWindowEntity>,
        now: LocalDateTime = LocalDateTime.now()
    ): NextScheduleStart? = scheduleEngine.nextWindowStart(windows, now)

    fun scheduledOccurrenceEndMillis(occurrence: NextScheduleStart): Long {
        val startLocal = java.time.Instant.ofEpochMilli(occurrence.startEpochMillis)
            .atZone(java.time.ZoneId.systemDefault())
            .toLocalDateTime()
        return scheduleEngine.endEpochMillis(occurrence.window, startLocal)
    }

    fun formatScheduleWindow(window: ScheduleWindowEntity): String {
        val day = DayOfWeek.of(window.weekday).getDisplayName(TextStyle.FULL, Locale.getDefault())
        val start = "%02d:%02d".format(window.startMinutes / 60, window.startMinutes % 60)
        val end = "%02d:%02d".format(window.endMinutes / 60, window.endMinutes % 60)
        return "$day $start to $end"
    }

    fun triggerScheduleCheck() {
        workScheduler.triggerScheduleCheckNow()
    }

    fun refreshProtectionStatus() {
        if (repairExcursionPending) {
            enforcementStateStore.clearRepairGrace()
            repairExcursionPending = false
        }
        val status = protectionStatusProvider.getStatus()
        val combinedPrivateDns = status.privateDnsActive || enforcementStateStore.isPrivateDnsActive()
        _protectionStatus.value = status.copy(privateDnsActive = combinedPrivateDns)
    }

    fun onBatteryOptimizationClick(context: Context) {
        if (_protectionStatus.value.batteryOptimizationIgnored) return
        repairExcursionPending = true
        enforcementStateStore.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS)
        OemBatteryOptimizationHelper.openBatteryOptimizationSettings(context)
    }

    fun onDisablePrivateDnsClick(context: Context) {
        repairExcursionPending = true
        enforcementStateStore.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS)
        PermissionChecker.openPrivateDnsSettings(context)
    }

    fun completeCooldownAndKillSession() {
        viewModelScope.launch {
            runCatching {
                com.focuslock.worker.completeScheduleUnlock(
                    sessionRepository = sessionRepository,
                    deactivateSessionUseCase = deactivateSessionUseCase,
                    scheduleRepository = scheduleRepository,
                    workScheduler = workScheduler
                )
            }
        }
    }
}
