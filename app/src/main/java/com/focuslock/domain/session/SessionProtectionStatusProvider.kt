package com.focuslock.domain.session

data class SessionProtectionStatus(
    val vpnPermissionGranted: Boolean,
    val usageStatsGranted: Boolean,
    val deviceAdminEnabled: Boolean,
    val batteryOptimizationIgnored: Boolean,
    val privateDnsActive: Boolean = false,
    val overlayPermissionGranted: Boolean = false
)

interface SessionProtectionStatusProvider {
    fun getStatus(): SessionProtectionStatus
}
