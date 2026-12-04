package com.focuslock.domain.usecase

import com.focuslock.data.repository.AppSettingsRepository
import com.focuslock.data.repository.ScheduleRepository
import com.focuslock.data.repository.SessionRepository
import com.focuslock.data.repository.TrustedContactRepository
import javax.inject.Inject

data class OnboardingStatus(
    val isOnboardingComplete: Boolean,
    val hasVerifiedContact: Boolean,
    val hasActiveSession: Boolean,
    val isScheduleEnabled: Boolean = false
)

/**
 * Determines where to route the user on app launch.
 * Called from MainActivity to pick the correct start destination.
 */
class CheckOnboardingStatusUseCase @Inject constructor(
    private val appSettingsRepository: AppSettingsRepository,
    private val trustedContactRepository: TrustedContactRepository,
    private val sessionRepository: SessionRepository,
    private val scheduleRepository: ScheduleRepository
) {
    suspend operator fun invoke(): OnboardingStatus {
        return OnboardingStatus(
            isOnboardingComplete = appSettingsRepository.isOnboardingComplete(),
            hasVerifiedContact = trustedContactRepository.hasVerifiedContact(),
            hasActiveSession = sessionRepository.hasActiveSession(),
            isScheduleEnabled = scheduleRepository.isScheduleEnabledSync()
        )
    }
}
