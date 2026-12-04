package com.focuslock.ui.onboarding

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.focuslock.di.IoDispatcher
import com.focuslock.domain.permission.AppPermissionStatus
import com.focuslock.domain.permission.AppPermissionStatusProvider
import com.focuslock.domain.usecase.CheckOnboardingStatusUseCase
import com.focuslock.domain.usecase.InitializeAppUseCase
import com.focuslock.domain.usecase.OnboardingStatus
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import javax.inject.Inject

sealed class OnboardingEvent {
    object NavigateToPermissions : OnboardingEvent()
    object NavigateToActiveSession : OnboardingEvent()
    object NavigateToCategorySelection : OnboardingEvent()
    object NavigateToPermissionRepair : OnboardingEvent()
    object StartPermissionEnforcement : OnboardingEvent()
}

data class OnboardingUiState(
    val isLoading: Boolean = true,
    val event: OnboardingEvent? = null,
    val error: String? = null
)

@HiltViewModel
class OnboardingViewModel @Inject constructor(
    private val initializeAppUseCase: InitializeAppUseCase,
    private val checkOnboardingStatusUseCase: CheckOnboardingStatusUseCase,
    private val permissionStatusProvider: AppPermissionStatusProvider,
    @IoDispatcher private val ioDispatcher: CoroutineDispatcher
) : ViewModel() {

    private val _uiState = MutableStateFlow(OnboardingUiState())
    val uiState: StateFlow<OnboardingUiState> = _uiState.asStateFlow()

    private var initJob: Job? = null

    init {
        Timber.d("OnboardingViewModel: init called")
        initialize()
    }

    private fun initialize() {
        Timber.d("OnboardingViewModel: starting initialize sequence")
        initJob?.cancel()
        initJob = viewModelScope.launch {
            try {
                initializeAppUseCase()
                val status: OnboardingStatus
                val permissions: AppPermissionStatus
                supervisorScope {
                    val statusDeferred = async { checkOnboardingStatusUseCase() }
                    val permissionsDeferred = async { probePermissions() }
                    status = statusDeferred.await()
                    permissions = permissionsDeferred.await()
                }

                Timber.d("OnboardingViewModel: Status = $status, Permissions = $permissions")

                val allPermissionsOk = permissions.usageStatsGranted &&
                    permissions.deviceAdminGranted &&
                    permissions.overlayGranted &&
                    permissions.vpnGranted

                val isLocked = status.hasActiveSession || status.isScheduleEnabled

                val event = when {
                    isLocked && !permissions.usageStatsGranted && permissions.overlayGranted -> {
                        Timber.i("OnboardingViewModel: lock active/armed but Usage Access is missing, routing to StartPermissionEnforcement")
                        OnboardingEvent.StartPermissionEnforcement
                    }
                    isLocked && !allPermissionsOk -> {
                        Timber.i("OnboardingViewModel: lock active/armed but permissions incomplete, routing to NavigateToPermissionRepair")
                        OnboardingEvent.NavigateToPermissionRepair
                    }
                    isLocked -> {
                        Timber.i("OnboardingViewModel: lock active/armed and all permissions OK, routing to NavigateToActiveSession")
                        OnboardingEvent.NavigateToActiveSession
                    }
                    status.isOnboardingComplete && allPermissionsOk -> {
                        Timber.i("OnboardingViewModel: onboarding complete and permissions OK, routing to NavigateToCategorySelection")
                        OnboardingEvent.NavigateToCategorySelection
                    }
                    status.isOnboardingComplete && !allPermissionsOk -> {
                        Timber.i("OnboardingViewModel: onboarding complete but permissions incomplete, routing to NavigateToPermissionRepair")
                        OnboardingEvent.NavigateToPermissionRepair
                    }
                    else -> {
                        Timber.i("OnboardingViewModel: onboarding not complete, staying on welcome screen")
                        null
                    }
                }

                _uiState.value = OnboardingUiState(isLoading = false, event = event)
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) {
                    Timber.w("OnboardingViewModel: init step timed out, showing retry")
                    _uiState.value = OnboardingUiState(isLoading = false, error = "Startup timed out. Check your connection and try again.")
                    return@launch
                }
                Timber.d("OnboardingViewModel: initialize job cancelled (normal lifecycle event)")
                throw e
            } catch (e: Exception) {
                Timber.e(e, "OnboardingViewModel: Error completing onboarding")
                _uiState.value = OnboardingUiState(isLoading = false, event = null)
            }
        }
    }

    private suspend fun probePermissions(): AppPermissionStatus {
        return probePermissionsOnce() ?: probePermissionsOnce() ?: NOT_GRANTED
    }

    private suspend fun probePermissionsOnce(): AppPermissionStatus? {
        return try {
            withTimeout(PERMISSION_TIMEOUT_MS) {
                withContext(ioDispatcher) { permissionStatusProvider.getStatus() }
            }
        } catch (e: TimeoutCancellationException) {
            Timber.w("OnboardingViewModel: permission probe timed out")
            null
        }
    }

    fun retry() {
        _uiState.value = OnboardingUiState(isLoading = true)
        initialize()
    }

    fun onGetStartedClicked() {
        Timber.d("OnboardingViewModel: onGetStartedClicked called")
        _uiState.value = _uiState.value.copy(
            event = OnboardingEvent.NavigateToPermissions
        )
    }

    fun onEventConsumed() {
        Timber.d("OnboardingViewModel: onEventConsumed called")
        _uiState.value = _uiState.value.copy(event = null)
    }

    companion object {
        const val PERMISSION_TIMEOUT_MS = 8_000L

        private val NOT_GRANTED = AppPermissionStatus(false, false, false, false, false, false)
    }
}
