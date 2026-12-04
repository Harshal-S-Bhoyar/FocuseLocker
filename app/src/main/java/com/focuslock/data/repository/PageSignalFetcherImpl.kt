package com.focuslock.data.repository

import android.net.VpnService
import com.focuslock.domain.model.FetchOutcome
import com.focuslock.domain.repository.PageSignalFetcher
import com.focuslock.domain.util.SimpleLruCache
import com.focuslock.domain.vpn.DnsPolicyEvaluator
import com.focuslock.service.vpn.BootstrapDns
import com.focuslock.service.vpn.ProtectedSocketFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jsoup.Jsoup
import timber.log.Timber
import java.io.IOException
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Singleton
class PageSignalFetcherImpl @Inject constructor(
    private val okHttpClient: OkHttpClient
) : PageSignalFetcher {

    private class NonRetryableFetchException(
        val code: String,
        message: String,
        cause: Throwable? = null
    ) : Exception(message, cause)

    private val vpnResourceLock = Any()

    @Volatile
    var activeVpnService: VpnService? = null

    @Volatile
    internal var vpnDnsOverride: Dns? = null

    @Volatile
    private var cachedVpnResources: Triple<VpnService, BootstrapDns, ProtectedSocketFactory>? = null

    fun clearVpnService(vpn: VpnService) {
        synchronized(vpnResourceLock) {
            if (activeVpnService === vpn) {
                activeVpnService = null
            }
            if (cachedVpnResources?.first === vpn) {
                cachedVpnResources = null
            }
        }
    }

    private val descriptionCache = SimpleLruCache<String, Map<String, String>>(200)

    override suspend fun fetchPageSignals(urlStr: String): FetchOutcome = withContext(Dispatchers.IO) {
        val initialUrl = ensureHttpScheme(urlStr).toHttpUrlOrNull()?.newBuilder()?.fragment(null)?.build()
            ?: return@withContext FetchOutcome.FetchError("Invalid URL")
        val cacheKey = initialUrl.toString()

        descriptionCache.get(cacheKey)?.let { return@withContext FetchOutcome.Success(it) }

        var lastException: Exception? = null
        repeat(2) { attempt ->
            try {
                return@withContext withTimeout(8000L) {
                    fetchOnceWithSsrfGuard(initialUrl, cacheKey)
                }
            } catch (e: NonRetryableFetchException) {
                Timber.w("Non-retryable signal fetch failure: %s", e.code)
                return@withContext FetchOutcome.FetchError(e.message ?: "Blocked request")
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                lastException = e
                if (attempt == 0) delay(500L)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Error fetching page signals")
                lastException = e
                if (attempt == 0) delay(500L)
            }
        }

        if (lastException is kotlinx.coroutines.TimeoutCancellationException) {
            FetchOutcome.FetchTimeout
        } else {
            FetchOutcome.FetchError(lastException?.message ?: "Unknown Error")
        }
    }

    private suspend fun fetchOnceWithSsrfGuard(initialUrl: HttpUrl, cacheKey: String): FetchOutcome {
        val (bootstrapDns, socketFactory) = vpnResourcesFor()
        val resolvedHosts = ConcurrentHashMap<String, InetAddress>()
        resolvedHosts[initialUrl.host] = resolvePublicAddress(initialUrl.host, bootstrapDns)

        val safeBuilder = okHttpClient.newBuilder()
            .cache(null)
            .proxy(Proxy.NO_PROXY)
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(4, TimeUnit.SECONDS)
            .callTimeout(8, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    resolvedHosts[hostname]?.let { return listOf(it) }
                    throw java.net.UnknownHostException("SSRF blocked host: $hostname")
                }
            })
        if (socketFactory != null) {
            safeBuilder.socketFactory(socketFactory)
        }
        val safeClient = safeBuilder.build()

        var currentUrl = initialUrl
        var finalResponse: Response? = null
        try {
            for (hop in 0..2) {
                val request = Request.Builder()
                    .url(currentUrl)
                    .get()
                    .header("User-Agent", USER_AGENT)
                    .header("Range", "bytes=0-8191")
                    .build()

                val hopResp = safeClient.newCall(request).awaitResponse()
                if (!hopResp.isRedirect || hop == 2) {
                    finalResponse = hopResp
                    break
                }

                val location = hopResp.header("Location")
                if (location == null) {
                    finalResponse = hopResp
                    break
                }
                val nextUrl = currentUrl.resolve(location)
                hopResp.close()
                if (nextUrl == null) throw NonRetryableFetchException("invalid_redirect_url", "Invalid redirect URL")
                validateRedirectTarget(currentUrl, nextUrl)
                resolvedHosts.computeIfAbsent(nextUrl.host) { resolvePublicAddress(it, bootstrapDns) }
                currentUrl = nextUrl
            }

            val resp = requireNotNull(finalResponse) { "Response is null after redirect loop" }
            if (!resp.isSuccessful) {
                if (resp.code in 400..499) {
                    throw NonRetryableFetchException("http_${resp.code}", "HTTP error: ${resp.code}")
                }
                throw IOException("HTTP error: ${resp.code}")
            }

            val totalHtml = readBoundedHtml(resp)
            if (totalHtml.isBlank()) return FetchOutcome.FetchEmpty

            val signals = extractSignals(totalHtml)
            if (signals.isEmpty()) return FetchOutcome.FetchEmpty
            descriptionCache.put(cacheKey, signals)
            return FetchOutcome.Success(signals)
        } finally {
            finalResponse?.close()
        }
    }

    private fun validateRedirectTarget(fromUrl: HttpUrl, nextUrl: HttpUrl) {
        if (nextUrl.scheme != "http" && nextUrl.scheme != "https") {
            throw NonRetryableFetchException("blocked_redirect_scheme", "Blocked redirect scheme: ${nextUrl.scheme}")
        }
        if (fromUrl.scheme == "https" && nextUrl.scheme == "http") {
            throw NonRetryableFetchException("blocked_https_downgrade", "Blocked HTTPS to HTTP downgrade redirect")
        }
        if (nextUrl.port != 80 && nextUrl.port != 443) {
            throw NonRetryableFetchException("blocked_redirect_port", "Blocked redirect port: ${nextUrl.port}")
        }
    }

    private fun readBoundedHtml(resp: Response): String {
        val reader = resp.body?.byteStream()?.bufferedReader() ?: return ""
        val charBuffer = CharArray(8192)
        val totalHtml = StringBuilder(8192)
        val maxChars = charBuffer.size * 2
        reader.use {
            while (totalHtml.length < maxChars) {
                val toRead = minOf(charBuffer.size, maxChars - totalHtml.length)
                val n = it.read(charBuffer, 0, toRead)
                if (n <= 0) break
                totalHtml.append(charBuffer, 0, n)
            }
        }
        return totalHtml.toString()
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onResponse(call: Call, response: Response) {
                if (!cont.isActive) {
                    response.close()
                    return
                }
                cont.resume(response) { _, value, _ -> value.close() }
            }

            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }
        })
    }

    private fun vpnResourcesFor(): Pair<Dns?, ProtectedSocketFactory?> {
        val triple = synchronized(vpnResourceLock) {
            val vpn = activeVpnService
            if (vpn == null) {
                cachedVpnResources = null
                return null to null
            }
            cachedVpnResources?.takeIf { it.first === vpn }
                ?: Triple(vpn, BootstrapDns(vpn), ProtectedSocketFactory(vpn)).also {
                    cachedVpnResources = it
                }
        }
        val dns = vpnDnsOverride ?: triple.second
        return dns to triple.third
    }

    private fun resolvePublicAddress(host: String, bootstrapDns: Dns?): InetAddress {
        val addresses = try {
            when {
                DnsPolicyEvaluator.isNumericIpLiteral(host) -> listOf(InetAddress.getByName(host))
                bootstrapDns != null -> bootstrapDns.lookup(host)
                else -> InetAddress.getAllByName(host).toList()
            }
        } catch (e: Exception) {
            throw Exception("DNS resolution failed: ${e.message}", e)
        }

        for (candidate in addresses) {
            if (!isPrivateHost(candidate)) return candidate
        }
        if (addresses.isNotEmpty()) {
            throw NonRetryableFetchException("blocked_private_address", "Blocked: private address")
        }
        throw Exception("DNS resolution failed: empty address list")
    }

    private fun ensureHttpScheme(urlStr: String): String =
        if (urlStr.startsWith("http://", ignoreCase = true) || urlStr.startsWith("https://", ignoreCase = true)) {
            urlStr
        } else {
            "https://$urlStr"
        }

    private fun isPrivateHost(addr: InetAddress): Boolean {
        if (addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress ||
            addr.isAnyLocalAddress || addr.isMulticastAddress
        ) {
            return true
        }
        var address = addr.address
        if (address.size == 16) {
            val b = IntArray(address.size) { address[it].toInt() and 0xFF }
            if ((b[0] and 0xFE) == 0xFC) return true // fc00::/7 unique local
            if (b[0] == 0x20 && b[1] == 0x02) return true // 2002::/16 6to4 tunnel
            if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) return true // 2001::/32 Teredo
            if (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && b[3] == 0xB8) return true // 2001:db8::/32 docs
            if (b[0] == 0x01 && b[1] == 0x00 && (2..7).all { b[it] == 0 }) return true // 100::/64 discard
            if (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B) {
                if (b[4] == 0x00 && b[5] == 0x01) return true // 64:ff9b:1::/48 local NAT64
                if ((4..11).all { b[it] == 0 }) address = address.copyOfRange(12, 16) // 64:ff9b::/96 NAT64
            } else if ((0..9).all { b[it] == 0 } && b[10] == 0xFF && b[11] == 0xFF) {
                address = address.copyOfRange(12, 16) // ::ffff:0:0/96 IPv4-mapped
            } else if ((0..11).all { b[it] == 0 }) {
                address = address.copyOfRange(12, 16) // ::/96 IPv4-compatible
            }
        }
        if (address.size == 4) {
            val b0 = address[0].toInt() and 0xFF
            val b1 = address[1].toInt() and 0xFF
            val b2 = address[2].toInt() and 0xFF
            return b0 == 0 || b0 == 10 || b0 == 127 || b0 >= 240 ||
                (b0 == 100 && b1 in 64..127) ||
                (b0 == 169 && b1 == 254) ||
                (b0 == 172 && b1 in 16..31) ||
                (b0 == 192 && b1 == 168) ||
                (b0 == 192 && b1 == 0 && (b2 == 0 || b2 == 2)) ||
                (b0 == 198 && b1 in 18..19) ||
                (b0 == 198 && b1 == 51 && b2 == 100) ||
                (b0 == 203 && b1 == 0 && b2 == 113)
        }
        return false
    }

    private fun extractSignals(html: String): Map<String, String> {
        val doc = Jsoup.parse(html)
        val head = doc.head()
        return mapOf(
            "meta_description" to (head?.select("meta[name=description]")?.attr("content").orEmpty()),
            "meta_keywords" to (head?.select("meta[name=keywords]")?.attr("content").orEmpty()),
            "og_title" to (head?.select("meta[property=og:title]")?.attr("content").orEmpty()),
            "og_description" to (head?.select("meta[property=og:description]")?.attr("content").orEmpty()),
            "twitter_description" to (head?.select("meta[name=twitter:description]")?.attr("content").orEmpty()),
            "page_title" to (head?.selectFirst("title")?.text().orEmpty()),
            "first_h1" to (doc.selectFirst("h1")?.text().orEmpty()),
            "body_text" to (doc.body()?.text()?.take(2000).orEmpty())
        ).filterValues { it.isNotBlank() }
    }

    companion object {
        private const val USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
    }
}
