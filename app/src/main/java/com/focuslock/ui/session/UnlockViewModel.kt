package com.focuslock.ui.session

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.focuslock.domain.model.UnlockRequestStatus
import com.focuslock.data.repository.BlockingRepository
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.TrustedContactRepository
import com.focuslock.data.repository.UnlockRepository
import com.focuslock.data.worker.WorkScheduler
import com.focuslock.domain.usecase.GetSessionRemainingTimeUseCase
import com.focuslock.domain.usecase.RequestUnlockUseCase
import com.focuslock.domain.usecase.StartEmergencyBypassUseCase
import com.focuslock.domain.usecase.VerifyUnlockOtpUseCase
import com.focuslock.domain.usecase.VerifyUnlockResult
import com.focuslock.domain.usecase.DeactivateSessionUseCase
import com.focuslock.domain.model.SessionStatus
import com.focuslock.worker.completeScheduleUnlock
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import java.io.IOException
import java.util.Locale

sealed class UnlockUiState {
    object Idle : UnlockUiState()
    object Requesting : UnlockUiState()
    data class WaitingForOtp(val requestId: Long, val attemptCount: Int, val requestedAt: Long) : UnlockUiState()
    data class VerifyingOtp(val requestId: Long) : UnlockUiState()
    data class CooldownActive(val requestId: Long, val endsAt: Long) : UnlockUiState()
    data class EmergencyBypassActive(val requestId: Long, val endsAt: Long) : UnlockUiState()
    object Unlocked : UnlockUiState()
    data class Error(val message: String) : UnlockUiState()
}

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class UnlockViewModel @Inject constructor(
    private val sessionRepository: SessionRepository,
    private val unlockRepository: UnlockRepository,
    private val trustedContactRepository: TrustedContactRepository,
    private val blockingRepository: BlockingRepository,
    private val requestUnlockUseCase: RequestUnlockUseCase,
    private val verifyUnlockOtpUseCase: VerifyUnlockOtpUseCase,
    private val startEmergencyBypassUseCase: StartEmergencyBypassUseCase,
    private val getSessionRemainingTimeUseCase: GetSessionRemainingTimeUseCase,
    private val deactivateSessionUseCase: DeactivateSessionUseCase,
    private val scheduleRepository: ScheduleRepository,
    private val workScheduler: WorkScheduler
) : ViewModel() {

    private var scheduleOtpAttempts = 0
    private var activeScheduleOtp = false
    private var activeSessionRequestId: Long? = null

    private val _uiState = MutableStateFlow<UnlockUiState>(UnlockUiState.Idle)
    val uiState: StateFlow<UnlockUiState> = _uiState.asStateFlow()

    private val _trustedContactEmail = MutableStateFlow("")
    val trustedContactEmail: StateFlow<String> = _trustedContactEmail.asStateFlow()

    private val _timeRemainingFormatted = MutableStateFlow("")
    val timeRemainingFormatted: StateFlow<String> = _timeRemainingFormatted.asStateFlow()

    init {
        viewModelScope.launch {
            try {
                val contact = trustedContactRepository.getContactSync()
                _trustedContactEmail.value = contact?.email ?: ""

                sessionRepository.getActiveSession()
                    .flatMapLatest { session ->
                        if (session == null) {
                            combine(
                                scheduleRepository.isScheduleEnabled(),
                                scheduleRepository.getScheduleUnlockCooldownEndsAt()
                            ) { _, _ -> null to null }
                        } else {
                            unlockRepository.getLatestRequest(session.id).map { request -> session to request }
                        }
                    }
                    .collect { (session, request) ->
                        if (session == null) {
                            activeSessionRequestId = null
                            if (scheduleRepository.isScheduleEnabledSync()) {
                                val cooldownEndsAt = scheduleRepository.getScheduleUnlockCooldownEndsAtSync()
                                val emergencyEndsAt = scheduleRepository.getScheduleEmergencyEndsAtSync()
                                val nowMs = System.currentTimeMillis()
                                when {
                                    cooldownEndsAt != null && cooldownEndsAt > nowMs ->
                                        _uiState.value = UnlockUiState.CooldownActive(0L, cooldownEndsAt)
                                    emergencyEndsAt != null && emergencyEndsAt > nowMs ->
                                        _uiState.value = UnlockUiState.EmergencyBypassActive(0L, emergencyEndsAt)
                                    !activeScheduleOtp && _uiState.value !is UnlockUiState.Requesting && _uiState.value !is UnlockUiState.Error ->
                                        _uiState.value = UnlockUiState.Idle
                                }
                            } else {
                                _uiState.value = UnlockUiState.Unlocked
                            }
                            return@collect
                        }

                        if (request == null) {
                            if (!activeScheduleOtp && _uiState.value !is UnlockUiState.Requesting && _uiState.value !is UnlockUiState.Error) {
                                _uiState.value = UnlockUiState.Idle
                            }
                            return@collect
                        }

                        // Do not overwrite ephemeral states like VerifyingOtp unless necessary
                        if (_uiState.value is UnlockUiState.VerifyingOtp && request.status == UnlockRequestStatus.OTP_SENT) {
                            return@collect
                        }

                        // Keep wrong-OTP Error message if Room re-emits OTP_SENT for the same request
                        if (_uiState.value is UnlockUiState.Error &&
                            request.status == UnlockRequestStatus.OTP_SENT &&
                            request.id == activeSessionRequestId
                        ) {
                            return@collect
                        }

                        // Do not overwrite specific Error states with the generic FAILED state from DB
                        if (_uiState.value is UnlockUiState.Error && request.status == UnlockRequestStatus.FAILED) {
                            activeSessionRequestId = null
                            return@collect
                        }

                        if (request.status == UnlockRequestStatus.OTP_SENT) {
                            activeSessionRequestId = request.id
                        } else if (request.status != UnlockRequestStatus.PENDING && request.status != UnlockRequestStatus.OTP_VERIFIED) {
                            activeSessionRequestId = null
                        }

                        _uiState.value = when (request.status) {
                            UnlockRequestStatus.PENDING -> UnlockUiState.Requesting
                            UnlockRequestStatus.OTP_SENT -> UnlockUiState.WaitingForOtp(request.id, request.otpAttempts, request.requestedAt)
                            UnlockRequestStatus.OTP_VERIFIED -> UnlockUiState.VerifyingOtp(request.id)
                            UnlockRequestStatus.COOLDOWN -> UnlockUiState.CooldownActive(request.id, request.cooldownEndsAt ?: 0L)
                            UnlockRequestStatus.EMERGENCY -> UnlockUiState.EmergencyBypassActive(request.id, request.cooldownEndsAt ?: 0L)
                            UnlockRequestStatus.COMPLETED -> UnlockUiState.Unlocked
                            UnlockRequestStatus.FAILED -> UnlockUiState.Error("Previous request failed. You can try again.")
                        }
                    }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "UnlockViewModel: session observer failed")
                _uiState.value = UnlockUiState.Error("Unable to load unlock status. Please try again.")
            }
        }

        viewModelScope.launch {
            try {
                getSessionRemainingTimeUseCase().collect { millis ->
                    if (millis <= 0) {
                        _timeRemainingFormatted.value = if (scheduleRepository.isScheduleEnabledSync()) {
                            "Weekly Schedule"
                        } else {
                            "00:00"
                        }
                    } else {
                        val hours = millis / (1000 * 60 * 60)
                        val minutes = (millis % (1000 * 60 * 60)) / (1000 * 60)
                        _timeRemainingFormatted.value = if (hours > 0) {
                            String.format(Locale.ROOT, "%dh %02dm", hours, minutes)
                        } else {
                            String.format(Locale.ROOT, "%dm", minutes)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "UnlockViewModel: remaining time observer failed")
            }
        }
    }

    fun requestUnlock() {
        viewModelScope.launch {
            try {
                // Guard: ensure trusted contact is configured
                val contact = trustedContactRepository.getContactSync() ?: run {
                    _uiState.value = UnlockUiState.Error("No trusted contact configured.")
                    return@launch
                }
                val categories = blockingRepository.getActiveCategoryKeys()
                val keywords = blockingRepository.getActiveKeywords().firstOrNull()?.map { it.keyword } ?: emptyList()

                activeScheduleOtp = false
                scheduleOtpAttempts = 0
                val session = sessionRepository.getActiveSessionSync()
                if (session == null) {
                    if (!scheduleRepository.isScheduleEnabledSync()) {
                        _uiState.value = UnlockUiState.Error("No active session found. Cannot request unlock.")
                        return@launch
                    }
                    _uiState.value = UnlockUiState.Requesting
                    val result = unlockRepository.requestUnlock(
                        trustedContactEmail = contact.email,
                        blockedCategories = categories,
                        blockedKeywords = keywords,
                        timeRemaining = "Weekly Schedule"
                    )
                    if (result.isSuccess && result.getOrNull() == true) {
                        activeScheduleOtp = true
                        _uiState.value = UnlockUiState.WaitingForOtp(0L, 0, System.currentTimeMillis())
                    } else if (result.isSuccess) {
                        _uiState.value = UnlockUiState.Error("Unlock request was rejected. Please try again.")
                    } else {
                        _uiState.value = UnlockUiState.Error(
                            result.exceptionOrNull()?.message ?: "Failed to send OTP. Check your internet connection."
                        )
                    }
                    return@launch
                }

                _uiState.value = UnlockUiState.Requesting

                val result = requestUnlockUseCase(
                    sessionId = session.id,
                    trustedContactEmail = contact.email,
                    blockedCategories = categories,
                    blockedKeywords = keywords,
                    timeRemaining = _timeRemainingFormatted.value
                )

                // Only set Error here if the Flow collector hasn't already done so
                if (result.isFailure) {
                    _uiState.value = UnlockUiState.Error(
                        result.exceptionOrNull()?.message ?: "Failed to send OTP. Check your internet connection."
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "UnlockViewModel: requestUnlock failed")
                _uiState.value = UnlockUiState.Error("Failed to send OTP. Please try again.")
            }
        }
    }

    fun verifyOtp(otp: String) {
        viewModelScope.launch {
            val currentState = _uiState.value
            if (activeScheduleOtp && (currentState is UnlockUiState.WaitingForOtp || currentState is UnlockUiState.Error)) {
                verifyScheduleOtp(otp)
                return@launch
            }
            val requestId = when (currentState) {
                is UnlockUiState.WaitingForOtp -> currentState.requestId
                is UnlockUiState.Error -> activeSessionRequestId ?: return@launch
                else -> return@launch
            }

            _uiState.value = UnlockUiState.VerifyingOtp(requestId)

            val contact = trustedContactRepository.getContactSync() ?: run {
                _uiState.value = UnlockUiState.Error("No trusted contact configured.")
                return@launch
            }

            val result = verifyUnlockOtpUseCase(
                requestId = requestId,
                trustedContactEmail = contact.email,
                otp = otp
            )

            when (result) {
                is VerifyUnlockResult.Valid -> {
                    // Handled by repository collector
                }
                is VerifyUnlockResult.Invalid -> {
                    _uiState.value = UnlockUiState.Error("Invalid OTP. Please try again.")
                }
                is VerifyUnlockResult.MaxAttemptsReached -> {
                    activeSessionRequestId = null
                    _uiState.value = UnlockUiState.Error("Max attempts reached. Please request a new OTP.")
                }
                is VerifyUnlockResult.Error -> {
                    _uiState.value = UnlockUiState.Error(result.message)
                }
            }
        }
    }

    private suspend fun verifyScheduleOtp(otp: String) {
        if (scheduleOtpAttempts >= 3) {
            activeScheduleOtp = false
            _uiState.value = UnlockUiState.Error("Max attempts reached. Please request a new OTP.")
            return
        }
        if (otp.length != 6 || !otp.all { it.isDigit() }) {
            _uiState.value = UnlockUiState.Error("Invalid OTP. Please try again.")
            return
        }
        _uiState.value = UnlockUiState.VerifyingOtp(0L)
        val contact = try {
            trustedContactRepository.getContactSync()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "UnlockViewModel: failed to load trusted contact")
            _uiState.value = UnlockUiState.Error("Failed to verify OTP. Please try again.")
            return
        } ?: run {
            _uiState.value = UnlockUiState.Error("No trusted contact configured.")
            return
        }
        val result = try {
            unlockRepository.verifyOtp(contact.email, otp)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.e(e, "UnlockViewModel: schedule OTP verify threw")
            Result.failure(e)
        }
        val err = result.exceptionOrNull()
        val isRejectedOtp = (result.isSuccess && result.getOrNull() != true) ||
            (err is retrofit2.HttpException && err.code() in 400..499)

        if (result.isSuccess && result.getOrNull() == true) {
            activeScheduleOtp = false
            scheduleOtpAttempts = 0
            // ponytail: epoch millis shared with Room + WorkManager initialDelay; monotonic refactor would touch UnlockCooldownScreen/UnlockUiState.
            val endsAt = System.currentTimeMillis() + 10 * 60 * 1000L
            var cooldownWritten = false
            try {
                scheduleRepository.withScheduleLock {
                    if (sessionRepository.getActiveSessionSync() != null || !scheduleRepository.isScheduleEnabledSync()) {
                        throw IllegalStateException("Schedule state changed")
                    }
                    scheduleRepository.setScheduleUnlockCooldownEndsAt(endsAt)
                    cooldownWritten = true
                    workScheduler.scheduleCooldownTimer(endsAt)
                }
                _uiState.value = UnlockUiState.CooldownActive(0L, endsAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (cooldownWritten) {
                    runCatching {
                        scheduleRepository.withScheduleLock {
                            scheduleRepository.setScheduleUnlockCooldownEndsAt(null)
                        }
                    }
                }
                Timber.e(e, "UnlockViewModel: failed to schedule cooldown")
                _uiState.value = UnlockUiState.Error("Failed to start cooldown. Please try again.")
            }
        } else if (isRejectedOtp) {
            scheduleOtpAttempts++
            if (scheduleOtpAttempts >= 3) {
                activeScheduleOtp = false
                _uiState.value = UnlockUiState.Error("Max attempts reached. Please request a new OTP.")
            } else {
                _uiState.value = UnlockUiState.Error("Invalid OTP. Please try again.")
            }
        } else {
            Timber.e(err, "UnlockViewModel: schedule OTP verify error")
            _uiState.value = UnlockUiState.Error(
                if (err is IOException) "Network error. Please try again."
                else "Failed to verify OTP. Please try again."
            )
        }
    }

    private var emergencyBypassInFlight = false

    fun startEmergencyBypass() {
        if (emergencyBypassInFlight || _uiState.value is UnlockUiState.Requesting) return
        emergencyBypassInFlight = true
        _uiState.value = UnlockUiState.Requesting
        viewModelScope.launch {
            try {
                val session = sessionRepository.getActiveSessionSync()
                if (session == null) {
                    if (!scheduleRepository.isScheduleEnabledSync()) {
                        _uiState.value = UnlockUiState.Error("No active session found.")
                        return@launch
                    }
                    val existing = scheduleRepository.getScheduleEmergencyEndsAtSync()
                    if (existing != null && existing > System.currentTimeMillis()) {
                        _uiState.value = UnlockUiState.Error("Emergency bypass already active")
                        return@launch
                    }
                    val endsAt = System.currentTimeMillis() + 24 * 60 * 60 * 1000L
                    var emergencyWritten = false
                    try {
                        var alreadyActive = false
                        scheduleRepository.withScheduleLock {
                            if (!scheduleRepository.isScheduleEnabledSync()) {
                                throw IllegalStateException("No active schedule")
                            }
                            val currentEmergency = scheduleRepository.getScheduleEmergencyEndsAtSync()
                            if (currentEmergency != null && currentEmergency > System.currentTimeMillis()) {
                                alreadyActive = true
                                return@withScheduleLock
                            }
                            scheduleRepository.setScheduleEmergencyEndsAt(endsAt)
                            emergencyWritten = true
                            workScheduler.scheduleEmergencyBypass(endsAt)
                            scheduleRepository.setScheduleUnlockCooldownEndsAt(null)
                        }
                        if (alreadyActive) {
                            _uiState.value = UnlockUiState.Error("Emergency bypass already active")
                        } else {
                            _uiState.value = UnlockUiState.EmergencyBypassActive(0L, endsAt)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (emergencyWritten) {
                            runCatching {
                                scheduleRepository.withScheduleLock {
                                    scheduleRepository.setScheduleEmergencyEndsAt(null)
                                }
                            }
                        }
                        Timber.e(e, "UnlockViewModel: failed to start schedule emergency bypass")
                        _uiState.value = UnlockUiState.Error("Failed to start emergency bypass")
                    }
                    return@launch
                }
                val result = startEmergencyBypassUseCase(session.id)
                if (result.isFailure) {
                    _uiState.value = UnlockUiState.Error(result.exceptionOrNull()?.message ?: "Failed to start emergency bypass")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "UnlockViewModel: startEmergencyBypass failed")
                _uiState.value = UnlockUiState.Error("Failed to start emergency bypass")
            } finally {
                emergencyBypassInFlight = false
            }
        }
    }

    fun completeCooldownAndKillSession(
        expectedEndsAt: Long = 0L,
        onCompleted: () -> Unit = {}
    ) {
        viewModelScope.launch {
            try {
                val outcome = withContext(NonCancellable) {
                    completeScheduleUnlock(
                        sessionRepository = sessionRepository,
                        deactivateSessionUseCase = deactivateSessionUseCase,
                        scheduleRepository = scheduleRepository,
                        workScheduler = workScheduler,
                        expectedEndsAt = expectedEndsAt,
                        storedEndsAtProvider = { scheduleRepository.getScheduleUnlockCooldownEndsAtSync() },
                        sessionEndsAtProvider = { sessionId ->
                            unlockRepository.getLatestRequestSync(sessionId)
                                ?.takeIf { it.status == UnlockRequestStatus.COOLDOWN }
                                ?.cooldownEndsAt
                        }
                    )
                }
                if (outcome.isFailure) {
                    Timber.e(outcome.exceptionOrNull(), "UnlockViewModel: completeCooldownAndKillSession failed")
                    _uiState.value = UnlockUiState.Error("Failed to end session. Please try again.")
                } else if (outcome.getOrNull() == true) {
                    onCompleted()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "UnlockViewModel: completeCooldownAndKillSession failed")
                _uiState.value = UnlockUiState.Error("Failed to end session. Please try again.")
            }
        }
    }
}
