package com.focuslock.service.vpn

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream

class DnsWireCodecTest {

    private fun buildCnamePacket(cnameRdata: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        // Header: id=1, flags=0x8180 (NOERROR), qd=1, an=1, ns=0, ar=0
        out.write(byteArrayOf(0, 1, 0x81.toByte(), 0x80.toByte(), 0, 1, 0, 1, 0, 0, 0, 0))
        // Question: a.com A IN
        out.write(byteArrayOf(1, 'a'.code.toByte(), 3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(), 0, 0, 1, 0, 1))
        // Answer: ptr to 0x0C, type=CNAME(5), class=IN(1), ttl=60, rdlen, rdata
        out.write(byteArrayOf(0xC0.toByte(), 0x0C, 0, 5, 0, 1, 0, 0, 0, 60))
        out.write((cnameRdata.size shr 8) and 0xFF)
        out.write(cnameRdata.size and 0xFF)
        out.write(cnameRdata)
        return out.toByteArray()
    }

    @Test
    fun `extractTerminalAndCname resolves compressed CNAME consuming exact RDLENGTH`() {
        val packet = buildCnamePacket(byteArrayOf(1, 'b'.code.toByte(), 0xC0.toByte(), 0x0E))
        val parsed = DnsWireCodec.extractTerminalAndCname(packet, 1)
        assertEquals(0, parsed.rcode)
        assertEquals("b.com", parsed.cnameTarget)
    }

    @Test
    fun `extractTerminalAndCname returns SERVFAIL on empty, truncated, or trailing CNAME RDATA`() {
        val empty = buildCnamePacket(byteArrayOf())
        val truncatedPtr = buildCnamePacket(byteArrayOf(0xC0.toByte()))
        val trailingGarbage = buildCnamePacket(byteArrayOf(0xC0.toByte(), 0x0C, 0x00))

        assertEquals(DnsWireCodec.RCODE_SERVFAIL, DnsWireCodec.extractTerminalAndCname(empty, 1).rcode)
        assertEquals(DnsWireCodec.RCODE_SERVFAIL, DnsWireCodec.extractTerminalAndCname(truncatedPtr, 1).rcode)
        assertEquals(DnsWireCodec.RCODE_SERVFAIL, DnsWireCodec.extractTerminalAndCname(trailingGarbage, 1).rcode)
    }
}
