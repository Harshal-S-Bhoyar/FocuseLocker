package com.focuslock.domain.vpn

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsPolicyEvaluatorTest {

    @Test
    fun `short keyword matches dot-separated DNS label without substring false-positive`() {
        val rules = DnsPolicyEvaluator.compileKeywordRules(listOf("bet", "ass"))

        assertEquals("bet", DnsPolicyEvaluator.matchHostname("play.bet.com", rules))
        assertEquals("bet", DnsPolicyEvaluator.matchHostname("bet.com", rules))
        assertEquals("bet", DnsPolicyEvaluator.matchHostname("best-bet.com", rules))
        assertEquals("bet", DnsPolicyEvaluator.matchHostname("my_bet_site.com", rules))
        assertNull(DnsPolicyEvaluator.matchHostname("alphabet.com", rules))
        assertNull(DnsPolicyEvaluator.matchHostname("class.com", rules))
    }

    @Test
    fun `long keyword matches across normalized host and individual labels`() {
        val rules = DnsPolicyEvaluator.compileKeywordRules(listOf("casino"))

        assertEquals("casino", DnsPolicyEvaluator.matchHostname("bestc4sino.org", rules))
        assertEquals("casino", DnsPolicyEvaluator.matchHostname("cas.ino.example.com", rules))
        assertNull(DnsPolicyEvaluator.matchHostname("example.com", rules))
    }

    @Test
    fun `safeSearchTarget rewrites exact Google, Bing, and DuckDuckGo search hosts only`() {
        assertEquals("forcesafesearch.google.com", DnsPolicyEvaluator.safeSearchTarget("www.google.com"))
        assertEquals("forcesafesearch.google.com", DnsPolicyEvaluator.safeSearchTarget("google.co.in"))
        assertEquals("forcesafesearch.google.com", DnsPolicyEvaluator.safeSearchTarget("images.google.com.au"))
        assertEquals("forcesafesearch.google.com", DnsPolicyEvaluator.safeSearchTarget("google.de"))
        assertEquals("strict.bing.com", DnsPolicyEvaluator.safeSearchTarget("www.bing.com"))
        assertEquals("strict.bing.com", DnsPolicyEvaluator.safeSearchTarget("bing.com"))
        assertEquals("safe.duckduckgo.com", DnsPolicyEvaluator.safeSearchTarget("duckduckgo.com"))
        assertEquals("safe.duckduckgo.com", DnsPolicyEvaluator.safeSearchTarget("www.duckduckgo.com"))

        assertNull(DnsPolicyEvaluator.safeSearchTarget("mail.google.com"))
        assertNull(DnsPolicyEvaluator.safeSearchTarget("accounts.google.com"))
        assertNull(DnsPolicyEvaluator.safeSearchTarget("play.google.com"))
        assertNull(DnsPolicyEvaluator.safeSearchTarget("example.com"))
    }

    @Test
    fun `isSearchEngineHost recognizes regional Google and search engines`() {
        assertTrue(DnsPolicyEvaluator.isSearchEngineHost("www.google.co.uk"))
        assertTrue(DnsPolicyEvaluator.isSearchEngineHost("search.brave.com"))
        assertTrue(DnsPolicyEvaluator.isSearchEngineHost("duckduckgo.com"))
        assertFalse(DnsPolicyEvaluator.isSearchEngineHost("example.com"))
    }

    @Test
    fun `isNumericIpLiteral identifies IPv4 and IPv6 literals`() {
        assertTrue(DnsPolicyEvaluator.isNumericIpLiteral("127.0.0.1"))
        assertTrue(DnsPolicyEvaluator.isNumericIpLiteral("::1"))
        assertTrue(DnsPolicyEvaluator.isNumericIpLiteral("[2001:db8::1]"))
        assertFalse(DnsPolicyEvaluator.isNumericIpLiteral("example.com"))
        assertFalse(DnsPolicyEvaluator.isNumericIpLiteral("127.0.0.1.example.com"))
    }
}
