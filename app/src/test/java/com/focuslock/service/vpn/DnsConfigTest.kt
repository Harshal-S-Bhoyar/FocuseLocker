package com.focuslock.service.vpn

import org.junit.Assert.assertEquals
import org.junit.Test

class DnsConfigTest {

    @Test
    fun `fromContext resolves profile ID from SharedPreferences`() {
        val mockContext = io.mockk.mockk<android.content.Context>(relaxed = true)
        val mockPrefs = io.mockk.mockk<android.content.SharedPreferences>(relaxed = true)
        
        io.mockk.every { mockContext.getSharedPreferences("focuslock_prefs", android.content.Context.MODE_PRIVATE) } returns mockPrefs
        io.mockk.every { mockPrefs.getString("NEXTDNS_PROFILE_ID", any()) } returns "mockid123"

        val config = DnsConfig.fromContext(mockContext)

        assertEquals("${com.focuslock.BuildConfig.NEXTDNS_BASE_URL}mockid123", config.dohEndpoint)
        assertEquals(com.focuslock.BuildConfig.VIRTUAL_IPV4, config.virtualIpv4)
    }

    @Test
    fun `fromContext falls back to adguard if profile ID is blank`() {
        val mockContext = io.mockk.mockk<android.content.Context>(relaxed = true)
        val mockPrefs = io.mockk.mockk<android.content.SharedPreferences>(relaxed = true)
        
        io.mockk.every { mockContext.getSharedPreferences("focuslock_prefs", android.content.Context.MODE_PRIVATE) } returns mockPrefs
        io.mockk.every { mockPrefs.getString("NEXTDNS_PROFILE_ID", any()) } returns ""

        val config = DnsConfig.fromContext(mockContext)

        assertEquals(com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT, config.dohEndpoint)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects primary endpoint without host`() {
        DnsConfig("10.0.0.2", "fd00::2", "https://")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects primary endpoint with malformed host`() {
        DnsConfig("10.0.0.2", "fd00::2", "https://invalid host/dns-query")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects non-https fallback endpoint`() {
        DnsConfig("10.0.0.2", "fd00::2", "https://dns.nextdns.io/abc123", "http://dns.adguard.com/dns-query")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects fallback endpoint without host`() {
        DnsConfig("10.0.0.2", "fd00::2", "https://dns.nextdns.io/abc123", "https:///dns-query")
    }

    @Test
    fun `selectPrimaryEndpoint uses valid fallback when primary is malformed`() {
        val selected = DnsConfig.selectPrimaryEndpoint("https://", "https://dns.adguard-dns.com/dns-query")
        assertEquals("https://dns.adguard-dns.com/dns-query", selected)
    }

    @Test
    fun `accepts standard https DoH endpoint`() {
        val config = DnsConfig("10.0.0.2", "fd00::2", "https://dns.adguard-dns.com/dns-query")
        assertEquals("https://dns.adguard-dns.com/dns-query", config.dohEndpoint)
    }
}
