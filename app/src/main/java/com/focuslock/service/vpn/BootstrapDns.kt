package com.focuslock.service.vpn

import android.net.VpnService
import okhttp3.Dns
import timber.log.Timber
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

class BootstrapDns(
    private val vpnService: VpnService? = null,
    private val fallbackServers: List<String> = com.focuslock.BuildConfig.BOOTSTRAP_FALLBACK_SERVERS
        .split(",")
        .map { it.trim() }
        .filter { it.isNotBlank() }
) : Dns {
    private val cache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()
    private val TTL_MS = 5 * 60 * 1000L
    private val nextDnsHostname = try { java.net.URI(com.focuslock.BuildConfig.NEXTDNS_BASE_URL).host } catch (e: Exception) { null }
    private val fallbackDnsHostname = try { java.net.URI(com.focuslock.BuildConfig.FALLBACK_DNS_ENDPOINT).host } catch (e: Exception) { null }

    override fun lookup(hostname: String): List<InetAddress> {
        // Fast-path known DoH endpoints to avoid UDP bootstrap loop
        if (nextDnsHostname != null && (hostname == nextDnsHostname || hostname.endsWith(".$nextDnsHostname"))) {
            val fastPath = parseAddressList(com.focuslock.BuildConfig.NEXTDNS_FASTPATH_IPS)
            if (fastPath.isNotEmpty()) return fastPath
        }
        if (fallbackDnsHostname != null && (hostname == fallbackDnsHostname || hostname.endsWith(".$fallbackDnsHostname"))) {
            val fastPath = parseAddressList(com.focuslock.BuildConfig.ADGUARD_FASTPATH_IPS)
            if (fastPath.isNotEmpty()) return fastPath
        }

        val cached = cache[hostname]
        if (cached != null && System.currentTimeMillis() < cached.second) {
            return cached.first
        }

        for (rawServer in fallbackServers) {
            val server = rawServer.trim()
            if (server.isBlank()) continue
            try {
                val ipList = resolveRawUdp(hostname, server)
                if (ipList.isNotEmpty()) {
                    cache[hostname] = Pair(ipList, System.currentTimeMillis() + TTL_MS)
                    return ipList
                }
            } catch (e: Exception) {
                Timber.tag("BootstrapDns").w(e, "Failed to resolve $hostname via $server")
            }
        }
        
        // Only fall back to system DNS when no VPN is active (otherwise Dns.SYSTEM routes into our own TUN)
        if (vpnService == null) {
            try {
                val systemResult = Dns.SYSTEM.lookup(hostname)
                if (systemResult.isNotEmpty()) {
                    return systemResult
                }
            } catch (e: Exception) {
                Timber.tag("BootstrapDns").w(e, "System DNS fallback failed for $hostname")
            }
        }

        throw UnknownHostException("Failed to resolve $hostname using bootstrap servers and system fallback")
    }

    private fun parseAddressList(rawCsv: String): List<InetAddress> =
        rawCsv.split(",").mapNotNull { parseNumericIp(it.trim()) }

    // ponytail: manual IPv4/IPv6 byte parser instead of android.net.InetAddresses (API 29+) to support minSdk 26 without DNS lookups
    private fun parseNumericIp(token: String): InetAddress? {
        if (token.isEmpty()) return null
        if (':' !in token) return parseIpv4Bytes(token)?.let { InetAddress.getByAddress(it) }
        return parseIpv6Bytes(token)?.let { InetAddress.getByAddress(it) }
    }

    private fun parseIpv4Bytes(token: String): ByteArray? {
        val parts = token.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (i in 0..3) {
            val part = parts[i]
            if (part.isEmpty() || part.length > 3 || !part.all { it in '0'..'9' }) return null
            val value = part.toIntOrNull() ?: return null
            if (value !in 0..255) return null
            bytes[i] = value.toByte()
        }
        return bytes
    }

    private fun parseIpv6Bytes(token: String): ByteArray? {
        val halves = token.split("::")
        if (halves.size > 2) return null
        val hasCompression = halves.size == 2
        val left = if (halves[0].isEmpty()) emptyList() else halves[0].split(':')
        val right = if (hasCompression && halves[1].isNotEmpty()) halves[1].split(':') else emptyList()
        if (hasCompression && halves[1].isEmpty() && token.endsWith("::") && token != "::" && halves[0].isEmpty()) return null

        val lastGroup = if (hasCompression) right.lastOrNull() ?: left.lastOrNull() else left.lastOrNull()
        val tailIpv4 = if (lastGroup != null && '.' in lastGroup) {
            parseIpv4Bytes(lastGroup) ?: return null
        } else {
            null
        }

        val leftHexCount = if (!hasCompression && tailIpv4 != null) left.size - 1 else left.size
        val rightHexCount = if (hasCompression && tailIpv4 != null && right.isNotEmpty()) right.size - 1 else right.size
        if (hasCompression && tailIpv4 != null && right.isEmpty()) return null

        val totalHextets = leftHexCount + rightHexCount + if (tailIpv4 != null) 2 else 0
        if (hasCompression && totalHextets >= 8) return null
        if (!hasCompression && totalHextets != 8) return null

        val bytes = ByteArray(16)
        var out = 0
        for (i in 0 until leftHexCount) {
            val v = parseHextet(left[i]) ?: return null
            bytes[out++] = (v shr 8).toByte()
            bytes[out++] = v.toByte()
        }
        if (hasCompression) {
            out += (8 - totalHextets) * 2
        }
        for (i in 0 until rightHexCount) {
            val v = parseHextet(right[i]) ?: return null
            bytes[out++] = (v shr 8).toByte()
            bytes[out++] = v.toByte()
        }
        if (tailIpv4 != null) {
            tailIpv4.copyInto(bytes, out)
        }
        return bytes
    }

    private fun parseHextet(group: String): Int? {
        if (group.isEmpty() || group.length > 4) return null
        if (!group.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        return group.toInt(16)
    }

    private fun resolveRawUdp(hostname: String, dnsServerIp: String): List<InetAddress> {
        var socket: DatagramSocket? = null
        try {
            socket = DatagramSocket()
            vpnService?.protect(socket)
            socket.soTimeout = 3000

            val serverAddress = InetAddress.getByName(dnsServerIp)
            val requestData = buildDnsQuery(hostname)
            
            val requestPacket = DatagramPacket(requestData, requestData.size, serverAddress, 53)
            socket.send(requestPacket)

            val responseData = ByteArray(512)
            val responsePacket = DatagramPacket(responseData, responseData.size)
            socket.receive(responsePacket)

            if (responsePacket.address != serverAddress || responsePacket.port != 53) {
                throw UnknownHostException("Unexpected DNS responder ${responsePacket.address}:${responsePacket.port}")
            }
            if (responsePacket.length < 12 ||
                responseData[0] != requestData[0] ||
                responseData[1] != requestData[1]
            ) {
                throw UnknownHostException("Mismatched DNS transaction ID from $dnsServerIp")
            }

            return parseDnsResponse(responseData, responsePacket.length)
        } finally {
            socket?.close()
        }
    }

    private fun buildDnsQuery(hostname: String): ByteArray {
        val parts = hostname.split(".")
        val qnameLen = parts.sumOf { it.length + 1 } + 1
        val data = ByteArray(12 + qnameLen + 4)
        
        val txId = Random.nextInt(0, 65535)
        data[0] = (txId shr 8).toByte()
        data[1] = txId.toByte()
        
        data[2] = 0x01.toByte() // Flags: Standard query, recursion desired
        data[3] = 0x00.toByte()
        
        data[4] = 0x00.toByte() // QDCOUNT (1)
        data[5] = 0x01.toByte()
        
        var offset = 12
        for (part in parts) {
            data[offset++] = part.length.toByte()
            for (char in part) {
                data[offset++] = char.code.toByte()
            }
        }
        data[offset++] = 0x00.toByte()
        
        data[offset++] = 0x00.toByte() // QTYPE A
        data[offset++] = 0x01.toByte()
        
        data[offset++] = 0x00.toByte() // QCLASS IN
        data[offset++] = 0x01.toByte()
        
        return data
    }

    private fun skipDnsName(data: ByteArray, startOffset: Int, length: Int): Int? {
        var offset = startOffset
        var steps = 0
        while (offset < length && steps++ < 128) {
            val len = data[offset].toInt() and 0xFF
            if (len == 0) return offset + 1
            if ((len and 0xC0) == 0xC0) return if (offset + 2 <= length) offset + 2 else null
            if ((len and 0xC0) != 0) return null
            offset += len + 1
        }
        return null
    }

    private fun parseDnsResponse(data: ByteArray, length: Int): List<InetAddress> {
        val result = mutableListOf<InetAddress>()
        if (length < 12) return result
        if ((data[2].toInt() and 0x80) == 0) return result // Must be QR=1 response

        val ancount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)
        if (ancount == 0) return result

        var offset = skipDnsName(data, 12, length) ?: return result
        offset += 4 // Skip QTYPE and QCLASS
        if (offset > length) return result

        // Parse Answer Section
        for (i in 0 until ancount) {
            if (offset >= length) break
            offset = skipDnsName(data, offset, length) ?: break
            if (offset + 10 > length) break

            val type = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            val rdlength = ((data[offset + 8].toInt() and 0xFF) shl 8) or (data[offset + 9].toInt() and 0xFF)
            offset += 10

            if (type == 1 && rdlength == 4 && offset + 4 <= length) { // A record
                val ipBytes = data.copyOfRange(offset, offset + 4)
                result.add(InetAddress.getByAddress(ipBytes))
            }

            offset += rdlength
        }
        return result
    }
}
