package com.focuslock.service.vpn

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [34])
class VpnPacketLoopSafeSearchTest {

    private lateinit var pfdClient: ParcelFileDescriptor
    private lateinit var pfdServer: ParcelFileDescriptor
    private lateinit var clientSocket: Socket
    private lateinit var serverConn: Socket
    private val dohCalls = AtomicInteger(0)

    @Before
    fun setup() {
        val serverSocket = java.net.ServerSocket(0)
        val clientThread = kotlin.concurrent.thread {
            clientSocket = Socket("localhost", serverSocket.localPort)
        }
        serverConn = serverSocket.accept()
        clientThread.join()
        serverSocket.close()
        clientSocket.soTimeout = 5000

        val sockets = ParcelFileDescriptor.createSocketPair()
        pfdClient = sockets[0]
        pfdServer = sockets[1]
    }

    @After
    fun teardown() {
        if (::clientSocket.isInitialized) runCatching { clientSocket.close() }
        if (::serverConn.isInitialized) runCatching { serverConn.close() }
        if (::pfdClient.isInitialized) runCatching { pfdClient.close() }
        if (::pfdServer.isInitialized) runCatching { pfdServer.close() }
    }

    private fun qname(vararg labels: String): ByteArray {
        var out = byteArrayOf()
        for (l in labels) {
            out += l.length.toByte()
            out += l.toByteArray()
        }
        return out + byteArrayOf(0)
    }

    private fun queryPacket(domain: List<String>, txid: Int, srcPort: Int, qtype: Int): ByteArray {
        val question = qname(*domain.toTypedArray()) + byteArrayOf(0, qtype.toByte(), 0, 1)
        val dns = byteArrayOf(
            (txid shr 8).toByte(), txid.toByte(), 0x01, 0x00,
            0, 1, 0, 0, 0, 0, 0, 0
        ) + question
        val udpLen = 8 + dns.size
        val totalLen = 20 + udpLen
        val ip = byteArrayOf(
            0x45, 0x00, (totalLen shr 8).toByte(), totalLen.toByte(),
            0x00, 0x00, 0x40, 0x00, 0x40, 0x11, 0x00, 0x00,
            0x0A, 0x00, 0x00, 0x02, 0x0A, 0x00, 0x00, 0x03
        )
        val udp = byteArrayOf(
            (srcPort shr 8).toByte(), srcPort.toByte(), 0x00, 0x35,
            (udpLen shr 8).toByte(), udpLen.toByte(), 0x00, 0x00
        )
        return ip + udp + dns
    }

    private fun readDnsResponse(): ByteArray {
        val input = clientSocket.getInputStream()
        val header = ByteArray(28)
        var read = 0
        while (read < 28) {
            val r = input.read(header, read, 28 - read)
            check(r > 0) { "stream closed" }
            read += r
        }
        val totalLen = ((header[2].toInt() and 0xFF) shl 8) or (header[3].toInt() and 0xFF)
        val rest = ByteArray(totalLen - 28)
        var restRead = 0
        while (restRead < rest.size) {
            val r = input.read(rest, restRead, rest.size - restRead)
            check(r > 0) { "stream closed reading body" }
            restRead += r
        }
        return header + rest
    }

    private fun extractQueryDomain(q: ByteArray): String {
        val header = ByteArray(28).apply {
            this[0] = 0x45
            this[9] = 17
            this[22] = 0
            this[23] = 53
        }
        val packet = header + q
        return DnsPacketParser.extractDomainName(java.nio.ByteBuffer.wrap(packet), packet.size) ?: ""
    }

    private fun u16(b: ByteArray, at: Int) = ((b[at].toInt() and 0xFF) shl 8) or (b[at + 1].toInt() and 0xFF)
    private fun u32(b: ByteArray, at: Int) =
        ((b[at].toLong() and 0xFF) shl 24) or
            ((b[at + 1].toLong() and 0xFF) shl 16) or
            ((b[at + 2].toLong() and 0xFF) shl 8) or
            (b[at + 3].toLong() and 0xFF)

    @Test
    fun `google search A query receives SafeSearch VIP with original question and capped TTL`() = runBlocking {
        val seenQueries = mutableListOf<String>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            seenQueries.add(extractQueryDomain(q))

            // CNAME + A answer with TTL=300
            val question = q.copyOfRange(12, q.size)
            val cnameTarget = qname("forcesafe", "l", "google", "com")
            val cnameRr = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 5, 0, 1,
                0, 0, 1, 44,
                0, cnameTarget.size.toByte()
            ) + cnameTarget
            val aRr = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 1, 44,
                0, 4,
                216.toByte(), 239.toByte(), 38.toByte(), 120.toByte()
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 2, 0, 0, 0, 0
            ) + question + cnameRr + aRr

            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            val packet = queryPacket(listOf("www", "google", "com"), txid = 0x1234, srcPort = 5010, qtype = 1)
            clientSocket.getOutputStream().write(packet)
            clientSocket.getOutputStream().flush()

            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(0x1234, u16(dns, 0))
            assertEquals(0, dns[3].toInt() and 0x0F) // NOERROR
            assertEquals(1, u16(dns, 6)) // ANCOUNT == 1 (unwrapped terminal A RR)

            // Question bytes preserved for www.google.com
            val expectedQuestion = qname("www", "google", "com") + byteArrayOf(0, 1, 0, 1)
            val actualQuestion = dns.copyOfRange(12, 12 + expectedQuestion.size)
            assertArrayEquals(expectedQuestion, actualQuestion)

            val ansOffset = 12 + expectedQuestion.size
            assertEquals(0xC00C, u16(dns, ansOffset))
            assertEquals(1, u16(dns, ansOffset + 2))
            assertEquals(60L, u32(dns, ansOffset + 6))
            assertArrayEquals(
                byteArrayOf(216.toByte(), 239.toByte(), 38.toByte(), 120.toByte()),
                dns.copyOfRange(ansOffset + 12, ansOffset + 16)
            )
            assertEquals(1, dohCalls.get())
            assertEquals(listOf("forcesafesearch.google.com"), seenQueries)
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `QTYPE 65 HTTPS returns NODATA and VIP DoH error returns SERVFAIL`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(500)
                .message("Server Error")
                .body(ByteArray(0).toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            // QTYPE=65 -> immediate NOERROR NODATA, zero DoH calls
            clientSocket.getOutputStream().write(queryPacket(listOf("www", "google", "com"), txid = 0x2222, srcPort = 5011, qtype = 65))
            clientSocket.getOutputStream().flush()
            val nodataResp = readDnsResponse()
            val nodataDns = nodataResp.copyOfRange(28, nodataResp.size)
            assertEquals(0, nodataDns[3].toInt() and 0x0F) // RCODE=0 NOERROR
            assertEquals(0, u16(nodataDns, 6)) // ANCOUNT=0
            assertEquals(0, dohCalls.get())

            // QTYPE=1 with VIP DoH 500 -> RCODE=2 SERVFAIL
            clientSocket.getOutputStream().write(queryPacket(listOf("www", "bing", "com"), txid = 0x3333, srcPort = 5012, qtype = 1))
            clientSocket.getOutputStream().flush()
            val servfailResp = readDnsResponse()
            val servfailDns = servfailResp.copyOfRange(28, servfailResp.size)
            assertEquals(2, servfailDns[3].toInt() and 0x0F) // RCODE=2 SERVFAIL
            assertEquals(0, u16(servfailDns, 6))
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `cache isolates safeSearch active vs inactive and caps forwarded wire TTL at 60s`() = runBlocking {
        var safeSearchFlag = true
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val answer = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 1, 44, // 300s upstream TTL
                0, 4, 1, 2, 3, 4
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + answer
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { safeSearchFlag }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(queryPacket(listOf("example", "com"), txid = 0x4444, srcPort = 5013, qtype = 1))
            clientSocket.getOutputStream().flush()
            val r1 = readDnsResponse()
            val dns1 = r1.copyOfRange(28, r1.size)
            val qLen = qname("example", "com").size + 4
            assertTrue("Forwarded wire TTL must be <= 60s", u32(dns1, 12 + qLen + 6) <= 60L)
            assertEquals(1, dohCalls.get())

            // Flip safeSearchFlag -> cache key differs, so second query must NOT hit safeSearch=true cache
            safeSearchFlag = false
            clientSocket.getOutputStream().write(queryPacket(listOf("example", "com"), txid = 0x5555, srcPort = 5014, qtype = 1))
            clientSocket.getOutputStream().flush()
            readDnsResponse()
            assertEquals(2, dohCalls.get())
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `upstream SERVFAIL rcode becomes SERVFAIL not NODATA`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x82.toByte(), // RCODE=2 SERVFAIL
                0, 1, 0, 0, 0, 0, 0, 0
            ) + question
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(
                queryPacket(listOf("www", "bing", "com"), txid = 0x6666, srcPort = 5015, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(2, dns[3].toInt() and 0x0F)
            assertEquals(0, u16(dns, 6))
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `mid-flight SafeSearch activation delivers unchanged host reply and rewrites search host`() = runBlocking {
        var safeSearchFlag = false
        val seenQueries = mutableListOf<String>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            safeSearchFlag = true
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            seenQueries.add(extractQueryDomain(q))
            val question = q.copyOfRange(12, q.size)
            val answer = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 0, 45,
                0, 4, 9, 9, 9, 9
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + answer
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { safeSearchFlag }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            // Unchanged non-search host delivers existing answer instead of dropping.
            clientSocket.getOutputStream().write(
                queryPacket(listOf("example", "com"), txid = 0x7777, srcPort = 5016, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp1 = readDnsResponse()
            val dns1 = resp1.copyOfRange(28, resp1.size)
            assertEquals(0, dns1[3].toInt() and 0x0F)
            assertEquals(1, u16(dns1, 6))

            // Search host activates mid-flight -> transitions to SafeSearch VIP resolution instead of dropping.
            safeSearchFlag = false
            clientSocket.getOutputStream().write(
                queryPacket(listOf("www", "google", "com"), txid = 0x7778, srcPort = 5016, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp2 = readDnsResponse()
            val dns2 = resp2.copyOfRange(28, resp2.size)
            assertEquals(0, dns2[3].toInt() and 0x0F)
            assertEquals(1, u16(dns2, 6))
            assertTrue(dohCalls.get() >= 3)
            assertTrue(seenQueries.contains("forcesafesearch.google.com"))
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `cache hit still notifies the SmartScan consumer`() = runBlocking {
        val forwarded = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Int>>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val answer = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 1, 44,
                0, 4, 1, 2, 3, 4
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + answer
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { false },
            onDomainForwarded = { domain, qtype -> forwarded.add(domain to qtype) }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            repeat(2) {
                clientSocket.getOutputStream().write(
                    queryPacket(listOf("example", "com"), txid = 0x8888, srcPort = 5017, qtype = 1)
                )
                clientSocket.getOutputStream().flush()
                readDnsResponse()
            }
            val deadline = System.currentTimeMillis() + 2_000
            while (forwarded.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
            assertEquals(1, dohCalls.get())
            assertEquals(listOf("example.com" to 1, "example.com" to 1), forwarded)
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `safe search CNAME hop exhaustion returns SERVFAIL`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val target = qname("hop${dohCalls.get()}", "example", "com")
            val cnameRr = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 5, 0, 1,
                0, 0, 0, 60,
                0, target.size.toByte()
            ) + target
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + cnameRr
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(
                queryPacket(listOf("www", "google", "com"), txid = 0x9999, srcPort = 5018, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(2, dns[3].toInt() and 0x0F) // SERVFAIL after hop exhaustion
            assertEquals(0, u16(dns, 6))
            assertEquals(3, dohCalls.get())
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `DoH reply for a host blocked mid-flight returns NXDOMAIN and skips forwarding`() = runBlocking {
        val blocked = java.util.concurrent.atomic.AtomicBoolean(false)
        val forwarded = java.util.concurrent.CopyOnWriteArrayList<Pair<String, Int>>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            blocked.set(true)
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val answer = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 0, 60,
                0, 4, 1, 2, 3, 4
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + answer
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { blocked.get() },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { false },
            onDomainForwarded = { domain, qtype -> forwarded.add(domain to qtype) }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(
                queryPacket(listOf("example", "com"), txid = 0xAAAA, srcPort = 5019, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(3, dns[3].toInt() and 0x0F) // NXDOMAIN
            assertEquals(0, u16(dns, 6))
            assertEquals(1, dohCalls.get())
            assertTrue(forwarded.isEmpty())
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `safe search preserves zero TTL and does not cache it`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val cnameTarget = qname("forcesafe", "l", "google", "com")
            val cnameRr = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 5, 0, 1,
                0, 0, 0, 0,
                0, cnameTarget.size.toByte()
            ) + cnameTarget
            val aRr = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 0, 0,
                0, 4,
                1, 2, 3, 4
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 2, 0, 0, 0, 0
            ) + question + cnameRr + aRr
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            repeat(2) {
                clientSocket.getOutputStream().write(
                    queryPacket(listOf("www", "google", "com"), txid = 0xBBBB, srcPort = 5020, qtype = 1)
                )
                clientSocket.getOutputStream().flush()
                val resp = readDnsResponse()
                val dns = resp.copyOfRange(28, resp.size)
                val questionLen = qname("www", "google", "com").size + 4
                assertEquals(0L, u32(dns, 12 + questionLen + 6)) // zero TTL preserved
                assertEquals(1, u16(dns, 6))
            }
            assertEquals(2, dohCalls.get()) // zero TTL is not cached
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `truncated VIP answer returns SERVFAIL`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val truncatedAnswer = byteArrayOf(
                0xC0.toByte(), 0x0C, 0, 1, 0, 1,
                0, 0, 0, 60,
                0, 4, 1, 2 // rdLen says 4, only 2 bytes present
            )
            val dnsResp = byteArrayOf(
                q[0], q[1], 0x81.toByte(), 0x80.toByte(),
                0, 1, 0, 1, 0, 0, 0, 0
            ) + question + truncatedAnswer
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(
                queryPacket(listOf("www", "google", "com"), txid = 0xCCCC, srcPort = 5021, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(2, dns[3].toInt() and 0x0F) // SERVFAIL, not empty NOERROR
            assertEquals(0, u16(dns, 6))
            assertEquals(2, dohCalls.get())
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `DoH timeout falls back to fallback endpoint then returns SERVFAIL when all fail`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } answers {
            requestedUrls.add(reqSlot.captured.url.toString())
            mockCall
        }
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            throw SocketTimeoutException("timeout")
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig(
                virtualIpv4 = "10.0.0.2",
                virtualIpv6 = "fd00:1:fd00:1:fd00:1:fd00:1",
                dohEndpoint = "https://dns.nextdns.io/test",
                fallbackDohEndpoint = "https://dns.adguard-dns.com/dns-query"
            ),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { false }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(
                queryPacket(listOf("example", "com"), txid = 0xDDDD, srcPort = 5022, qtype = 1)
            )
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(2, dns[3].toInt() and 0x0F) // SERVFAIL returned instead of silent drop
            assertEquals(4, dohCalls.get()) // 2 primary attempts + 2 fallback attempts
            assertEquals(
                listOf(
                    "https://dns.nextdns.io/test",
                    "https://dns.nextdns.io/test",
                    "https://dns.adguard-dns.com/dns-query",
                    "https://dns.adguard-dns.com/dns-query"
                ),
                requestedUrls
            )
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `safe search rechecks blocklist mid-flight and returns NXDOMAIN`() = runBlocking {
        val blocked = java.util.concurrent.atomic.AtomicBoolean(false)
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            blocked.set(true)
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val answer = byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 1, 2, 3, 4)
            val dnsResp = byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + answer
            Response.Builder().request(reqSlot.captured).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull())).build()
        }
        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { blocked.get() },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )
        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(queryPacket(listOf("www", "google", "com"), txid = 0xE101, srcPort = 5023, qtype = 1))
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse()
            val dns = resp.copyOfRange(28, resp.size)
            assertEquals(3, dns[3].toInt() and 0x0F) // NXDOMAIN
            assertEquals(0, u16(dns, 6))
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `unterminated CNAME in readDnsName fails decoding with SERVFAIL and CNAME TTL caps synthesized TTL`() = runBlocking {
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        var mode = "malformed_cname"
        every { okHttpClient.newCall(capture(reqSlot)) } returns mockCall
        every { mockCall.execute() } answers {
            dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val body = if (mode == "malformed_cname") {
                // CNAME rdata with label length 4 followed immediately by EOF (missing terminator)
                val badTarget = byteArrayOf(4, 't'.code.toByte(), 'e'.code.toByte(), 's'.code.toByte(), 't'.code.toByte())
                val badCname = byteArrayOf(0xC0.toByte(), 0x0C, 0, 5, 0, 1, 0, 0, 0, 60, 0, badTarget.size.toByte()) + badTarget
                byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + badCname
            } else if (dohCalls.get() == 2) {
                // Hop 1: CNAME TTL=15s -> forcesafe.example.com
                val target = qname("forcesafe", "example", "com")
                val cnameRr = byteArrayOf(0xC0.toByte(), 0x0C, 0, 5, 0, 1, 0, 0, 0, 15, 0, target.size.toByte()) + target
                byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + cnameRr
            } else {
                // Hop 2: Address TTL=120s
                val aRr = byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 120, 0, 4, 8, 8, 8, 8)
                byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + aRr
            }
            Response.Builder().request(reqSlot.captured).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("application/dns-message".toMediaTypeOrNull())).build()
        }
        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig("10.0.0.2", "fd00:1:fd00:1:fd00:1:fd00:1", "https://dns.nextdns.io/test"),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { true }
        )
        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(queryPacket(listOf("www", "google", "com"), txid = 0xE201, srcPort = 5024, qtype = 1))
            clientSocket.getOutputStream().flush()
            val badResp = readDnsResponse()
            val badDns = badResp.copyOfRange(28, badResp.size)
            assertEquals(2, badDns[3].toInt() and 0x0F) // SERVFAIL on truncated CNAME

            mode = "cname_ttl"
            clientSocket.getOutputStream().write(queryPacket(listOf("www", "bing", "com"), txid = 0xE202, srcPort = 5025, qtype = 1))
            clientSocket.getOutputStream().flush()
            val ttlResp = readDnsResponse()
            val ttlDns = ttlResp.copyOfRange(28, ttlResp.size)
            val qLen = qname("www", "bing", "com").size + 4
            assertEquals(15L, u32(ttlDns, 12 + qLen + 6)) // capped at CNAME TTL=15s (< 60s and < 120s)
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `mismatched question and SERVFAIL continue to fallback while NXDOMAIN stays terminal`() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val okHttpClient = mockk<OkHttpClient>(relaxed = true)
        val reqSlot = io.mockk.slot<Request>()
        val mockCall = mockk<okhttp3.Call>()
        every { okHttpClient.newCall(capture(reqSlot)) } answers {
            requestedUrls.add(reqSlot.captured.url.toString())
            mockCall
        }
        var scenario = "mismatch_and_servfail"
        every { mockCall.execute() } answers {
            val idx = dohCalls.incrementAndGet()
            val buf = Buffer()
            reqSlot.captured.body!!.writeTo(buf)
            val q = buf.readByteArray()
            val question = q.copyOfRange(12, q.size)
            val dnsResp = when {
                scenario == "mismatch_and_servfail" && idx == 1 -> {
                    // Primary returns wrong question (evil.com) -> invalid reply, fall back immediately
                    val wrongQ = qname("evil", "com") + byteArrayOf(0, 1, 0, 1)
                    val ans = byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 6, 6, 6, 6)
                    byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + wrongQ + ans
                }
                scenario == "mismatch_and_servfail" && idx == 2 -> {
                    // Fallback returns valid answer
                    val ans = byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 9, 9, 9, 9)
                    byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + ans
                }
                scenario == "servfail_fallback" && idx in 3..4 -> {
                    // Primary returns SERVFAIL -> retried once then fallback runs
                    byteArrayOf(q[0], q[1], 0x81.toByte(), 0x82.toByte(), 0, 1, 0, 0, 0, 0, 0, 0) + question
                }
                scenario == "servfail_fallback" && idx == 5 -> {
                    val ans = byteArrayOf(0xC0.toByte(), 0x0C, 0, 1, 0, 1, 0, 0, 0, 60, 0, 4, 7, 7, 7, 7)
                    byteArrayOf(q[0], q[1], 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0) + question + ans
                }
                else -> {
                    // NXDOMAIN must be terminal (no retry/fallback)
                    byteArrayOf(q[0], q[1], 0x81.toByte(), 0x83.toByte(), 0, 1, 0, 0, 0, 0, 0, 0) + question
                }
            }
            Response.Builder()
                .request(reqSlot.captured)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(dnsResp.toResponseBody("application/dns-message".toMediaTypeOrNull()))
                .build()
        }

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig(
                virtualIpv4 = "10.0.0.2",
                virtualIpv6 = "fd00:1:fd00:1:fd00:1:fd00:1",
                dohEndpoint = "https://dns.nextdns.io/test",
                fallbackDohEndpoint = "https://dns.adguard-dns.com/dns-query"
            ),
            okHttpClient = okHttpClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { false }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            // 1. Mismatched question falls back to AdGuard
            clientSocket.getOutputStream().write(queryPacket(listOf("one", "example"), txid = 0xA101, srcPort = 5030, qtype = 1))
            clientSocket.getOutputStream().flush()
            val r1 = readDnsResponse().let { it.copyOfRange(28, it.size) }
            assertEquals(0, r1[3].toInt() and 0x0F)
            assertEquals(1, u16(r1, 6))

            // 2. SERVFAIL falls back to AdGuard
            scenario = "servfail_fallback"
            clientSocket.getOutputStream().write(queryPacket(listOf("two", "example"), txid = 0xA102, srcPort = 5031, qtype = 1))
            clientSocket.getOutputStream().flush()
            val r2 = readDnsResponse().let { it.copyOfRange(28, it.size) }
            assertEquals(0, r2[3].toInt() and 0x0F)
            assertEquals(1, u16(r2, 6))

            // 3. NXDOMAIN is terminal (only 1 call, no fallback)
            scenario = "nxdomain"
            val callsBeforeNx = dohCalls.get()
            clientSocket.getOutputStream().write(queryPacket(listOf("three", "example"), txid = 0xA103, srcPort = 5032, qtype = 1))
            clientSocket.getOutputStream().flush()
            val r3 = readDnsResponse().let { it.copyOfRange(28, it.size) }
            assertEquals(3, r3[3].toInt() and 0x0F)
            assertEquals(1, dohCalls.get() - callsBeforeNx)
        } finally {
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }

    @Test
    fun `NetworkModule OkHttpClient rejects HTTPS-to-HTTP 307 redirect without sending DNS body over HTTP`() = runBlocking {
        val httpTargetHits = AtomicInteger(0)
        val httpServer = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val httpAcceptThread = kotlin.concurrent.thread {
            while (!httpServer.isClosed) {
                try {
                    val s = httpServer.accept()
                    httpTargetHits.incrementAndGet()
                    s.close()
                } catch (_: Exception) {
                    break
                }
            }
        }

        val httpsServer = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val httpsAcceptThread = kotlin.concurrent.thread {
            while (!httpsServer.isClosed) {
                try {
                    val s = httpsServer.accept()
                    val reader = s.getInputStream().bufferedReader()
                    var contentLength = 0
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Content-Length:", ignoreCase = true)) {
                            contentLength = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                    }
                    repeat(contentLength) { reader.read() }
                    val resp = "HTTP/1.1 307 Temporary Redirect\r\n" +
                        "Location: http://127.0.0.1:${httpServer.localPort}/dns-query\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                    s.getOutputStream().write(resp.toByteArray())
                    s.getOutputStream().flush()
                    s.close()
                } catch (_: Exception) {
                    break
                }
            }
        }

        val baseClient = com.focuslock.di.NetworkModule.provideOkHttpClient(
            androidx.test.core.app.ApplicationProvider.getApplicationContext()
        )
        // Minimal SSL pass-through wrapper on test loopback socket so OkHttp exercises real RetryAndFollowUpInterceptor
        val passthroughSslFactory = object : javax.net.ssl.SSLSocketFactory() {
            override fun getDefaultCipherSuites() = arrayOf("TLS_AES_128_GCM_SHA256")
            override fun getSupportedCipherSuites() = defaultCipherSuites
            private fun wrap(plain: Socket): javax.net.ssl.SSLSocket {
                val session = mockk<javax.net.ssl.SSLSession>(relaxed = true)
                every { session.cipherSuite } returns "TLS_AES_128_GCM_SHA256"
                every { session.protocol } returns "TLSv1.3"
                every { session.isValid } returns true
                return object : javax.net.ssl.SSLSocket() {
                    override fun getInputStream() = plain.getInputStream()
                    override fun getOutputStream() = plain.getOutputStream()
                    override fun close() = plain.close()
                    override fun getSession() = session
                    override fun getSupportedCipherSuites() = defaultCipherSuites
                    override fun getEnabledCipherSuites() = defaultCipherSuites
                    override fun setEnabledCipherSuites(suites: Array<out String>?) {}
                    override fun getSupportedProtocols() = arrayOf("TLSv1.3")
                    override fun getEnabledProtocols() = arrayOf("TLSv1.3")
                    override fun setEnabledProtocols(protocols: Array<out String>?) {}
                    override fun addHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
                    override fun removeHandshakeCompletedListener(listener: javax.net.ssl.HandshakeCompletedListener?) {}
                    override fun startHandshake() {}
                    override fun setUseClientMode(mode: Boolean) {}
                    override fun getUseClientMode() = true
                    override fun setNeedClientAuth(need: Boolean) {}
                    override fun getNeedClientAuth() = false
                    override fun setWantClientAuth(want: Boolean) {}
                    override fun getWantClientAuth() = false
                    override fun setEnableSessionCreation(flag: Boolean) {}
                    override fun getEnableSessionCreation() = true
                }
            }
            override fun createSocket(s: Socket, host: String?, port: Int, autoClose: Boolean) = wrap(s)
            override fun createSocket(host: String?, port: Int) = wrap(Socket(host, port))
            override fun createSocket(host: String?, port: Int, localHost: java.net.InetAddress?, localPort: Int) = wrap(Socket(host, port, localHost, localPort))
            override fun createSocket(host: java.net.InetAddress?, port: Int) = wrap(Socket(host, port))
            override fun createSocket(address: java.net.InetAddress?, port: Int, localAddress: java.net.InetAddress?, localPort: Int) = wrap(Socket(address, port, localAddress, localPort))
        }
        val trustAll = object : javax.net.ssl.X509TrustManager {
            override fun checkClientTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out java.security.cert.X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<java.security.cert.X509Certificate> = emptyArray()
        }
        val testClient = baseClient.newBuilder()
            .sslSocketFactory(passthroughSslFactory, trustAll)
            .hostnameVerifier { _, _ -> true }
            .build()

        val loop = VpnPacketLoop(
            vpnInterface = pfdServer,
            dnsConfig = DnsConfig(
                virtualIpv4 = "10.0.0.2",
                virtualIpv6 = "fd00:1:fd00:1:fd00:1:fd00:1",
                dohEndpoint = "https://127.0.0.1:${httpsServer.localPort}/dns-query",
                fallbackDohEndpoint = ""
            ),
            okHttpClient = testClient,
            isDomainBlocked = { false },
            injectedInputStream = serverConn.getInputStream(),
            injectedOutputStream = serverConn.getOutputStream(),
            isSafeSearchActive = { false }
        )

        val job = launch(Dispatchers.IO) { loop.runLoop() }
        try {
            clientSocket.getOutputStream().write(queryPacket(listOf("redirect", "example"), txid = 0xF00D, srcPort = 5040, qtype = 1))
            clientSocket.getOutputStream().flush()
            val resp = readDnsResponse().let { it.copyOfRange(28, it.size) }
            assertEquals(2, resp[3].toInt() and 0x0F) // SERVFAIL because 307 to HTTP was rejected
            assertEquals("No HTTP request carrying DNS body may be sent", 0, httpTargetHits.get())
        } finally {
            runCatching { httpsServer.close() }
            runCatching { httpServer.close() }
            runCatching { httpsAcceptThread.join(1000) }
            runCatching { httpAcceptThread.join(1000) }
            clientSocket.close()
            pfdClient.close()
            pfdServer.close()
            job.cancelAndJoin()
        }
    }
}
