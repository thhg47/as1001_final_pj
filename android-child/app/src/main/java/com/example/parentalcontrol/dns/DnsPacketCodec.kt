package com.example.parentalcontrol.dns

import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Chế độ phản hồi gói DNS khi tên miền bị chặn.
 */
enum class DnsBlockMode {
    /** Trả về mã lỗi NXDOMAIN (RCODE = 3), giúp trình duyệt dừng ngay và ít gây lỗi chứng chỉ TLS. */
    NXDOMAIN,

    /** Trả về IP rỗng (0.0.0.0 cho bản ghi A, :: cho bản ghi AAAA, NODATA cho các QTYPE khác). */
    SINKHOLE_IP
}

/**
 * Kết quả phân tích một gói IPv4 + UDP chứa truy vấn DNS (RFC 1035).
 */
data class ParsedDnsQuery(
    val rawPacket: ByteArray,
    val ipHeaderLength: Int,
    val srcIp: ByteArray,
    val dstIp: ByteArray,
    val srcPort: Int,
    val dstPort: Int,
    val transactionId: Int,
    val requestFlags: Int,
    val domain: String,
    val qType: Int,
    val qClass: Int,
    val dnsPayload: ByteArray,
    val firstQuestionLength: Int
) {
    val qTypeName: String
        get() = when (qType) {
            TYPE_A -> "A"
            TYPE_NS -> "NS"
            TYPE_CNAME -> "CNAME"
            TYPE_PTR -> "PTR"
            TYPE_MX -> "MX"
            TYPE_TXT -> "TXT"
            TYPE_AAAA -> "AAAA"
            TYPE_SRV -> "SRV"
            TYPE_HTTPS -> "HTTPS"
            TYPE_ANY -> "ANY"
            else -> "TYPE$qType"
        }

    companion object {
        const val TYPE_A = 1
        const val TYPE_NS = 2
        const val TYPE_CNAME = 5
        const val TYPE_PTR = 12
        const val TYPE_MX = 15
        const val TYPE_TXT = 16
        const val TYPE_AAAA = 28
        const val TYPE_SRV = 33
        const val TYPE_HTTPS = 65
        const val TYPE_ANY = 255
        const val CLASS_IN = 1
    }
}

/**
 * Bộ giải mã và đóng gói IPv4 + UDP + DNS (RFC 1035), kèm tính toán IPv4 & UDP checksum chuẩn.
 *
 * Thiết kế thuần Kotlin/JVM không phụ thuộc Android SDK để chạy được Unit Test trực tiếp trên JVM.
 */
object DnsPacketCodec {

    private const val IPV4_MIN_HEADER_BYTES = 20
    private const val UDP_HEADER_BYTES = 8
    private const val DNS_HEADER_BYTES = 12
    private const val PROTOCOL_UDP = 17
    const val DNS_PORT = 53
    private const val DEFAULT_BLOCK_TTL_SECONDS = 30L

    /**
     * Phân tích một gói IP đọc từ TUN interface.
     * Trả về `null` nếu gói không phải IPv4, không phải UDP port 53, bị phân mảnh, hoặc DNS header lỗi.
     */
    fun parseDnsQuery(packet: ByteArray, packetLength: Int = packet.size): ParsedDnsQuery? {
        if (packetLength < IPV4_MIN_HEADER_BYTES + UDP_HEADER_BYTES + DNS_HEADER_BYTES) return null
        if (packetLength > packet.size) return null

        val versionAndIhl = readUInt8(packet, 0)
        val version = (versionAndIhl ushr 4) and 0x0F
        if (version != 4) return null

        val ipHeaderLen = (versionAndIhl and 0x0F) * 4
        if (ipHeaderLen < IPV4_MIN_HEADER_BYTES) return null

        val totalLen = readUInt16(packet, 2)
        if (totalLen < ipHeaderLen + UDP_HEADER_BYTES + DNS_HEADER_BYTES || totalLen > packetLength) {
            return null
        }

        // Bỏ qua các gói IP phân mảnh (fragment offset != 0 hoặc More Fragments ở fragment sau)
        val flagsAndFrag = readUInt16(packet, 6)
        if ((flagsAndFrag and 0x1FFF) != 0) return null

        val protocol = readUInt8(packet, 9)
        if (protocol != PROTOCOL_UDP) return null

        val udpOffset = ipHeaderLen
        val srcPort = readUInt16(packet, udpOffset)
        val dstPort = readUInt16(packet, udpOffset + 2)
        if (dstPort != DNS_PORT) return null

        val udpLen = readUInt16(packet, udpOffset + 4)
        if (udpLen < UDP_HEADER_BYTES + DNS_HEADER_BYTES || udpOffset + udpLen > totalLen) {
            return null
        }

        val dnsOffset = udpOffset + UDP_HEADER_BYTES
        val dnsLen = udpLen - UDP_HEADER_BYTES
        val dnsPayload = packet.copyOfRange(dnsOffset, dnsOffset + dnsLen)

        val flags = readUInt16(dnsPayload, 2)
        val isResponse = (flags and 0x8000) != 0
        if (isResponse) return null

        val qdCount = readUInt16(dnsPayload, 4)
        if (qdCount < 1) return null

        val parsedQuestion = parseQuestion(dnsPayload, DNS_HEADER_BYTES) ?: return null
        val transactionId = readUInt16(dnsPayload, 0)

        return ParsedDnsQuery(
            rawPacket = packet.copyOf(totalLen),
            ipHeaderLength = ipHeaderLen,
            srcIp = packet.copyOfRange(12, 16),
            dstIp = packet.copyOfRange(16, 20),
            srcPort = srcPort,
            dstPort = dstPort,
            transactionId = transactionId,
            requestFlags = flags,
            domain = parsedQuestion.qName,
            qType = parsedQuestion.qType,
            qClass = parsedQuestion.qClass,
            dnsPayload = dnsPayload,
            firstQuestionLength = parsedQuestion.nextOffset - DNS_HEADER_BYTES
        )
    }

    /**
     * Tạo gói tin IPv4 + UDP phản hồi chặn (NXDOMAIN hoặc Sinkhole IP 0.0.0.0 / ::) ngay tại local.
     */
    fun buildBlockedResponse(
        query: ParsedDnsQuery,
        mode: DnsBlockMode = DnsBlockMode.NXDOMAIN,
        ttlSeconds: Long = DEFAULT_BLOCK_TTL_SECONDS
    ): ByteArray {
        val dnsResponse = buildBlockedDnsPayload(query, mode, ttlSeconds)
        return buildUdpIpv4Response(
            srcIp = query.dstIp,
            dstIp = query.srcIp,
            srcPort = query.dstPort,
            dstPort = query.srcPort,
            udpPayload = dnsResponse
        )
    }

    /**
     * Đóng gói lại DNS response nhận từ upstream DNS server thành gói IPv4 + UDP trả về TUN.
     */
    fun buildForwardResponse(query: ParsedDnsQuery, upstreamDnsResponse: ByteArray): ByteArray {
        return buildUdpIpv4Response(
            srcIp = query.dstIp,
            dstIp = query.srcIp,
            srcPort = query.dstPort,
            dstPort = query.srcPort,
            udpPayload = upstreamDnsResponse
        )
    }

    /**
     * Tạo payload DNS phản hồi chặn theo RFC 1035.
     */
    fun buildBlockedDnsPayload(
        query: ParsedDnsQuery,
        mode: DnsBlockMode = DnsBlockMode.NXDOMAIN,
        ttlSeconds: Long = DEFAULT_BLOCK_TTL_SECONDS
    ): ByteArray {
        val questionEnd = DNS_HEADER_BYTES + query.firstQuestionLength
        val questionBytes = query.dnsPayload.copyOfRange(DNS_HEADER_BYTES, questionEnd)

        val opcode = query.requestFlags and 0x7800
        val rd = query.requestFlags and 0x0100

        val out = ByteArrayOutputStream(DNS_HEADER_BYTES + questionBytes.size + 32)
        // Transaction ID
        writeStreamUInt16(out, query.transactionId)

        when (mode) {
            DnsBlockMode.NXDOMAIN -> {
                // QR=1 (0x8000), OPCODE, RD, RA=1 (0x0080), RCODE=3 (NXDOMAIN)
                val respFlags = 0x8000 or opcode or rd or 0x0080 or 0x0003
                writeStreamUInt16(out, respFlags)
                writeStreamUInt16(out, 1) // QDCOUNT
                writeStreamUInt16(out, 0) // ANCOUNT
                writeStreamUInt16(out, 0) // NSCOUNT
                writeStreamUInt16(out, 0) // ARCOUNT
                out.write(questionBytes)
            }

            DnsBlockMode.SINKHOLE_IP -> {
                // QR=1 (0x8000), OPCODE, RD, RA=1 (0x0080), RCODE=0 (NOERROR)
                val respFlags = 0x8000 or opcode or rd or 0x0080
                val sinkholeData: ByteArray? = when {
                    query.qClass == ParsedDnsQuery.CLASS_IN && query.qType == ParsedDnsQuery.TYPE_A ->
                        ByteArray(4) // 0.0.0.0
                    query.qClass == ParsedDnsQuery.CLASS_IN && query.qType == ParsedDnsQuery.TYPE_AAAA ->
                        ByteArray(16) // ::
                    else -> null // NODATA (ANCOUNT=0) cho HTTPS/SVCB/TXT...
                }

                writeStreamUInt16(out, respFlags)
                writeStreamUInt16(out, 1) // QDCOUNT
                writeStreamUInt16(out, if (sinkholeData != null) 1 else 0) // ANCOUNT
                writeStreamUInt16(out, 0) // NSCOUNT
                writeStreamUInt16(out, 0) // ARCOUNT
                out.write(questionBytes)

                if (sinkholeData != null) {
                    writeStreamUInt16(out, 0xC00C) // Con trỏ nén về QNAME tại offset 12
                    writeStreamUInt16(out, query.qType)
                    writeStreamUInt16(out, query.qClass)
                    writeStreamUInt32(out, ttlSeconds.coerceAtLeast(0L))
                    writeStreamUInt16(out, sinkholeData.size)
                    out.write(sinkholeData)
                }
            }
        }

        return out.toByteArray()
    }

    /**
     * Đóng gói hoàn chỉnh gói IPv4 (20 bytes) + UDP (8 bytes) + payload,
     * tính chuẩn xác IPv4 header checksum và UDP checksum (với IPv4 pseudo-header).
     */
    fun buildUdpIpv4Response(
        srcIp: ByteArray,
        dstIp: ByteArray,
        srcPort: Int,
        dstPort: Int,
        udpPayload: ByteArray
    ): ByteArray {
        require(srcIp.size == 4 && dstIp.size == 4) { "IPv4 address must be 4 bytes" }

        val udpLength = UDP_HEADER_BYTES + udpPayload.size
        val totalLength = IPV4_MIN_HEADER_BYTES + udpLength
        val packet = ByteArray(totalLength)

        // --- IPv4 Header (20 bytes) ---
        packet[0] = 0x45.toByte() // Version = 4, IHL = 5 (20 bytes)
        packet[1] = 0x00 // DSCP/ECN
        writeUInt16(packet, 2, totalLength)
        writeUInt16(packet, 4, 0) // Identification
        writeUInt16(packet, 6, 0x4000) // Flags: Don't Fragment
        packet[8] = 64.toByte() // TTL
        packet[9] = PROTOCOL_UDP.toByte()
        writeUInt16(packet, 10, 0) // Checksum placeholder
        System.arraycopy(srcIp, 0, packet, 12, 4)
        System.arraycopy(dstIp, 0, packet, 16, 4)

        val ipChecksum = computeIpv4Checksum(packet, 0, IPV4_MIN_HEADER_BYTES)
        writeUInt16(packet, 10, ipChecksum)

        // --- UDP Header (8 bytes) + Payload ---
        val udpOffset = IPV4_MIN_HEADER_BYTES
        writeUInt16(packet, udpOffset, srcPort)
        writeUInt16(packet, udpOffset + 2, dstPort)
        writeUInt16(packet, udpOffset + 4, udpLength)
        writeUInt16(packet, udpOffset + 6, 0) // Checksum placeholder
        System.arraycopy(udpPayload, 0, packet, udpOffset + UDP_HEADER_BYTES, udpPayload.size)

        val udpChecksum = computeUdpChecksum(
            srcIp = srcIp,
            dstIp = dstIp,
            udpSegment = packet,
            udpOffset = udpOffset,
            udpLength = udpLength
        )
        writeUInt16(packet, udpOffset + 6, udpChecksum)

        return packet
    }

    /**
     * Tính IPv4 header checksum (RFC 1071 / RFC 791).
     */
    fun computeIpv4Checksum(buffer: ByteArray, offset: Int = 0, headerLength: Int = IPV4_MIN_HEADER_BYTES): Int {
        var sum = 0
        var i = offset
        val end = offset + headerLength
        while (i + 1 < end) {
            // Bỏ qua field checksum ở byte 10..11 nếu caller truyền nguyên header chưa zero checksum
            val word = if (i == offset + 10) 0 else readUInt16(buffer, i)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += readUInt8(buffer, i) shl 8
        }
        return foldAndInvert(sum)
    }

    /**
     * Tính UDP checksum (RFC 768) bao gồm IPv4 pseudo-header (12 bytes) + UDP header + UDP payload.
     * Nếu kết quả là 0x0000 thì trả về 0xFFFF theo quy ước RFC 768.
     */
    fun computeUdpChecksum(
        srcIp: ByteArray,
        dstIp: ByteArray,
        udpSegment: ByteArray,
        udpOffset: Int = 0,
        udpLength: Int = udpSegment.size - udpOffset
    ): Int {
        var sum = 0

        // IPv4 Pseudo-header
        sum += readUInt16(srcIp, 0)
        sum += readUInt16(srcIp, 2)
        sum += readUInt16(dstIp, 0)
        sum += readUInt16(dstIp, 2)
        sum += PROTOCOL_UDP // 0x0011
        sum += udpLength

        // UDP header + payload (bỏ qua 2 byte checksum ở udpOffset + 6)
        var i = udpOffset
        val end = udpOffset + udpLength
        while (i + 1 < end) {
            val word = if (i == udpOffset + 6) 0 else readUInt16(udpSegment, i)
            sum += word
            i += 2
        }
        if (i < end) {
            sum += readUInt8(udpSegment, i) shl 8
        }

        val checksum = foldAndInvert(sum)
        return if (checksum == 0) 0xFFFF else checksum
    }

    /**
     * Kiểm chứng UDP checksum của một gói IPv4+UDP hoàn chỉnh (giá trị tổng 16-bit phải đạt 0xFFFF -> invert = 0).
     */
    fun verifyUdpChecksum(packet: ByteArray): Boolean {
        if (packet.size < IPV4_MIN_HEADER_BYTES + UDP_HEADER_BYTES) return false
        val ipHeaderLen = (readUInt8(packet, 0) and 0x0F) * 4
        if (ipHeaderLen < IPV4_MIN_HEADER_BYTES || packet.size < ipHeaderLen + UDP_HEADER_BYTES) return false
        val udpLen = readUInt16(packet, ipHeaderLen + 4)
        if (ipHeaderLen + udpLen > packet.size) return false

        val storedChecksum = readUInt16(packet, ipHeaderLen + 6)
        if (storedChecksum == 0) return false

        var sum = 0
        sum += readUInt16(packet, 12)
        sum += readUInt16(packet, 14)
        sum += readUInt16(packet, 16)
        sum += readUInt16(packet, 18)
        sum += PROTOCOL_UDP
        sum += udpLen

        var i = ipHeaderLen
        val end = ipHeaderLen + udpLen
        while (i + 1 < end) {
            sum += readUInt16(packet, i)
            i += 2
        }
        if (i < end) {
            sum += readUInt8(packet, i) shl 8
        }
        return foldAndInvert(sum) == 0
    }

    /**
     * Đọc tên miền (QNAME) từ DNS payload theo RFC 1035 (hỗ trợ cả compression pointer 0xC0).
     */
    internal fun parseDomainName(dnsPayload: ByteArray, startOffset: Int): Pair<String, Int>? {
        val labels = mutableListOf<String>()
        var offset = startOffset
        var nextOffsetAfterName = -1
        var jumped = false
        var jumps = 0

        while (offset < dnsPayload.size) {
            val len = readUInt8(dnsPayload, offset)
            when {
                len == 0 -> {
                    if (!jumped) nextOffsetAfterName = offset + 1
                    break
                }

                (len and 0xC0) == 0xC0 -> {
                    if (offset + 1 >= dnsPayload.size) return null
                    val ptr = ((len and 0x3F) shl 8) or readUInt8(dnsPayload, offset + 1)
                    if (ptr >= dnsPayload.size) return null
                    if (!jumped) {
                        nextOffsetAfterName = offset + 2
                        jumped = true
                    }
                    offset = ptr
                    jumps++
                    if (jumps > 10) return null // Chống vòng lặp pointer vô hạn
                }

                (len and 0xC0) == 0 -> {
                    offset++
                    if (len > 63 || offset + len > dnsPayload.size) return null
                    val label = String(dnsPayload, offset, len, StandardCharsets.US_ASCII)
                    labels.add(label)
                    offset += len
                }

                else -> return null
            }
        }

        if (nextOffsetAfterName < 0 || labels.isEmpty()) return null
        val rawDomain = labels.joinToString(".").lowercase(Locale.ROOT)
        return rawDomain to nextOffsetAfterName
    }

    private data class ParsedQuestion(
        val qName: String,
        val qType: Int,
        val qClass: Int,
        val nextOffset: Int
    )

    private fun parseQuestion(dnsPayload: ByteArray, offset: Int): ParsedQuestion? {
        val (name, afterName) = parseDomainName(dnsPayload, offset) ?: return null
        if (afterName + 4 > dnsPayload.size) return null
        val qType = readUInt16(dnsPayload, afterName)
        val qClass = readUInt16(dnsPayload, afterName + 2)
        return ParsedQuestion(name, qType, qClass, afterName + 4)
    }

    private fun foldAndInvert(initialSum: Int): Int {
        var sum = initialSum
        while ((sum ushr 16) != 0) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return sum.inv() and 0xFFFF
    }

    private fun readUInt8(buf: ByteArray, offset: Int): Int = buf[offset].toInt() and 0xFF

    private fun readUInt16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)

    private fun writeUInt16(buf: ByteArray, offset: Int, value: Int) {
        buf[offset] = ((value ushr 8) and 0xFF).toByte()
        buf[offset + 1] = (value and 0xFF).toByte()
    }

    private fun writeStreamUInt16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun writeStreamUInt32(out: ByteArrayOutputStream, value: Long) {
        out.write(((value ushr 24) and 0xFF).toInt())
        out.write(((value ushr 16) and 0xFF).toInt())
        out.write(((value ushr 8) and 0xFF).toInt())
        out.write((value and 0xFF).toInt())
    }
}
