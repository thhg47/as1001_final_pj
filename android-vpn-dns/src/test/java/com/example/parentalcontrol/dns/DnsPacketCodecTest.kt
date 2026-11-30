package com.example.parentalcontrol.dns

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

class DnsPacketCodecTest {

    @Test
    fun computeIpv4Checksum_matchesRfcKnownVector() {
        // Vector IPv4 header chuẩn (checksum gốc trong header là 0xB861)
        val header = byteArrayOf(
            0x45, 0x00, 0x00, 0x73,
            0x00, 0x00, 0x40, 0x00,
            0x40, 0x11, 0x00, 0x00,
            0xC0.toByte(), 0xA8.toByte(), 0x00, 0x01,
            0xC0.toByte(), 0xA8.toByte(), 0x00, 0xC7.toByte()
        )
        val checksum = DnsPacketCodec.computeIpv4Checksum(header, 0, header.size)
        assertEquals(0xB861, checksum)
    }

    @Test
    fun parseDnsQuery_andBuildNxdomainResponse_validatesHeadersAndChecksums() {
        val srcIp = byteArrayOf(10, 10, 0, 1)
        val dstIp = byteArrayOf(10, 10, 0, 2)
        val dnsQuery = buildDnsQueryPayload(
            transactionId = 0x1A2B,
            domain = "www.tiktok.com",
            qType = ParsedDnsQuery.TYPE_A,
            qClass = ParsedDnsQuery.CLASS_IN
        )
        val rawPacket = DnsPacketCodec.buildUdpIpv4Response(
            srcIp = srcIp,
            dstIp = dstIp,
            srcPort = 54321,
            dstPort = DnsPacketCodec.DNS_PORT,
            udpPayload = dnsQuery
        )

        val parsed = DnsPacketCodec.parseDnsQuery(rawPacket)
        assertNotNull(parsed)
        parsed!!
        assertEquals("www.tiktok.com", parsed.domain)
        assertEquals(ParsedDnsQuery.TYPE_A, parsed.qType)
        assertEquals(ParsedDnsQuery.CLASS_IN, parsed.qClass)
        assertEquals(0x1A2B, parsed.transactionId)
        assertEquals(54321, parsed.srcPort)
        assertEquals(53, parsed.dstPort)

        val blockedPacket = DnsPacketCodec.buildBlockedResponse(parsed, DnsBlockMode.NXDOMAIN)
        // Kiểm tra đảo chiều IP & Port
        assertArrayEquals(dstIp, blockedPacket.copyOfRange(12, 16))
        assertArrayEquals(srcIp, blockedPacket.copyOfRange(16, 20))
        assertEquals(53, readUInt16(blockedPacket, 20))
        assertEquals(54321, readUInt16(blockedPacket, 22))

        // Kiểm tra IPv4 & UDP checksum
        assertEquals(
            readUInt16(blockedPacket, 10),
            DnsPacketCodec.computeIpv4Checksum(blockedPacket, 0, 20)
        )
        assertTrue(DnsPacketCodec.verifyUdpChecksum(blockedPacket))

        // Kiểm tra cờ DNS phản hồi NXDOMAIN (QR=1, RCODE=3, ANCOUNT=0)
        val respDnsFlags = readUInt16(blockedPacket, 28 + 2)
        assertTrue((respDnsFlags and 0x8000) != 0)
        assertEquals(3, respDnsFlags and 0x000F)
        assertEquals(1, readUInt16(blockedPacket, 28 + 4)) // QDCOUNT
        assertEquals(0, readUInt16(blockedPacket, 28 + 6)) // ANCOUNT
    }

    @Test
    fun buildBlockedResponse_sinkholeIp_returnsZeroIpForAAndAaaaAndNodataForHttps() {
        val srcIp = byteArrayOf(10, 10, 0, 1)
        val dstIp = byteArrayOf(10, 10, 0, 2)

        // 1. Bản ghi A -> trả 0.0.0.0
        val queryA = DnsPacketCodec.parseDnsQuery(
            DnsPacketCodec.buildUdpIpv4Response(
                srcIp, dstIp, 50001, 53,
                buildDnsQueryPayload(0x1111, "bet365.com", ParsedDnsQuery.TYPE_A, 1)
            )
        )!!
        val respA = DnsPacketCodec.buildBlockedResponse(queryA, DnsBlockMode.SINKHOLE_IP)
        assertTrue(DnsPacketCodec.verifyUdpChecksum(respA))
        assertEquals(0, readUInt16(respA, 28 + 2) and 0x000F) // NOERROR
        assertEquals(1, readUInt16(respA, 28 + 6)) // ANCOUNT = 1
        assertArrayEquals(byteArrayOf(0, 0, 0, 0), respA.copyOfRange(respA.size - 4, respA.size))

        // 2. Bản ghi AAAA -> trả :: (16 byte 0)
        val queryAaaa = DnsPacketCodec.parseDnsQuery(
            DnsPacketCodec.buildUdpIpv4Response(
                srcIp, dstIp, 50002, 53,
                buildDnsQueryPayload(0x2222, "bet365.com", ParsedDnsQuery.TYPE_AAAA, 1)
            )
        )!!
        val respAaaa = DnsPacketCodec.buildBlockedResponse(queryAaaa, DnsBlockMode.SINKHOLE_IP)
        assertTrue(DnsPacketCodec.verifyUdpChecksum(respAaaa))
        assertEquals(1, readUInt16(respAaaa, 28 + 6))
        assertArrayEquals(ByteArray(16), respAaaa.copyOfRange(respAaaa.size - 16, respAaaa.size))

        // 3. Bản ghi HTTPS (65) -> NODATA (ANCOUNT = 0)
        val queryHttps = DnsPacketCodec.parseDnsQuery(
            DnsPacketCodec.buildUdpIpv4Response(
                srcIp, dstIp, 50003, 53,
                buildDnsQueryPayload(0x3333, "bet365.com", ParsedDnsQuery.TYPE_HTTPS, 1)
            )
        )!!
        val respHttps = DnsPacketCodec.buildBlockedResponse(queryHttps, DnsBlockMode.SINKHOLE_IP)
        assertTrue(DnsPacketCodec.verifyUdpChecksum(respHttps))
        assertEquals(0, readUInt16(respHttps, 28 + 6))
    }

    @Test
    fun parseDomainName_supportsRfc1035CompressionPointer_andRejectsLoops() {
        val out = ByteArrayOutputStream()
        // 12 byte giả làm DNS header
        out.write(ByteArray(12))
        // Offset 12: "example.com"
        writeDnsLabel(out, "example")
        writeDnsLabel(out, "com")
        out.write(0)
        val compressedOffset = out.size()
        // Offset 25: "sub" + pointer 0xC00C về offset 12
        writeDnsLabel(out, "sub")
        out.write(0xC0)
        out.write(12)

        val buf = out.toByteArray()
        val parsed = DnsPacketCodec.parseDomainName(buf, compressedOffset)
        assertNotNull(parsed)
        assertEquals("sub.example.com", parsed!!.first)
        assertEquals(buf.size, parsed.second)

        // Kiểm tra pointer vòng lặp vô hạn tại offset 12 trỏ về chính offset 12
        val loopBuf = ByteArray(16)
        loopBuf[12] = 0xC0.toByte()
        loopBuf[13] = 12
        assertNull(DnsPacketCodec.parseDomainName(loopBuf, 12))
    }

    @Test
    fun parseDnsQuery_ignoresNonIpv4NonUdpNonDns53AndDnsResponses() {
        val validPacket = DnsPacketCodec.buildUdpIpv4Response(
            srcIp = byteArrayOf(10, 10, 0, 1),
            dstIp = byteArrayOf(10, 10, 0, 2),
            srcPort = 40000,
            dstPort = 53,
            udpPayload = buildDnsQueryPayload(0xABCD, "google.com", ParsedDnsQuery.TYPE_A, 1)
        )

        // 1. Đổi IP version thành IPv6 (0x65)
        val ipv6Packet = validPacket.copyOf().apply { this[0] = 0x65 }
        assertNull(DnsPacketCodec.parseDnsQuery(ipv6Packet))

        // 2. Đổi protocol thành TCP (6)
        val tcpPacket = validPacket.copyOf().apply { this[9] = 6 }
        assertNull(DnsPacketCodec.parseDnsQuery(tcpPacket))

        // 3. Đổi dstPort thành 443
        val port443Packet = DnsPacketCodec.buildUdpIpv4Response(
            srcIp = byteArrayOf(10, 10, 0, 1),
            dstIp = byteArrayOf(10, 10, 0, 2),
            srcPort = 40000,
            dstPort = 443,
            udpPayload = buildDnsQueryPayload(0xABCD, "google.com", ParsedDnsQuery.TYPE_A, 1)
        )
        assertNull(DnsPacketCodec.parseDnsQuery(port443Packet))

        // 4. Gói DNS có cờ QR = 1 (Response)
        val responseQuery = DnsPacketCodec.parseDnsQuery(validPacket)!!
        val blockedResp = DnsPacketCodec.buildBlockedResponse(responseQuery, DnsBlockMode.NXDOMAIN)
        assertNull(DnsPacketCodec.parseDnsQuery(blockedResp))

        // 5. Gói quá ngắn
        assertNull(DnsPacketCodec.parseDnsQuery(ByteArray(10)))
    }

    @Test
    fun udpChecksum_handlesOddLengthDnsPayload() {
        val srcIp = byteArrayOf(10, 10, 0, 1)
        val dstIp = byteArrayOf(10, 10, 0, 2)
        // "ab.co": 12 header + (1+2 + 1+2 + 1) name + 4 qtype/qclass = 23 bytes (lẻ)
        val oddDnsPayload = buildDnsQueryPayload(0x55AA, "ab.co", ParsedDnsQuery.TYPE_A, 1)
        assertEquals(1, oddDnsPayload.size % 2)

        val packet = DnsPacketCodec.buildUdpIpv4Response(srcIp, dstIp, 51234, 53, oddDnsPayload)
        assertTrue(DnsPacketCodec.verifyUdpChecksum(packet))

        val parsed = DnsPacketCodec.parseDnsQuery(packet)!!
        val blocked = DnsPacketCodec.buildBlockedResponse(parsed, DnsBlockMode.NXDOMAIN)
        assertTrue(DnsPacketCodec.verifyUdpChecksum(blocked))
    }

    private fun buildDnsQueryPayload(
        transactionId: Int,
        domain: String,
        qType: Int,
        qClass: Int
    ): ByteArray {
        val out = ByteArrayOutputStream()
        writeUInt16(out, transactionId)
        writeUInt16(out, 0x0100) // Standard query, RD=1
        writeUInt16(out, 1) // QDCOUNT
        writeUInt16(out, 0) // ANCOUNT
        writeUInt16(out, 0) // NSCOUNT
        writeUInt16(out, 0) // ARCOUNT
        domain.split('.').forEach { writeDnsLabel(out, it) }
        out.write(0)
        writeUInt16(out, qType)
        writeUInt16(out, qClass)
        return out.toByteArray()
    }

    private fun writeDnsLabel(out: ByteArrayOutputStream, label: String) {
        val bytes = label.toByteArray(StandardCharsets.US_ASCII)
        out.write(bytes.size)
        out.write(bytes)
    }

    private fun writeUInt16(out: ByteArrayOutputStream, value: Int) {
        out.write((value ushr 8) and 0xFF)
        out.write(value and 0xFF)
    }

    private fun readUInt16(buf: ByteArray, offset: Int): Int =
        ((buf[offset].toInt() and 0xFF) shl 8) or (buf[offset + 1].toInt() and 0xFF)
}
