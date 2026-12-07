package com.focuslock.service.vpn

import java.nio.ByteBuffer

internal data class DnsUdpFrame(
    val isIpv6: Boolean,
    val ipHeaderLength: Int,
    val udpOffset: Int,
    val dnsOffset: Int,
    val dnsPayloadLength: Int
)

internal data class ParsedVipResponse(
    val terminalRrs: List<Pair<Long, ByteArray>>,
    val cnameTarget: String?,
    val rcode: Int,
    val minCnameTtl: Long? = null
)

/**
 * Stateless IPv4/IPv6 + UDP + DNS wire codec helpers for [VpnPacketLoop].
 */
internal object DnsWireCodec {
    const val DNS_HEADER_LENGTH = 12
    const val MAX_CACHE_TTL_SECONDS = 60L
    const val QTYPE_CNAME = 5
    const val QTYPE_AAAA = 28
    const val RCODE_SERVFAIL = 2

    fun parseDnsUdpFrame(packet: ByteBuffer, length: Int): DnsUdpFrame? {
        if (length < 28) return null
        val start = packet.position()
        val verIhl = packet.get(start).toInt() and 0xFF
        val version = verIhl ushr 4

        val isIpv6: Boolean
        val ipHeaderLength: Int
        when (version) {
            4 -> {
                val ihl = verIhl and 0x0F
                if (ihl < 5) return null
                ipHeaderLength = ihl * 4
                if (length < ipHeaderLength + 8) return null
                if ((packet.get(start + 9).toInt() and 0xFF) != 17) return null
                isIpv6 = false
            }
            6 -> {
                ipHeaderLength = 40
                if (length < ipHeaderLength + 8) return null
                val payloadLen = packet.getShort(start + 4).toInt() and 0xFFFF
                if (ipHeaderLength + payloadLen > length) return null
                if ((packet.get(start + 6).toInt() and 0xFF) != 17) return null
                isIpv6 = true
            }
            else -> return null
        }

        val udpOffset = start + ipHeaderLength
        val destPort = ((packet.get(udpOffset + 2).toInt() and 0xFF) shl 8) or
            (packet.get(udpOffset + 3).toInt() and 0xFF)
        if (destPort != 53) return null

        val dnsOffset = udpOffset + 8
        val dnsPayloadLength = length - dnsOffset
        if (dnsPayloadLength < DNS_HEADER_LENGTH) return null
        val qdCount = ((packet.get(dnsOffset + 4).toInt() and 0xFF) shl 8) or
            (packet.get(dnsOffset + 5).toInt() and 0xFF)
        if (qdCount != 1) return null

        return DnsUdpFrame(isIpv6, ipHeaderLength, udpOffset, dnsOffset, dnsPayloadLength)
    }

    fun buildSimpleDnsQuery(hostname: String, qtype: Int): ByteArray {
        val labels = hostname.trimEnd('.').split('.').filter { it.isNotBlank() }
        val qnameLen = labels.sumOf { it.length + 1 } + 1
        val out = ByteArray(DNS_HEADER_LENGTH + qnameLen + 4)
        out[2] = 0x01 // RD=1
        out[5] = 0x01 // QDCOUNT=1
        var pos = DNS_HEADER_LENGTH
        for (label in labels) {
            out[pos++] = label.length.toByte()
            for (ch in label) out[pos++] = ch.code.toByte()
        }
        out[pos++] = 0x00
        out[pos++] = (qtype shr 8).toByte()
        out[pos++] = qtype.toByte()
        out[pos++] = 0x00
        out[pos] = 0x01
        return out
    }

    fun findQuestionEnd(dns: ByteArray, offset: Int, length: Int): Int? {
        if (length < DNS_HEADER_LENGTH + 5) return null
        val end = minOf(dns.size, offset + length)
        val afterName = skipDnsName(dns, offset + DNS_HEADER_LENGTH, end) ?: return null
        return if (afterName + 4 <= end) afterName + 4 else null
    }

    fun buildEmptyDnsReply(
        packetBytes: ByteArray,
        dnsOffset: Int,
        dnsPayloadLength: Int,
        rcode: Int
    ): ByteArray? {
        val questionEnd = findQuestionEnd(packetBytes, dnsOffset, dnsPayloadLength) ?: return null
        val questionBytes = packetBytes.copyOfRange(dnsOffset + DNS_HEADER_LENGTH, questionEnd)
        val out = ByteArray(DNS_HEADER_LENGTH + questionBytes.size)
        out[0] = packetBytes[dnsOffset]
        out[1] = packetBytes[dnsOffset + 1]
        out[2] = (packetBytes[dnsOffset + 2].toInt() or 0x80).toByte()
        out[3] = (0x80 or (rcode and 0x0F)).toByte()
        out[5] = 0x01 // QDCOUNT = 1
        System.arraycopy(questionBytes, 0, out, DNS_HEADER_LENGTH, questionBytes.size)
        return out
    }

    fun buildSafeSearchAnswer(
        packetBytes: ByteArray,
        dnsOffset: Int,
        dnsPayloadLength: Int,
        qtype: Int,
        records: List<Pair<Long, ByteArray>>,
        maxTtl: Long = MAX_CACHE_TTL_SECONDS
    ): ByteArray? {
        val questionEnd = findQuestionEnd(packetBytes, dnsOffset, dnsPayloadLength) ?: return null
        val questionBytes = packetBytes.copyOfRange(dnsOffset + DNS_HEADER_LENGTH, questionEnd)
        val answersSize = records.sumOf { 12 + it.second.size }
        val out = ByteArray(DNS_HEADER_LENGTH + questionBytes.size + answersSize)
        out[0] = packetBytes[dnsOffset]
        out[1] = packetBytes[dnsOffset + 1]
        out[2] = (packetBytes[dnsOffset + 2].toInt() or 0x80).toByte()
        out[3] = 0x80.toByte()
        out[5] = 0x01 // QDCOUNT = 1
        out[6] = (records.size shr 8).toByte()
        out[7] = records.size.toByte()
        System.arraycopy(questionBytes, 0, out, DNS_HEADER_LENGTH, questionBytes.size)

        var pos = DNS_HEADER_LENGTH + questionBytes.size
        for ((ttl, rdata) in records) {
            val cappedTtl = if (ttl <= 0L || maxTtl <= 0L) 0L else ttl.coerceAtMost(maxTtl)
            out[pos++] = 0xC0.toByte()
            out[pos++] = 0x0C
            out[pos++] = (qtype shr 8).toByte()
            out[pos++] = qtype.toByte()
            out[pos++] = 0x00
            out[pos++] = 0x01
            out[pos++] = ((cappedTtl shr 24) and 0xFF).toByte()
            out[pos++] = ((cappedTtl shr 16) and 0xFF).toByte()
            out[pos++] = ((cappedTtl shr 8) and 0xFF).toByte()
            out[pos++] = (cappedTtl and 0xFF).toByte()
            out[pos++] = (rdata.size shr 8).toByte()
            out[pos++] = rdata.size.toByte()
            System.arraycopy(rdata, 0, out, pos, rdata.size)
            pos += rdata.size
        }
        return out
    }

    fun extractTerminalAndCname(dns: ByteArray, expectedQtype: Int): ParsedVipResponse {
        if (dns.size < DNS_HEADER_LENGTH) return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
        val rcode = dns[3].toInt() and 0x0F
        val qdCount = ((dns[4].toInt() and 0xFF) shl 8) or (dns[5].toInt() and 0xFF)
        val anCount = ((dns[6].toInt() and 0xFF) shl 8) or (dns[7].toInt() and 0xFF)
        var pos = DNS_HEADER_LENGTH
        for (i in 0 until qdCount) {
            pos = skipDnsName(dns, pos, dns.size) ?: return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
            if (pos + 4 > dns.size) return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
            pos += 4
        }
        val rrs = mutableListOf<Pair<Long, ByteArray>>()
        var cnameTarget: String? = null
        var minCnameTtl: Long? = null
        val expectedRdLen = if (expectedQtype == QTYPE_AAAA) 16 else 4
        for (i in 0 until anCount) {
            pos = skipDnsName(dns, pos, dns.size) ?: return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
            if (pos + 10 > dns.size) return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
            val type = ((dns[pos].toInt() and 0xFF) shl 8) or (dns[pos + 1].toInt() and 0xFF)
            val ttl = ((dns[pos + 4].toLong() and 0xFF) shl 24) or
                ((dns[pos + 5].toLong() and 0xFF) shl 16) or
                ((dns[pos + 6].toLong() and 0xFF) shl 8) or
                (dns[pos + 7].toLong() and 0xFF)
            val rdLen = ((dns[pos + 8].toInt() and 0xFF) shl 8) or (dns[pos + 9].toInt() and 0xFF)
            pos += 10
            if (pos + rdLen > dns.size) return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)

            if (type == expectedQtype && rdLen == expectedRdLen) {
                rrs.add(ttl to dns.copyOfRange(pos, pos + rdLen))
            } else if (type == QTYPE_CNAME) {
                if (skipDnsName(dns, pos, pos + rdLen) != pos + rdLen) {
                    return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
                }
                val decoded = readDnsName(dns, pos) ?: return ParsedVipResponse(emptyList(), null, RCODE_SERVFAIL)
                minCnameTtl = minCnameTtl?.let { minOf(it, ttl) } ?: ttl
                if (cnameTarget == null) cnameTarget = decoded
            }
            pos += rdLen
        }
        return ParsedVipResponse(rrs, cnameTarget, rcode, minCnameTtl)
    }

    fun skipDnsName(dns: ByteArray, startPos: Int, end: Int = dns.size): Int? {
        var pos = startPos
        var jumps = 0
        while (pos < end && jumps++ < 128) {
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) return pos + 1
            if ((len and 0xC0) == 0xC0) return if (pos + 2 <= end) pos + 2 else null
            if ((len and 0xC0) != 0) return null // Reject reserved extended label bits
            val next = pos + 1 + len
            if (next > end) return null
            pos = next
        }
        return null
    }

    fun readDnsName(dns: ByteArray, startPos: Int): String? {
        var pos = startPos
        val sb = StringBuilder()
        var jumps = 0
        while (pos < dns.size && jumps < 128) {
            val len = dns[pos].toInt() and 0xFF
            if (len == 0) return sb.toString().ifBlank { null }
            if ((len and 0xC0) == 0xC0) {
                if (pos + 1 >= dns.size) return null
                val target = ((len and 0x3F) shl 8) or (dns[pos + 1].toInt() and 0xFF)
                if (target >= dns.size || target == pos) return null
                pos = target
                jumps++
                continue
            }
            if ((len and 0xC0) != 0) return null
            pos++
            if (pos + len > dns.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            for (i in 0 until len) sb.append((dns[pos + i].toInt() and 0xFF).toChar())
            pos += len
            jumps++
        }
        return null
    }

    fun finalizeTunPacket(
        response: ByteArray,
        responseLength: Int,
        ipHeaderLength: Int,
        udpOffset: Int,
        isIpv6: Boolean
    ) {
        if (isIpv6) {
            val payloadLength = responseLength - 40
            response[4] = (payloadLength shr 8).toByte()
            response[5] = payloadLength.toByte()
        } else {
            response[2] = (responseLength shr 8).toByte()
            response[3] = responseLength.toByte()
        }

        val udpLength = responseLength - ipHeaderLength
        response[udpOffset + 4] = (udpLength shr 8).toByte()
        response[udpOffset + 5] = udpLength.toByte()

        swapIpAddresses(response, isIpv6)
        swapUdpPorts(response, udpOffset)

        if (!isIpv6) {
            response[10] = 0
            response[11] = 0
            val ipChecksumInv = calculateChecksum(response, 0, ipHeaderLength, 0).inv() and 0xFFFF
            response[10] = (ipChecksumInv shr 8).toByte()
            response[11] = ipChecksumInv.toByte()
        }

        val udpChecksum = computeUdpChecksum(response, udpOffset, isIpv6)
        response[udpOffset + 6] = (udpChecksum shr 8).toByte()
        response[udpOffset + 7] = udpChecksum.toByte()
    }

    private fun swapIpAddresses(buf: ByteArray, isIpv6: Boolean) {
        if (isIpv6) {
            for (i in 0..15) {
                val tmp = buf[8 + i]
                buf[8 + i] = buf[24 + i]
                buf[24 + i] = tmp
            }
        } else {
            for (i in 0..3) {
                val tmp = buf[12 + i]
                buf[12 + i] = buf[16 + i]
                buf[16 + i] = tmp
            }
        }
    }

    private fun swapUdpPorts(buf: ByteArray, udpOffset: Int) {
        for (i in 0..1) {
            val tmp = buf[udpOffset + i]
            buf[udpOffset + i] = buf[udpOffset + 2 + i]
            buf[udpOffset + 2 + i] = tmp
        }
    }

    private fun calculateChecksum(data: ByteArray, offset: Int, length: Int, initialSum: Int): Int {
        var sum = initialSum
        var i = offset
        val end = offset + length
        while (i < end - 1) {
            sum += ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF)
            i += 2
        }
        if (i < end) sum += (data[i].toInt() and 0xFF) shl 8
        while ((sum shr 16) > 0) sum = (sum and 0xFFFF) + (sum shr 16)
        return sum
    }

    private fun computeUdpChecksum(responseArray: ByteArray, udpOffset: Int, isIpv6: Boolean): Int {
        responseArray[udpOffset + 6] = 0
        responseArray[udpOffset + 7] = 0
        val udpLength = ((responseArray[udpOffset + 4].toInt() and 0xFF) shl 8) or
            (responseArray[udpOffset + 5].toInt() and 0xFF)
        var sum = if (isIpv6) calculateChecksum(responseArray, 8, 32, 0) else calculateChecksum(responseArray, 12, 8, 0)
        sum += 17 + udpLength
        sum = calculateChecksum(responseArray, udpOffset, udpLength, sum)
        val checksum = sum.inv() and 0xFFFF
        return if (checksum == 0) 0xFFFF else checksum
    }
}
