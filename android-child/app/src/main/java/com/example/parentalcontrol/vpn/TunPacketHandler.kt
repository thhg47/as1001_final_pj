package com.example.parentalcontrol.vpn

import android.os.ParcelFileDescriptor
import android.util.Log
import com.example.parentalcontrol.dns.DnsBlockMode
import com.example.parentalcontrol.dns.DnsDecision
import com.example.parentalcontrol.dns.DnsEvaluation
import com.example.parentalcontrol.dns.DnsPacketCodec
import com.example.parentalcontrol.dns.DnsPolicyEngine
import com.example.parentalcontrol.dns.ParsedDnsQuery
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Đọc liên tục các gói tin IPv4 từ giao diện TUN của [DnsVpnService], lọc DNS và ghi phản hồi về TUN.
 *
 * - Tên miền bị chặn -> tạo gói `NXDOMAIN` (hoặc `0.0.0.0` / `::`) tại local và ghi trả TUN ngay.
 * - Tên miền hợp lệ -> forward qua `DatagramSocket` đã được gọi `VpnService.protect(socket)` tới
 *   Upstream DNS (`1.1.1.3` / `8.8.8.8`), tránh vòng lặp định tuyến qua chính VPN.
 */
class TunPacketHandler(
    private val tunInterface: ParcelFileDescriptor,
    private val policyEngine: DnsPolicyEngine,
    private val socketProtector: (DatagramSocket) -> Boolean,
    private val upstreamDnsServers: List<String> = listOf("1.1.1.3", "8.8.8.8"),
    private val blockModeProvider: () -> DnsBlockMode = { DnsBlockMode.NXDOMAIN },
    private val onDnsEvaluated: (ParsedDnsQuery, DnsEvaluation) -> Unit
) {
    private val running = AtomicBoolean(false)
    private val writeLock = Any()
    private val forwardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlightPermits = Semaphore(MAX_CONCURRENT_FORWARD_QUERIES)

    private var readerThread: Thread? = null
    private var outputStream: FileOutputStream? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        val fd = tunInterface.fileDescriptor
        val input = FileInputStream(fd)
        val output = FileOutputStream(fd)
        outputStream = output

        readerThread = Thread({
            val buffer = ByteArray(TUN_READ_BUFFER_SIZE)
            Log.i(TAG, "Bắt đầu vòng lặp đọc gói TUN")
            while (running.get()) {
                try {
                    val length = input.read(buffer)
                    if (length > 0) {
                        val packetCopy = buffer.copyOf(length)
                        handleOutgoingPacket(packetCopy)
                    } else if (length < 0) {
                        break
                    }
                } catch (ioe: IOException) {
                    if (running.get()) {
                        Log.w(TAG, "Lỗi đọc gói TUN: ${ioe.message}")
                    }
                    break
                } catch (t: Throwable) {
                    if (running.get()) {
                        Log.e(TAG, "Lỗi không mong muốn trong TUN loop", t)
                    }
                }
            }
            Log.i(TAG, "Đã dừng vòng lặp đọc gói TUN")
        }, "DnsVpnTunReader").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        readerThread?.interrupt()
        readerThread = null
        outputStream = null
        forwardScope.cancel()
    }

    private fun handleOutgoingPacket(packet: ByteArray) {
        val query = DnsPacketCodec.parseDnsQuery(packet, packet.size) ?: return
        val evaluation = policyEngine.evaluate(query.domain)
        onDnsEvaluated(query, evaluation)

        if (evaluation.decision == DnsDecision.BLOCK) {
            val blockedResponse = DnsPacketCodec.buildBlockedResponse(
                query = query,
                mode = blockModeProvider()
            )
            writePacketToTun(blockedResponse)
            return
        }

        if (!inFlightPermits.tryAcquire()) {
            Log.w(TAG, "Bỏ qua truy vấn ${query.domain} do quá ngưỡng kết nối DNS đồng thời")
            return
        }

        forwardScope.launch {
            try {
                val upstreamResponse = forwardToUpstream(query.dnsPayload)
                if (upstreamResponse != null) {
                    val ipPacket = DnsPacketCodec.buildForwardResponse(query, upstreamResponse)
                    writePacketToTun(ipPacket)
                }
            } finally {
                inFlightPermits.release()
            }
        }
    }

    private fun forwardToUpstream(dnsQueryPayload: ByteArray): ByteArray? {
        for (serverIp in upstreamDnsServers) {
            var socket: DatagramSocket? = null
            try {
                socket = DatagramSocket()
                if (!socketProtector(socket)) {
                    Log.w(TAG, "VpnService.protect(socket) trả về false, hủy forward để tránh loop")
                    return null
                }
                socket.soTimeout = UPSTREAM_TIMEOUT_MS

                val serverAddr = InetAddress.getByName(serverIp)
                val outPacket = DatagramPacket(
                    dnsQueryPayload,
                    dnsQueryPayload.size,
                    serverAddr,
                    DnsPacketCodec.DNS_PORT
                )
                socket.send(outPacket)

                val respBuf = ByteArray(MAX_DNS_UDP_RESPONSE_BYTES)
                val inPacket = DatagramPacket(respBuf, respBuf.size)
                socket.receive(inPacket)
                return respBuf.copyOf(inPacket.length)
            } catch (ioe: IOException) {
                Log.d(TAG, "Upstream DNS $serverIp thất bại (${ioe.message}), thử server dự phòng...")
            } finally {
                socket?.close()
            }
        }
        return null
    }

    private fun writePacketToTun(packet: ByteArray) {
        if (!running.get()) return
        val out = outputStream ?: return
        synchronized(writeLock) {
            try {
                out.write(packet)
            } catch (ioe: IOException) {
                if (running.get()) {
                    Log.w(TAG, "Lỗi ghi gói trả TUN: ${ioe.message}")
                }
            }
        }
    }

    companion object {
        private const val TAG = "TunPacketHandler"
        private const val TUN_READ_BUFFER_SIZE = 32_767
        private const val MAX_DNS_UDP_RESPONSE_BYTES = 4_096
        private const val UPSTREAM_TIMEOUT_MS = 2_500
        private const val MAX_CONCURRENT_FORWARD_QUERIES = 64
    }
}
