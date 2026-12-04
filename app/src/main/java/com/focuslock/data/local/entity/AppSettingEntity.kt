package com.focuslock.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "app_settings")
data class AppSettingEntity(
    @PrimaryKey
    val key: String,

    @ColumnInfo(name = "value")
    val value: String
)

object AppSettingKey {
    const val ONBOARDING_COMPLETE = "onboarding_complete"
    const val DEVICE_ADMIN_ACTIVE = "device_admin_active"
    const val VPN_ACTIVE = "vpn_active"
    const val FIRST_INSTALL_DATE = "first_install_date"
    const val DOMAINS_SEEDED = "domains_seeded"
    const val SCHEDULE_ENABLED = "schedule_enabled"
    const val SCHEDULE_LAST_FIRED = "schedule_last_fired"
    const val SCHEDULE_UNLOCK_COOLDOWN_ENDS_AT = "schedule_unlock_cooldown_ends_at"
    const val SCHEDULE_EMERGENCY_ENDS_AT = "schedule_emergency_ends_at"
    const val PENDING_UNLOCK_COMPLETION = "pending_unlock_completion"
}
