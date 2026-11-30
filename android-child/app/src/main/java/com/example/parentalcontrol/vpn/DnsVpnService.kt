package com.example.parentalcontrol.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Foreground [VpnService] chỉ bắt lưu lượng DNS (`10.10.0.2/32`), không định tuyến toàn bộ TCP/HTTPS
 * nhằm giữ nguyên hiệu năng mạng của trẻ và tránh xung đột với các ứng dụng có SSL pinning.
 */
class DnsVpnService : VpnService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var tunInterface: ParcelFileDescriptor? = null
    private var packetHandler: TunPacketHandler? = null
    private var syncJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                stopVpnInternal(statusMessage = "Đã tắt bảo vệ DNS")
                stopSelf()
                START_NOT_STICKY
            }

            ACTION_START, null -> {
                val upstream = intent?.getStringExtra(EXTRA_UPSTREAM_DNS)
                    ?: VpnRuntime.uiState.value.upstreamDns
                startVpnInternal(upstream)
                START_STICKY
            }

            else -> START_STICKY
        }
    }

    override fun onRevoke() {
        Log.w(TAG, "VPN bị thu hồi quyền bởi hệ thống hoặc ứng dụng VPN khác")
        stopVpnInternal(
            statusMessage = "VPN đã bị tắt bởi hệ thống hoặc ứng dụng VPN khác",
            errorMessage = "Quyền VPN đã bị thu hồi"
        )
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        stopVpnInternal(statusMessage = null)
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun startVpnInternal(primaryUpstreamDns: String) {
        // Bắt buộc gọi startForeground sớm sau startForegroundService
        val notification = buildForegroundNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }

        // Kiểm tra Private DNS (Android 9+) để cảnh báo phụ huynh nếu hệ thống dùng DoT ngoài UDP 53
        VpnRuntime.setPrivateDnsActive(detectPrivateDnsActive())

        if (tunInterface != null && packetHandler != null) {
            VpnRuntime.setVpnRunning(true, "Đang bảo vệ DNS (Upstream: $primaryUpstreamDns)")
            return
        }

        val builder = Builder()
            .setSession(SESSION_NAME)
            .setMtu(VPN_MTU)
            .addAddress(VPN_LOCAL_ADDRESS, 32)
            .addDnsServer(VPN_VIRTUAL_DNS)
            // Chỉ route đúng IP DNS ảo 10.10.0.2/32 để toàn bộ app vẫn chạy mạng trực tiếp
            .addRoute(VPN_VIRTUAL_DNS, 32)
            .setBlocking(true)

        try {
            // Loại trừ chính ứng dụng này khỏi VPN để socket forward DNS & API Backend không bị loop
            builder.addDisallowedApplication(packageName)
        } catch (e: PackageManager.NameNotFoundException) {
            Log.w(TAG, "Không tìm thấy packageName khi cấu hình addDisallowedApplication", e)
        }

        val established = try {
            builder.establish()
        } catch (e: SecurityException) {
            Log.e(TAG, "Thiếu quyền thiết lập VPN", e)
            null
        } catch (e: IllegalStateException) {
            Log.e(TAG, "Không thể establish VPN interface", e)
            null
        }

        if (established == null) {
            stopVpnInternal(
                statusMessage = "Không thể khởi tạo giao diện VPN",
                errorMessage = "Chưa được cấp quyền VPN hoặc xung đột với VPN khác"
            )
            stopSelf()
            return
        }

        tunInterface = established
        val upstreams = buildUpstreamList(primaryUpstreamDns)
        val handler = TunPacketHandler(
            tunInterface = established,
            policyEngine = VpnRuntime.policyEngine,
            socketProtector = { socket -> protect(socket) },
            upstreamDnsServers = upstreams,
            blockModeProvider = { VpnRuntime.uiState.value.blockMode },
            onDnsEvaluated = { query, eval -> VpnRuntime.onDnsPacketEvaluated(query, eval) }
        )
        packetHandler = handler
        handler.start()

        VpnRuntime.setUpstreamDns(upstreams.first())
        VpnRuntime.setVpnRunning(true, "Đang bảo vệ DNS (Upstream: ${upstreams.first()})")
        startPeriodicBackendSync()
        Log.i(TAG, "DnsVpnService đã khởi động thành công")
    }

    private fun stopVpnInternal(statusMessage: String?, errorMessage: String? = null) {
        syncJob?.cancel()
        syncJob = null

        packetHandler?.stop()
        packetHandler = null

        try {
            tunInterface?.close()
        } catch (ioe: IOException) {
            Log.w(TAG, "Lỗi khi đóng TUN interface", ioe)
        } finally {
            tunInterface = null
        }

        VpnRuntime.setVpnRunning(false, statusMessage)
        if (errorMessage != null) {
            VpnRuntime.setError(errorMessage)
        }
        stopForegroundCompat()
    }

    private fun startPeriodicBackendSync() {
        syncJob?.cancel()
        syncJob = serviceScope.launch {
            VpnRuntime.syncBackend(useHeartbeat = false)
            while (isActive) {
                delay(BACKEND_SYNC_INTERVAL_MS)
                VpnRuntime.syncBackend(useHeartbeat = false)
            }
        }
    }

    private fun buildUpstreamList(primary: String): List<String> {
        val clean = primary.trim().ifEmpty { DEFAULT_PRIMARY_DNS }
        return if (clean == DEFAULT_FALLBACK_DNS) {
            listOf(clean)
        } else {
            listOf(clean, DEFAULT_FALLBACK_DNS)
        }
    }

    private fun detectPrivateDnsActive(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return false
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val network = cm?.activeNetwork ?: return false
            val linkProps = cm.getLinkProperties(network) ?: return false
            linkProps.isPrivateDnsActive
        } catch (_: Throwable) {
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Bảo vệ DNS Parental Control",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Hiển thị khi dịch vụ lọc tên miền an toàn đang hoạt động"
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun buildForegroundNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val pendingIntent = if (launchIntent != null) {
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            PendingIntent.getActivity(this, 0, launchIntent, flags)
        } else {
            null
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_lock_lock)
            .setContentTitle("Parental Control DNS đang bật")
            .setContentText("Đang lọc tên miền an toàn qua Local VPN")
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .apply {
                if (pendingIntent != null) setContentIntent(pendingIntent)
            }
            .build()
    }

    private fun stopForegroundCompat() {
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    companion object {
        private const val TAG = "DnsVpnService"
        private const val SESSION_NAME = "ParentalControlDnsVpn"
        private const val CHANNEL_ID = "parental_vpn_dns_channel"
        private const val NOTIFICATION_ID = 4102

        private const val VPN_MTU = 1500
        const val VPN_LOCAL_ADDRESS = "10.10.0.1"
        const val VPN_VIRTUAL_DNS = "10.10.0.2"
        const val DEFAULT_PRIMARY_DNS = "1.1.1.3"
        const val DEFAULT_FALLBACK_DNS = "8.8.8.8"

        private const val BACKEND_SYNC_INTERVAL_MS = 60_000L

        const val ACTION_START = "com.example.parentalcontrol.vpn.ACTION_START"
        const val ACTION_STOP = "com.example.parentalcontrol.vpn.ACTION_STOP"
        const val EXTRA_UPSTREAM_DNS = "extra_upstream_dns"
    }
}
