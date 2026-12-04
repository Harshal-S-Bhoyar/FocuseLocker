package com.focuslock.service.vpn

import android.content.Context
import com.focuslock.util.PrefsKeys
import timber.log.Timber

data class DnsConfig(
    val virtualIpv4: String,
    val virtualIpv6: String,
    val dohEndpoint: String,
    val fallbackDohEndpoint: String = com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT
) {
    init {
        require(dohEndpoint.startsWith("https://")) {
            "DoH endpoint must use HTTPS: $dohEndpoint"
        }
        require(fallbackDohEndpoint.isBlank() || fallbackDohEndpoint.startsWith("https://")) {
            "Fallback DoH endpoint must use HTTPS: $fallbackDohEndpoint"
        }
    }

    companion object {
        private const val PREFS_KEY = "NEXTDNS_PROFILE_ID"

        /**
         * Resolves the NextDNS profile ID from SharedPreferences → BuildConfig fallback.
         * Matches the resolution chain used by DoHRepositoryImpl to prevent profile drift.
         */
        fun resolveProfileId(context: Context): String {
            val prefs = context.getSharedPreferences(PrefsKeys.FILE, Context.MODE_PRIVATE)
            return prefs.getString(PREFS_KEY, com.focuslock.BuildConfig.NEXTDNS_PROFILE_ID) ?: ""
        }

        fun fromContext(context: Context): DnsConfig {
            val profileId = resolveProfileId(context)
            val sanitizedId = profileId.filter { it.isLetterOrDigit() }.take(12)
            val fallbackEndpoint = com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT
            val endpoint = if (sanitizedId.isBlank()) {
                Timber.tag("DnsConfig").w("NextDNS profile ID is blank; using fallback DoH endpoint")
                fallbackEndpoint
            } else {
                "${com.focuslock.BuildConfig.NEXTDNS_BASE_URL}$sanitizedId"
            }
            return DnsConfig(
                virtualIpv4 = com.focuslock.BuildConfig.VIRTUAL_IPV4,
                virtualIpv6 = com.focuslock.BuildConfig.VIRTUAL_IPV6,
                dohEndpoint = endpoint,
                fallbackDohEndpoint = fallbackEndpoint
            )
        }
    }
}
