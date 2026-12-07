package com.focuslock.service.vpn

import android.net.VpnService
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.lang.reflect.Method

class BootstrapDnsTest {

    private lateinit var vpnService: VpnService
    private lateinit var bootstrapDns: BootstrapDns
    private lateinit var buildDnsQueryMethod: Method
    private lateinit var parseDnsResponseMethod: Method

    @Before
    fun setup() {
        vpnService = mockk<VpnService>(relaxed = true)
        bootstrapDns = BootstrapDns(vpnService, listOf("8.8.8.8"))

        buildDnsQueryMethod = BootstrapDns::class.java.getDeclaredMethod("buildDnsQuery", String::class.java)
        buildDnsQueryMethod.isAccessible = true

        parseDnsResponseMethod = BootstrapDns::class.java.getDeclaredMethod("parseDnsResponse", ByteArray::class.java, Int::class.java)
        parseDnsResponseMethod.isAccessible = true
    }

    @Test
    fun `buildDnsQuery generates correct DNS request for google_com`() {
        val query = buildDnsQueryMethod.invoke(bootstrapDns, "google.com") as ByteArray
        
        assertEquals(0x01.toByte(), query[2])
        assertEquals(0x00.toByte(), query[3])
        assertEquals(0x00.toByte(), query[4])
        assertEquals(0x01.toByte(), query[5])
        
        var offset = 12
        assertEquals(6.toByte(), query[offset++])
        assertEquals('g'.code.toByte(), query[offset++])
        assertEquals('o'.code.toByte(), query[offset++])
        assertEquals('o'.code.toByte(), query[offset++])
        assertEquals('g'.code.toByte(), query[offset++])
        assertEquals('l'.code.toByte(), query[offset++])
        assertEquals('e'.code.toByte(), query[offset++])
        
        assertEquals(3.toByte(), query[offset++])
        assertEquals('c'.code.toByte(), query[offset++])
        assertEquals('o'.code.toByte(), query[offset++])
        assertEquals('m'.code.toByte(), query[offset++])
        
        assertEquals(0x00.toByte(), query[offset++])
        assertEquals(0x00.toByte(), query[offset++])
        assertEquals(0x01.toByte(), query[offset++])
        assertEquals(0x00.toByte(), query[offset++])
        assertEquals(0x01.toByte(), query[offset++])
    }

    @Test
    fun `parseDnsResponse correctly extracts IPv4 address`() {
        val responseHex = "abcd8180000100010000000006676f6f676c6503636f6d0000010001c00c000100010000012c00048efa002e"
        val responseBytes = responseHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        @Suppress("UNCHECKED_CAST")
        val ips = parseDnsResponseMethod.invoke(bootstrapDns, responseBytes, responseBytes.size) as List<InetAddress>
        
        assertEquals(1, ips.size)
        assertEquals("142.250.0.46", ips[0].hostAddress)
    }
    
    @Test
    fun `parseDnsResponse handles empty answer count gracefully`() {
        val responseHex = "abcd8180000100000000000006676f6f676c6503636f6d0000010001"
        val responseBytes = responseHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

        @Suppress("UNCHECKED_CAST")
        val ips = parseDnsResponseMethod.invoke(bootstrapDns, responseBytes, responseBytes.size) as List<InetAddress>
        
        assertTrue(ips.isEmpty())
    }

    @Test
    fun `parseDnsResponse rejects DNS packets with QR=0`() {
        val queryWithAnswerBitCleared = "abcd0100000100010000000006676f6f676c6503636f6d0000010001c00c000100010000012c00048efa002e"
        val bytes = queryWithAnswerBitCleared.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        @Suppress("UNCHECKED_CAST")
        val ips = parseDnsResponseMethod.invoke(bootstrapDns, bytes, bytes.size) as List<InetAddress>
        assertTrue(ips.isEmpty())
    }

    @Test
    fun `lookup ignores blank fallback servers and throws UnknownHostException without protecting socket`() {
        val dns = BootstrapDns(vpnService, listOf("", "   "))
        try {
            dns.lookup("nonexistent.invalid")
            org.junit.Assert.fail("Expected UnknownHostException for nonexistent.invalid")
        } catch (_: java.net.UnknownHostException) {
            // Expected when fallback list is blank and vpnService suppresses Dns.SYSTEM
        }
        io.mockk.verify(exactly = 0) { vpnService.protect(any<java.net.DatagramSocket>()) }
    }

    @Test
    fun `parseAddressList accepts numeric IPv4 and IPv6 and ignores empty, hostname, and invalid tokens`() {
        val parseAddressListMethod = BootstrapDns::class.java.getDeclaredMethod("parseAddressList", String::class.java)
        parseAddressListMethod.isAccessible = true

        @Suppress("UNCHECKED_CAST")
        val emptyResult = parseAddressListMethod.invoke(
            bootstrapDns,
            " , , dns.nextdns.io, 999.1.1.1, \u0661.\u0662.\u0663.\u0664, :::, +1::2 "
        ) as List<InetAddress>
        assertTrue(emptyResult.isEmpty())

        @Suppress("UNCHECKED_CAST")
        val mixedResult = parseAddressListMethod.invoke(
            bootstrapDns,
            " , 45.90.28.0, bad.hostname.invalid, 2a07:a8c0::, ::ffff:192.0.2.1, "
        ) as List<InetAddress>
        assertEquals(3, mixedResult.size)
        assertEquals("45.90.28.0", mixedResult[0].hostAddress)
        assertEquals("2a07:a8c0:0:0:0:0:0:0", mixedResult[1].hostAddress)
        assertEquals("192.0.2.1", mixedResult[2].hostAddress)
    }
}
