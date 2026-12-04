package com.focuslock.data.repository

import com.focuslock.domain.model.FetchOutcome
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.SocketTimeoutException

@OptIn(ExperimentalCoroutinesApi::class)
class PageSignalFetcherImplTest {

    private lateinit var fetcher: PageSignalFetcherImpl
    private lateinit var mockInterceptor: MockInterceptor

    class MockInterceptor : Interceptor {
        var responseBody: String? = null
        var responseCode: Int = 200
        var shouldThrow: Exception? = null
        val requests = mutableListOf<String>()

        override fun intercept(chain: Interceptor.Chain): Response {
            val request = chain.request()
            requests.add(request.url.toString())
            
            shouldThrow?.let { throw it }

            return Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(responseCode)
                .message(if (responseCode == 200) "OK" else "Error")
                .body(responseBody?.toResponseBody("text/html".toMediaType()))
                .build()
        }
    }

    @Before
    fun setup() {
        mockInterceptor = MockInterceptor()
        val client = OkHttpClient.Builder()
            .addInterceptor(mockInterceptor)
            .build()
        fetcher = PageSignalFetcherImpl(client)
    }

    @Test
    fun `test caching normalizes full URL correctly`() = runTest {
        val padding = "a".repeat(150)
        mockInterceptor.responseBody = "<html><head><meta name=\"description\" content=\"Test Description\"></head><body>$padding</body></html>"
        
        // First fetch for a path
        val outcome1 = fetcher.fetchPageSignals("https://example.com/path1")
        assertTrue(outcome1 is FetchOutcome.Success)
        assertEquals(1, mockInterceptor.requests.size)

        // Second fetch for the same path should hit cache
        val outcome2 = fetcher.fetchPageSignals("example.com/path1")
        assertTrue(outcome2 is FetchOutcome.Success)
        assertEquals(1, mockInterceptor.requests.size) // No new request
        
        // Fetch for a different path on same host should NOT hit cache (distinct page)
        val outcome3 = fetcher.fetchPageSignals("example.com/path2")
        assertTrue(outcome3 is FetchOutcome.Success)
        assertEquals(2, mockInterceptor.requests.size) // New request made
    }

    @Test
    fun `test fetch failure does not cache empty result`() = runTest {
        mockInterceptor.shouldThrow = SocketTimeoutException("Timeout")

        // First fetch fails
        val outcome1 = fetcher.fetchPageSignals("https://example.com/error")
        assertTrue(outcome1 is FetchOutcome.FetchError || outcome1 is FetchOutcome.FetchTimeout)
        
        // Fix mock to return success
        val padding = "a".repeat(150)
        mockInterceptor.shouldThrow = null
        mockInterceptor.responseBody = "<html><head><meta name=\"description\" content=\"Success\"></head><body>$padding</body></html>"
        
        // Second fetch should attempt network again (not hit empty cache)
        val outcome2 = fetcher.fetchPageSignals("https://example.com/error")
        assertTrue(outcome2 is FetchOutcome.Success)
        assertEquals("Success", (outcome2 as FetchOutcome.Success).signals["meta_description"])
    }

    @Test
    fun `test short non-blank HTML scans signals while blank body returns empty without polluting cache`() = runTest {
        mockInterceptor.responseBody = "<html><head><title>Short Casino</title></head><body>ok</body></html>"
        val shortOutcome = fetcher.fetchPageSignals("https://example.com/short-title")
        assertTrue(shortOutcome is FetchOutcome.Success)
        assertEquals("Short Casino", (shortOutcome as FetchOutcome.Success).signals["page_title"])

        mockInterceptor.responseBody = "   \n  "
        val blank1 = fetcher.fetchPageSignals("https://example.com/blank")
        assertTrue(blank1 is FetchOutcome.FetchEmpty)
        mockInterceptor.responseBody = "<html><head><title>Filled Page</title></head><body>ok</body></html>"
        val blank2 = fetcher.fetchPageSignals("https://example.com/blank")
        assertTrue(blank2 is FetchOutcome.Success)
        assertEquals("Filled Page", (blank2 as FetchOutcome.Success).signals["page_title"])
    }

    @Test
    fun `test non-success HTTP response is returned as fetch error`() = runTest {
        mockInterceptor.responseCode = 503
        mockInterceptor.responseBody = "service unavailable"

        val outcome = fetcher.fetchPageSignals("https://example.com/unavailable")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertTrue((outcome as FetchOutcome.FetchError).reason.contains("HTTP error: 503"))
    }

    @Test
    fun `test invalid URL is rejected before network access`() = runTest {
        val outcome = fetcher.fetchPageSignals("https://[invalid")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertEquals(0, mockInterceptor.requests.size)
    }

    @Test
    fun `test private address is blocked by SSRF protection`() = runTest {
        val outcome = fetcher.fetchPageSignals("http://127.0.0.1/private")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertTrue((outcome as FetchOutcome.FetchError).reason.contains("private address"))
        assertEquals(0, mockInterceptor.requests.size)
    }

    @Test
    fun `test numeric IP literal short-circuits SSRF even when activeVpnService is set`() = runTest {
        fetcher.activeVpnService = io.mockk.mockk(relaxed = true)
        val outcome = fetcher.fetchPageSignals("http://127.0.0.1/private")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertTrue((outcome as FetchOutcome.FetchError).reason.contains("private address"))
        assertEquals(0, mockInterceptor.requests.size)
    }

    @Test
    fun `test activeVpnService rejects hostname resolving to loopback before connection`() = runTest {
        fetcher.activeVpnService = io.mockk.mockk(relaxed = true)
        fetcher.vpnDnsOverride = object : okhttp3.Dns {
            override fun lookup(hostname: String) = listOf(java.net.InetAddress.getByName("127.0.0.1"))
        }
        val outcome = fetcher.fetchPageSignals("https://rebind.example/private")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertTrue((outcome as FetchOutcome.FetchError).reason.contains("private address"))
        assertEquals(0, mockInterceptor.requests.size)
    }

    @Test
    fun `test redirect to private host is blocked`() = runTest {
        val redirectChainInterceptor = Interceptor { chain ->
            val req = chain.request()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(302)
                .message("Found")
                .header("Location", "http://127.0.0.1/admin")
                .body("".toResponseBody("text/html".toMediaType()))
                .build()
        }
        val redirectClient = OkHttpClient.Builder()
            .addInterceptor(redirectChainInterceptor)
            .build()
        val redirectFetcher = PageSignalFetcherImpl(redirectClient)

        val outcome = redirectFetcher.fetchPageSignals("https://example.com/")

        assertTrue(outcome is FetchOutcome.FetchError)
        assertTrue((outcome as FetchOutcome.FetchError).reason.contains("downgrade"))
    }

    @Test
    fun `test IPv6 NAT64 and IPv4-compatible and non-standard redirect port are blocked`() = runTest {
        val nat64 = fetcher.fetchPageSignals("https://[64:ff9b::127.0.0.1]/")
        assertTrue(nat64 is FetchOutcome.FetchError)
        assertTrue((nat64 as FetchOutcome.FetchError).reason.contains("private address"))

        val v4compat = fetcher.fetchPageSignals("https://[::10.0.0.1]/")
        assertTrue(v4compat is FetchOutcome.FetchError)
        assertTrue((v4compat as FetchOutcome.FetchError).reason.contains("private address"))

        val portClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "https://1.1.1.1:8443/secret")
                    .body("".toResponseBody("text/html".toMediaType()))
                    .build()
            }
            .build()
        val portOutcome = PageSignalFetcherImpl(portClient).fetchPageSignals("https://1.1.1.1/")
        assertTrue(portOutcome is FetchOutcome.FetchError)
        assertTrue((portOutcome as FetchOutcome.FetchError).reason.contains("port"))
    }

    @Test
    fun `test readBoundedHtml enforces 16384 character ceiling`() = runTest {
        val hugeBody = "x".repeat(25_000)
        mockInterceptor.responseBody = "<html><head><title>Title</title></head><body>$hugeBody</body></html>"

        val outcome = fetcher.fetchPageSignals("https://example.com/huge")

        assertTrue(outcome is FetchOutcome.Success)
        val bodyText = (outcome as FetchOutcome.Success).signals["body_text"]
        assertTrue((bodyText?.length ?: 0) <= 2000)
        // Verify raw readBoundedHtml directly against a 25k char stream
        val method = PageSignalFetcherImpl::class.java.getDeclaredMethod("readBoundedHtml", Response::class.java)
            .apply { isAccessible = true }
        val response = Response.Builder()
            .request(okhttp3.Request.Builder().url("https://example.com/").build())
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(hugeBody.toResponseBody("text/html".toMediaType()))
            .build()
        val readText = response.use { method.invoke(fetcher, it) as String }
        assertEquals(16_384, readText.length)
    }

    @Test
    fun `test clearVpnService invalidates only matching VPN resources and survives no-VPN fetches`() {
        val vpnA = io.mockk.mockk<android.net.VpnService>(relaxed = true)
        val vpnB = io.mockk.mockk<android.net.VpnService>(relaxed = true)
        val cachedField = PageSignalFetcherImpl::class.java.getDeclaredField("cachedVpnResources")
            .apply { isAccessible = true }
        val vpnResourcesFor = PageSignalFetcherImpl::class.java.getDeclaredMethod("vpnResourcesFor")
            .apply { isAccessible = true }

        fetcher.activeVpnService = vpnA
        vpnResourcesFor.invoke(fetcher)
        assertTrue(cachedField.get(fetcher) != null)

        // Replacement VPN B takes over before old VPN A teardown runs
        fetcher.activeVpnService = vpnB
        vpnResourcesFor.invoke(fetcher)
        fetcher.clearVpnService(vpnA)
        val afterOldClear = cachedField.get(fetcher) as? Triple<*, *, *>
        assertTrue(afterOldClear?.first === vpnB)
        assertTrue(fetcher.activeVpnService === vpnB)

        // Teardown of active VPN B clears cached resources even before any no-VPN fetch
        fetcher.clearVpnService(vpnB)
        assertNull(fetcher.activeVpnService)
        assertNull(cachedField.get(fetcher))
    }

    @Test
    fun `test non-retryable failure log omits URL and exception`() = runTest {
        val logged = mutableListOf<String>()
        val tree = object : timber.log.Timber.DebugTree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                logged.add("$message|throwable=${t != null}")
            }
        }
        timber.log.Timber.plant(tree)
        try {
            val outcome = fetcher.fetchPageSignals("http://127.0.0.1/secret-token-path")
            assertTrue(outcome is FetchOutcome.FetchError)
            assertTrue(logged.any { it.contains("blocked_private_address") && !it.contains("secret-token-path") && it.endsWith("throwable=false") })
        } finally {
            timber.log.Timber.uproot(tree)
        }
    }
}
