package com.focuslock.service.vpn

import android.content.Context
import com.focuslock.util.PrefsKeys
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber

data class DnsConfig(
    val virtualIpv4: String,
    val virtualIpv6: String,
    val dohEndpoint: String,
    val fallbackDohEndpoint: String = com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT
) {
    init {
        require(isValidHttpsUrl(dohEndpoint)) {
            "DoH endpoint must be a valid HTTPS URL with host: $dohEndpoint"
        }
        require(fallbackDohEndpoint.isBlank() || isValidHttpsUrl(fallbackDohEndpoint)) {
            "Fallback DoH endpoint must be a valid HTTPS URL with host: $fallbackDohEndpoint"
        }
    }

    companion object {
        private const val PREFS_KEY = "NEXTDNS_PROFILE_ID"

        internal fun isValidHttpsUrl(url: String): Boolean {
            if (!url.startsWith("https://", ignoreCase = true)) return false
            val afterScheme = url.substring(8)
            if (afterScheme.isEmpty() || afterScheme[0] in charArrayOf('/', '?', '#')) return false
            val parsed = url.toHttpUrlOrNull() ?: return false
            return parsed.isHttps && parsed.host.isNotBlank()
        }

        /**
         * Resolves the NextDNS profile ID from SharedPreferences → BuildConfig fallback.
         * Matches the resolution chain used by DoHRepositoryImpl to prevent profile drift.
         */
        fun resolveProfileId(context: Context): String {
            val prefs = context.getSharedPreferences(PrefsKeys.FILE, Context.MODE_PRIVATE)
            return prefs.getString(PREFS_KEY, com.focuslock.BuildConfig.NEXTDNS_PROFILE_ID) ?: ""
        }

        internal fun selectPrimaryEndpoint(primary: String, fallback: String): String {
            if (isValidHttpsUrl(primary)) return primary
            if (isValidHttpsUrl(fallback)) {
                Timber.tag("DnsConfig").w("Primary DoH endpoint is invalid; using fallback DoH endpoint")
                return fallback
            }
            return primary
        }

        fun fromContext(context: Context): DnsConfig {
            val profileId = resolveProfileId(context)
            val sanitizedId = profileId.filter { it.isLetterOrDigit() }.take(12)
            val fallbackEndpoint = com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT
            val candidate = if (sanitizedId.isBlank()) {
                Timber.tag("DnsConfig").w("NextDNS profile ID is blank; using fallback DoH endpoint")
                fallbackEndpoint
            } else {
                "${com.focuslock.BuildConfig.NEXTDNS_BASE_URL}$sanitizedId"
            }
            val endpoint = selectPrimaryEndpoint(candidate, fallbackEndpoint)
            return DnsConfig(
                virtualIpv4 = com.focuslock.BuildConfig.VIRTUAL_IPV4,
                virtualIpv6 = com.focuslock.BuildConfig.VIRTUAL_IPV6,
                dohEndpoint = endpoint,
                fallbackDohEndpoint = fallbackEndpoint
            )
        }
    }
}
