package com.example.parentalcontrol.vpn

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.example.parentalcontrol.dns.DnsBlockMode
import kotlinx.coroutines.flow.StateFlow

/**
 * Bộ điều khiển gọn nhẹ để cắm module VPN/DNS vào `MainActivity.kt` của app nền chỉ với vài dòng gọi hàm.
 *
 * Lưu ý: khởi tạo `VpnController(this)` trong `MainActivity` (trước `onStart` / trong `onCreate`)
 * để `registerForActivityResult` hợp lệ theo vòng đời `ComponentActivity`.
 */
class VpnController(activity: ComponentActivity) {

    private val appContext: Context = activity.applicationContext

    val uiState: StateFlow<VpnUiState> = VpnRuntime.uiState

    private val vpnPermissionLauncher: ActivityResultLauncher<Intent> =
        activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                startVpnServiceInternal()
            } else {
                VpnRuntime.setError("Bạn cần cấp quyền VPN hệ thống để bật bộ lọc DNS")
            }
        }

    private val notificationPermissionLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { _ ->
            // Dù người dùng từ chối thông báo, VpnService vẫn tiếp tục xin quyền VPN để hoạt động
            requestVpnPermissionAndStart()
        }

    /**
     * Cấu hình kết nối tới Backend FastAPI hiện có và đồng bộ danh sách quy tắc ngay lập tức.
     *
     * - Máy ảo Android: `http://10.0.2.2:8080/api/v1`
     * - Máy thật cùng Wi-Fi: `http://<IP_LAN_MAY_TINH>:8080/api/v1`
     * - Có thể dùng `"demo-device-token"` hoặc token nhận từ `/api/v1/devices/pair`
     */
    fun configureBackend(
        baseUrl: String,
        deviceToken: String,
        syncImmediately: Boolean = true
    ) {
        VpnRuntime.backendBridge.configure(baseUrl, deviceToken)
        if (deviceToken.isBlank()) {
            VpnRuntime.clearBackendConnection()
            return
        }
        if (syncImmediately) {
            VpnRuntime.syncBackend(useHeartbeat = false)
        }
    }

    /**
     * Đồng bộ lại cấu hình và danh sách quy tắc từ Backend ngay lập tức.
     */
    fun syncBackendNow(screenTimeMinutes: Int? = null) {
        if (screenTimeMinutes != null) {
            VpnRuntime.syncBackend(useHeartbeat = true, screenTimeMinutes = screenTimeMinutes)
        } else {
            VpnRuntime.syncBackend(useHeartbeat = false)
        }
    }

    fun toggleVpn() {
        if (uiState.value.isRunning) {
            stopVpn()
        } else {
            startVpn()
        }
    }

    fun startVpn() {
        VpnRuntime.setError(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                return
            }
        }
        requestVpnPermissionAndStart()
    }

    fun stopVpn() {
        val intent = Intent(appContext, DnsVpnService::class.java).apply {
            action = DnsVpnService.ACTION_STOP
        }
        appContext.startService(intent)
    }

    fun setBlockMode(mode: DnsBlockMode) {
        VpnRuntime.setBlockMode(mode)
    }

    fun addManualBlockedDomain(rawDomain: String): Boolean {
        val normalized = VpnRuntime.policyEngine.addManualBlockedDomain(rawDomain) ?: return false
        VpnRuntime.refreshRuleSummary()
        VpnRuntime.setError(null)
        // Gửi test/log ngay để người dùng thấy tên miền mới được áp dụng
        VpnRuntime.testDomainFromUi(normalized)
        return true
    }

    fun removeManualBlockedDomain(domain: String) {
        if (VpnRuntime.policyEngine.removeManualBlockedDomain(domain)) {
            VpnRuntime.refreshRuleSummary()
        }
    }

    fun testDomain(rawDomain: String): Boolean {
        return VpnRuntime.testDomainFromUi(rawDomain) != null
    }

    fun clearLogs() {
        VpnRuntime.clearLogs()
    }

    private fun requestVpnPermissionAndStart() {
        val prepareIntent = VpnService.prepare(appContext)
        if (prepareIntent != null) {
            vpnPermissionLauncher.launch(prepareIntent)
        } else {
            startVpnServiceInternal()
        }
    }

    private fun startVpnServiceInternal() {
        val intent = Intent(appContext, DnsVpnService::class.java).apply {
            action = DnsVpnService.ACTION_START
            putExtra(DnsVpnService.EXTRA_UPSTREAM_DNS, uiState.value.upstreamDns)
        }
        ContextCompat.startForegroundService(appContext, intent)
    }
}
