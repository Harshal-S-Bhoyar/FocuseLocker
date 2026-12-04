package com.focuslock.service.vpn

import android.os.ParcelFileDescriptor
import com.focuslock.domain.util.SimpleLruCache
import com.focuslock.domain.vpn.DnsPolicyEvaluator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.coroutines.coroutineContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import timber.log.Timber
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class VpnPacketLoop(
    private val vpnInterface: ParcelFileDescriptor,
    private val dnsConfig: DnsConfig,
    private val okHttpClient: OkHttpClient,
    private val isDomainBlocked: (String) -> Boolean,
    private val injectedInputStream: java.io.InputStream? = null,
    private val injectedOutputStream: OutputStream? = null,
    private val isSafeSearchActive: () -> Boolean = { false },
    private val onDomainForwarded: ((String, Int) -> Unit)? = null,
    private val isDomainBlockedWithQtype: ((String, Int?) -> Boolean)? = null
) {
    private val TAG = "SVC_VPN_PACKET"
    private val loopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // ponytail: 32-buffer pool (~1MB ceiling) & 64-permit semaphore handle mobile DNS bursts
    private val bufferPool = java.util.concurrent.ArrayBlockingQueue<ByteArray>(32)
    private val dohSemaphore = Semaphore(64)
    private val outputLock = Any()

    private val dohClient: OkHttpClient = runCatching {
        if (okHttpClient.followSslRedirects) {
            okHttpClient.newBuilder().followSslRedirects(false).build()
        } else {
            okHttpClient
        }
    }.getOrElse { okHttpClient }

    private data class CachedDns(val payload: ByteArray, val expiresAt: Long)
    private data class DnsQuestion(val name: String, val qtype: Int, val qclass: Int, val endPos: Int)

    private val dnsCache = SimpleLruCache<String, CachedDns>(MAX_CACHE_ENTRIES)

    companion object {
        const val MAX_CACHE_TTL_SECONDS = 60L
        const val MAX_CACHE_ENTRIES = 2048
        const val DNS_HEADER_LENGTH = 12
        const val POOL_BUFFER_SIZE = 32767
        private const val MAX_DOH_RESPONSE_BYTES = 16384L
        private const val QTYPE_A = 1
        private const val QTYPE_AAAA = 28
        private const val QTYPE_SVCB = 64
        private const val QTYPE_HTTPS = 65
        private const val RCODE_NOERROR = 0
        private const val RCODE_SERVFAIL = 2
        private const val RCODE_NXDOMAIN = 3
    }

    private fun getBuffer(): ByteArray = bufferPool.poll() ?: ByteArray(POOL_BUFFER_SIZE)

    private fun releaseBuffer(buffer: ByteArray) {
        if (buffer.size == POOL_BUFFER_SIZE) bufferPool.offer(buffer)
    }

    suspend fun runLoop() = withContext(Dispatchers.IO) {
        val inputStream = injectedInputStream ?: FileInputStream(vpnInterface.fileDescriptor)
        val outputStream = injectedOutputStream ?: FileOutputStream(vpnInterface.fileDescriptor)
        val packetArray = ByteArray(POOL_BUFFER_SIZE)
        val packet = ByteBuffer.wrap(packetArray)
        val nxBuffer = ByteArray(POOL_BUFFER_SIZE)

        try {
            while (isActive) {
                yield()
                val length = inputStream.read(packetArray)
                if (length == 0) {
                    delay(100L)
                    continue
                }
                if (length < 0) {
                    Timber.tag(TAG).w("TUN read returned EOF — exiting packet loop")
                    break
                }
                packet.limit(length)
                packet.position(0)
                val frame = DnsWireCodec.parseDnsUdpFrame(packet, length) ?: continue
                handleIncomingPacket(packet, packetArray, length, frame, nxBuffer, outputStream)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Timber.tag(TAG).w(e, "TUN stream closed — exiting packet loop")
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "Packet loop error")
        } finally {
            runCatching { inputStream.close() }
            runCatching { outputStream.close() }
            loopScope.cancel()
        }
    }

    private fun handleIncomingPacket(
        packet: ByteBuffer,
        packetArray: ByteArray,
        length: Int,
        frame: DnsUdpFrame,
        nxBuffer: ByteArray,
        outputStream: OutputStream
    ) {
        val domain = try {
            DnsPacketParser.extractDomainName(packet, length)
        } catch (e: Exception) {
            Timber.tag(TAG).w(e, "Error parsing DNS domain")
            return
        }
        if (domain == null) {
            Timber.tag(TAG).w("DNS PARSE FAILED: Could not extract domain from packet")
            return
        }

        val qtype = DnsTtlParser.queryType(packetArray, frame.dnsOffset, frame.dnsPayloadLength)
        if (isBlocked(domain, qtype)) {
            Timber.tag(TAG).v("DNS BLOCKED (local): $domain")
            writeNxDomainPacket(packetArray, length, frame, nxBuffer, outputStream)
            return
        }

        val safeSearchActive = isSafeSearchActive()
        val safeSearchTarget = if (safeSearchActive) DnsPolicyEvaluator.safeSearchTarget(domain) else null
        if (safeSearchTarget != null && (qtype == QTYPE_SVCB || qtype == QTYPE_HTTPS)) {
            writeEmptyReplyOrWarn(packetArray, frame, RCODE_NOERROR, domain, outputStream)
            return
        }

        if (qtype != null && serveCachedResponse(domain, qtype, safeSearchActive, packetArray, frame, outputStream)) {
            Timber.tag(TAG).v("DNS CACHE HIT: $domain")
            onDomainForwarded?.invoke(domain, qtype)
            return
        }

        if (!dohSemaphore.tryAcquire()) {
            Timber.tag(TAG).w("DoH semaphore saturated — returning SERVFAIL for $domain")
            writeEmptyReplyOrWarn(packetArray, frame, RCODE_SERVFAIL, domain, outputStream)
            return
        }

        dispatchDoHTask(packetArray, length, frame, domain, qtype, safeSearchActive, safeSearchTarget, outputStream)
    }

    private fun dispatchDoHTask(
        packetArray: ByteArray,
        length: Int,
        frame: DnsUdpFrame,
        domain: String,
        qtype: Int?,
        safeSearchActive: Boolean,
        safeSearchTarget: String?,
        outputStream: OutputStream
    ) {
        val packetBytes = getBuffer()
        val released = AtomicBoolean(false)
        fun releaseResources() {
            if (released.compareAndSet(false, true)) {
                releaseBuffer(packetBytes)
                dohSemaphore.release()
            }
        }
        try {
            System.arraycopy(packetArray, 0, packetBytes, 0, length)
            val job = loopScope.launch {
                try {
                    if (safeSearchTarget != null && (qtype == QTYPE_A || qtype == QTYPE_AAAA)) {
                        handleSafeSearchQuery(packetBytes, outputStream, domain, safeSearchTarget, qtype, frame)
                    } else {
                        forwardDnsViaDoH(packetBytes, outputStream, domain, qtype, safeSearchActive, frame)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Timber.tag(TAG).e(e, "DNS task failed for $domain")
                } finally {
                    releaseResources()
                }
            }
            job.invokeOnCompletion { releaseResources() }
        } catch (e: Exception) {
            releaseResources()
            throw e
        }
    }

    private fun isBlocked(domain: String, qtype: Int?): Boolean =
        isDomainBlockedWithQtype?.invoke(domain, qtype) ?: isDomainBlocked(domain)

    private fun writeNxDomainPacket(
        source: ByteArray,
        length: Int,
        frame: DnsUdpFrame,
        target: ByteArray,
        outputStream: OutputStream
    ) {
        System.arraycopy(source, 0, target, 0, length)
        target[frame.dnsOffset + 2] = (target[frame.dnsOffset + 2].toInt() or 0x80).toByte()
        target[frame.dnsOffset + 3] = ((target[frame.dnsOffset + 3].toInt() and 0xF0) or RCODE_NXDOMAIN).toByte()
        DnsWireCodec.finalizeTunPacket(target, length, frame.ipHeaderLength, frame.udpOffset, frame.isIpv6)
        writeTunBytes(outputStream, target, length)
    }

    private fun writeEmptyReplyOrWarn(
        packetBytes: ByteArray,
        frame: DnsUdpFrame,
        rcode: Int,
        domain: String,
        outputStream: OutputStream
    ) {
        val reply = DnsWireCodec.buildEmptyDnsReply(packetBytes, frame.dnsOffset, frame.dnsPayloadLength, rcode)
        if (reply == null) {
            Timber.tag(TAG).w("Failed to build empty DNS reply (rcode=$rcode) for $domain")
            return
        }
        writeTunResponse(packetBytes, frame, reply, outputStream)
    }

    private fun writeTunBytes(outputStream: OutputStream, data: ByteArray, length: Int) {
        synchronized(outputLock) {
            outputStream.write(data, 0, length)
        }
    }

    private fun writeTunResponse(
        packetBytes: ByteArray,
        frame: DnsUdpFrame,
        responseData: ByteArray,
        outputStream: OutputStream
    ) {
        val responseLength = frame.dnsOffset + responseData.size
        require(responseLength <= 65535) { "Response length $responseLength exceeds UDP/IP maximum" }
        val responseArray = if (responseLength > POOL_BUFFER_SIZE) ByteArray(responseLength) else getBuffer()
        try {
            System.arraycopy(packetBytes, 0, responseArray, 0, frame.dnsOffset)
            System.arraycopy(responseData, 0, responseArray, frame.dnsOffset, responseData.size)
            // Restore original query transaction ID so client sockets match the DoH/cached reply
            responseArray[frame.dnsOffset] = packetBytes[frame.dnsOffset]
            responseArray[frame.dnsOffset + 1] = packetBytes[frame.dnsOffset + 1]
            DnsWireCodec.finalizeTunPacket(responseArray, responseLength, frame.ipHeaderLength, frame.udpOffset, frame.isIpv6)
            writeTunBytes(outputStream, responseArray, responseLength)
        } finally {
            releaseBuffer(responseArray)
        }
    }

    private fun cacheKey(
        domain: String,
        qtype: Int,
        packetBytes: ByteArray,
        frame: DnsUdpFrame,
        safeSearchActive: Boolean
    ) = "${domain.lowercase()}|$qtype|${queryFingerprint(packetBytes, frame)}|safeSearch=$safeSearchActive"

    private fun queryFingerprint(packetBytes: ByteArray, frame: DnsUdpFrame): Int {
        val start = frame.dnsOffset + DNS_HEADER_LENGTH
        val end = frame.dnsOffset + frame.dnsPayloadLength
        if (start >= end || end > packetBytes.size) return 0
        var hash = packetBytes[frame.dnsOffset + 3].toInt() and 0x10
        for (i in start until end) hash = 31 * hash + packetBytes[i]
        return hash
    }

    private fun cacheDnsPayload(
        domain: String,
        packetBytes: ByteArray,
        frame: DnsUdpFrame,
        responseData: ByteArray,
        safeSearchActive: Boolean
    ) {
        val qtype = DnsTtlParser.queryType(packetBytes, frame.dnsOffset, frame.dnsPayloadLength) ?: return
        val ttl = DnsTtlParser.minAnswerTtl(responseData, 0, responseData.size) ?: return
        if (ttl <= 0) return
        val clamped = ttl.coerceAtMost(MAX_CACHE_TTL_SECONDS)
        dnsCache.put(
            cacheKey(domain, qtype, packetBytes, frame, safeSearchActive),
            CachedDns(responseData.copyOf(), System.currentTimeMillis() + clamped * 1000L)
        )
    }

    private fun serveCachedResponse(
        domain: String,
        qtype: Int,
        safeSearchActive: Boolean,
        packetArray: ByteArray,
        frame: DnsUdpFrame,
        outputStream: OutputStream
    ): Boolean {
        val key = cacheKey(domain, qtype, packetArray, frame, safeSearchActive)
        val entry = dnsCache.get(key) ?: return false
        val remainingMs = entry.expiresAt - System.currentTimeMillis()
        if (remainingMs <= 0L) {
            dnsCache.remove(key)
            return false
        }
        val remainingSecs = (remainingMs / 1000L).coerceAtLeast(0L)
        val agedPayload = DnsTtlParser.withCappedAnswerTtls(entry.payload, 0, entry.payload.size, remainingSecs)
            ?: entry.payload
        writeTunResponse(packetArray, frame, agedPayload, outputStream)
        return true
    }

    private suspend fun handleSafeSearchQuery(
        packetBytes: ByteArray,
        outputStream: OutputStream,
        domain: String,
        vipTarget: String,
        qtype: Int,
        frame: DnsUdpFrame
    ) = withContext(Dispatchers.IO) {
        val terminalRrs = mutableListOf<Pair<Long, ByteArray>>()
        var currentHost = vipTarget
        var failed = false
        var pendingCname = false
        var minCnameTtl: Long? = null

        for (hop in 0..2) {
            val vipResponse = executeDoH(DnsWireCodec.buildSimpleDnsQuery(currentHost, qtype))
            if (vipResponse == null) {
                failed = true
                break
            }
            val parsed = DnsWireCodec.extractTerminalAndCname(vipResponse, qtype)
            if (parsed.rcode != RCODE_NOERROR) {
                failed = true
                break
            }
            if (parsed.minCnameTtl != null) {
                minCnameTtl = minCnameTtl?.let { minOf(it, parsed.minCnameTtl) } ?: parsed.minCnameTtl
            }
            if (parsed.terminalRrs.isNotEmpty()) {
                terminalRrs.addAll(parsed.terminalRrs)
                pendingCname = false
                break
            }
            val nextCname = parsed.cnameTarget
            if (nextCname.isNullOrBlank() || nextCname.equals(currentHost, ignoreCase = true)) {
                pendingCname = false
                break
            }
            currentHost = nextCname
            pendingCname = true
        }
        if (pendingCname) failed = true

        if (isBlocked(domain, qtype)) {
            writeMidFlightNxDomain(packetBytes, frame, outputStream)
            return@withContext
        }

        val maxTtlCap = minCnameTtl?.let { minOf(it, MAX_CACHE_TTL_SECONDS) } ?: MAX_CACHE_TTL_SECONDS
        val builtResponse = when {
            failed -> DnsWireCodec.buildEmptyDnsReply(packetBytes, frame.dnsOffset, frame.dnsPayloadLength, RCODE_SERVFAIL)
            terminalRrs.isEmpty() -> DnsWireCodec.buildEmptyDnsReply(packetBytes, frame.dnsOffset, frame.dnsPayloadLength, RCODE_NOERROR)
            else -> DnsWireCodec.buildSafeSearchAnswer(packetBytes, frame.dnsOffset, frame.dnsPayloadLength, qtype, terminalRrs, maxTtlCap)
        }
        if (builtResponse == null) {
            Timber.tag(TAG).w("SafeSearch dropped reply: could not serialize DNS response for $domain")
            return@withContext
        }
        if (!failed && terminalRrs.isNotEmpty()) {
            cacheDnsPayload(domain, packetBytes, frame, builtResponse, safeSearchActive = true)
        }
        writeTunResponse(packetBytes, frame, builtResponse, outputStream)
    }

    private fun writeMidFlightNxDomain(packetBytes: ByteArray, frame: DnsUdpFrame, outputStream: OutputStream) {
        val pendingLength = frame.dnsOffset + frame.dnsPayloadLength
        val nxBuffer = getBuffer()
        try {
            writeNxDomainPacket(packetBytes, pendingLength, frame, nxBuffer, outputStream)
        } finally {
            releaseBuffer(nxBuffer)
        }
    }

    private suspend fun forwardDnsViaDoH(
        packetBytes: ByteArray,
        outputStream: OutputStream,
        domain: String,
        qtype: Int?,
        safeSearchActive: Boolean,
        frame: DnsUdpFrame
    ) = withContext(Dispatchers.IO) {
        try {
            Timber.tag(TAG).v("DoH fwd: ep=${dnsConfig.dohEndpoint} payload=${frame.dnsPayloadLength}B")
            val responseData = executeDoH(packetBytes, frame.dnsOffset, frame.dnsPayloadLength)
            if (responseData == null) {
                writeEmptyReplyOrWarn(packetBytes, frame, RCODE_SERVFAIL, domain, outputStream)
                return@withContext
            }
            Timber.tag(TAG).v("DoH OK: resp=${responseData.size}B")
            if (isBlocked(domain, qtype)) {
                Timber.tag(TAG).v("DoH fwd blocked mid-flight: $domain")
                writeMidFlightNxDomain(packetBytes, frame, outputStream)
                return@withContext
            }
            val nowSafeSearch = isSafeSearchActive()
            if (!safeSearchActive && nowSafeSearch) {
                val safeSearchTarget = DnsPolicyEvaluator.safeSearchTarget(domain)
                if (safeSearchTarget != null && (qtype == QTYPE_A || qtype == QTYPE_AAAA)) {
                    handleSafeSearchQuery(packetBytes, outputStream, domain, safeSearchTarget, qtype, frame)
                    return@withContext
                }
                if (safeSearchTarget != null && (qtype == QTYPE_SVCB || qtype == QTYPE_HTTPS)) {
                    writeEmptyReplyOrWarn(packetBytes, frame, RCODE_NOERROR, domain, outputStream)
                    return@withContext
                }
            }

            cacheDnsPayload(domain, packetBytes, frame, responseData, nowSafeSearch)
            val wireResponse = DnsTtlParser.withCappedAnswerTtls(
                responseData, 0, responseData.size, MAX_CACHE_TTL_SECONDS
            ) ?: responseData

            writeTunResponse(packetBytes, frame, wireResponse, outputStream)
            if (qtype != null) onDomainForwarded?.invoke(domain, qtype)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Timber.tag(TAG).e(e, "DoH EXC: ep=${dnsConfig.dohEndpoint} ${e.javaClass.simpleName}:${e.message}")
        }
    }

    private suspend fun executeDoH(
        queryBytes: ByteArray,
        queryOffset: Int = 0,
        queryLength: Int = queryBytes.size
    ): ByteArray? {
        val primary = dnsConfig.dohEndpoint
        val fallback = dnsConfig.fallbackDohEndpoint
        val endpoints = buildList {
            add(primary)
            if (fallback.startsWith("https://") && fallback != primary) add(fallback)
        }
        val requestBody = queryBytes.toRequestBody("application/dns-message".toMediaType(), queryOffset, queryLength)

        for (endpoint in endpoints) {
            val request = Request.Builder()
                .url(endpoint)
                .post(requestBody)
                .addHeader("Accept", "application/dns-message")
                .build()
            val result = tryEndpointWithRetry(endpoint, request, queryBytes, queryOffset, queryLength)
            if (result != null) return result
        }
        return null
    }

    private suspend fun tryEndpointWithRetry(
        endpoint: String,
        request: Request,
        queryBytes: ByteArray,
        queryOffset: Int,
        queryLength: Int
    ): ByteArray? {
        var lastException: Exception? = null
        for (attempt in 0..1) {
            var retryable = true
            try {
                val call = dohClient.newCall(request)
                val cancelHandle = coroutineContext[Job]?.invokeOnCompletion { cause ->
                    if (cause != null) call.cancel()
                }
                try {
                    call.execute().use { response ->
                    if (request.url.isHttps && !response.request.url.isHttps) {
                        Timber.tag(TAG).w("DoH rejected HTTPS-to-HTTP redirect from $endpoint")
                        return null
                    }
                    val code = response.code
                    if (!response.isSuccessful) {
                        Timber.tag(TAG).e("DoH FAIL: code=$code ep=$endpoint")
                        if (code in 500..599 && attempt == 0) {
                            return@use
                        }
                        return null
                    }
                    val data = readBoundedDoHBody(endpoint, response) ?: return null
                    if (!isValidDoHReply(queryBytes, queryOffset, queryLength, data)) {
                        Timber.tag(TAG).w("DoH invalid DNS reply (${data.size}B) from $endpoint")
                        return null
                    }
                    val rcode = data[3].toInt() and 0x0F
                    if (rcode == RCODE_SERVFAIL) {
                        Timber.tag(TAG).w("DoH SERVFAIL from $endpoint (attempt=$attempt)")
                        if (attempt == 0) return@use
                        return null
                    }
                    return data
                    }
                } finally {
                    cancelHandle?.dispose()
                }
            } catch (e: java.net.ConnectException) {
                lastException = e
            } catch (e: java.net.SocketException) {
                lastException = e
            } catch (e: java.net.SocketTimeoutException) {
                lastException = e
                Timber.tag(TAG).w("DoH TIMEOUT: ep=$endpoint attempt=$attempt")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "DoH EXC: ep=$endpoint ${e.javaClass.simpleName}:${e.message}")
                retryable = false
            }
            if (!retryable) break
            if (attempt == 0) delay(200L)
        }
        if (lastException != null) {
            Timber.tag(TAG).w("DoH endpoint failed ($endpoint): ${lastException.javaClass.simpleName}:${lastException.message}")
        }
        return null
    }

    private fun readBoundedDoHBody(endpoint: String, response: okhttp3.Response): ByteArray? {
        val body = response.body ?: run {
            Timber.tag(TAG).e("DoH NULL body: ep=$endpoint")
            return null
        }
        if (body.contentLength() > MAX_DOH_RESPONSE_BYTES) {
            Timber.tag(TAG).w("DoH declared body too large (${body.contentLength()}B) from $endpoint")
            return null
        }
        val source = body.source()
        val sink = Buffer()
        var total = 0L
        while (true) {
            val read = source.read(sink, 4096L)
            if (read == -1L) break
            total += read
            if (total > MAX_DOH_RESPONSE_BYTES) {
                Timber.tag(TAG).w("DoH streamed body exceeded ${MAX_DOH_RESPONSE_BYTES}B from $endpoint")
                return null
            }
        }
        return sink.readByteArray()
    }

    private fun isValidDoHReply(
        queryBytes: ByteArray,
        queryOffset: Int,
        queryLength: Int,
        reply: ByteArray
    ): Boolean {
        if (reply.size < DNS_HEADER_LENGTH || (reply[2].toInt() and 0x80) == 0) return false
        val qdCount = u16(reply, 4)
        if (qdCount != 1) return false

        val queryQ = parseQuestion(queryBytes, queryOffset, queryOffset + queryLength) ?: return false
        val replyQ = parseQuestion(reply, 0, reply.size) ?: return false
        if (!replyQ.name.equals(queryQ.name, ignoreCase = true) ||
            replyQ.qtype != queryQ.qtype ||
            replyQ.qclass != queryQ.qclass
        ) {
            return false
        }

        val rrCount = u16(reply, 6) + u16(reply, 8) + u16(reply, 10)
        var pos = replyQ.endPos
        repeat(rrCount) {
            pos = DnsWireCodec.skipDnsName(reply, pos, reply.size) ?: return false
            if (pos + 10 > reply.size) return false
            val rdLen = u16(reply, pos + 8)
            pos += 10
            if (pos + rdLen > reply.size) return false
            pos += rdLen
        }
        return pos == reply.size
    }

    private fun parseQuestion(dns: ByteArray, offset: Int, end: Int): DnsQuestion? {
        if (offset + DNS_HEADER_LENGTH > end) return null
        var pos = offset + DNS_HEADER_LENGTH
        val sb = StringBuilder()
        var jumps = 0
        while (pos < end && jumps++ < 128) {
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) {
                pos++
                if (pos + 4 > end) return null
                return DnsQuestion(sb.toString(), u16(dns, pos), u16(dns, pos + 2), pos + 4)
            }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 2 > end) return null
                val name = DnsWireCodec.readDnsName(dns, pos) ?: return null
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(name)
                pos += 2
                if (pos + 4 > end) return null
                return DnsQuestion(sb.toString(), u16(dns, pos), u16(dns, pos + 2), pos + 4)
            }
            if ((len and 0xC0) != 0) return null
            pos++
            if (pos + len > end) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 0 until len) sb.append((dns[pos + i].toInt() and 0xFF).toChar())
            pos += len
        }
        return null
    }

    private fun u16(bytes: ByteArray, at: Int): Int =
        ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
}
