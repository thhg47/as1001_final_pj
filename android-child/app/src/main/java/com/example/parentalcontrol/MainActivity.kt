package com.example.parentalcontrol

import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.example.parentalcontrol.data.DeviceStore
import com.example.parentalcontrol.network.ApiClient
import com.example.parentalcontrol.network.ApiException
import com.example.parentalcontrol.ui.vpn.VpnDashboardSection
import com.example.parentalcontrol.usage.AppUsage
import com.example.parentalcontrol.usage.UsagePermission
import com.example.parentalcontrol.usage.UsageRepository
import com.example.parentalcontrol.vpn.VpnController
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

class MainActivity : ComponentActivity() {

    private lateinit var store: DeviceStore
    private lateinit var vpnController: VpnController
    private val mainHandler = Handler(Looper.getMainLooper())

    private var hasPermission by mutableStateOf(false)
    private var paired by mutableStateOf(false)
    private var serverUrl by mutableStateOf("")
    private var limitHours by mutableStateOf(3)
    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var usage by mutableStateOf<List<AppUsage>>(emptyList())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = DeviceStore(this)
        vpnController = VpnController(this)
        if (store.isPaired) {
            vpnController.configureBackend(store.serverUrl, store.deviceToken.orEmpty())
        }
        serverUrl = store.serverUrl
        setContent {
            MaterialTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    MainScreen(
                        hasPermission = hasPermission,
                        paired = paired,
                        serverUrl = serverUrl,
                        limitHours = limitHours,
                        status = status,
                        busy = busy,
                        usage = usage,
                        vpnController = vpnController,
                        onOpenSettings = { UsagePermission.openUsageAccessSettings(this) },
                        onPair = { url, pin -> pairDevice(url, pin) },
                        onHeartbeat = { sendHeartbeat() },
                        onUnpair = { unpair() }
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        hasPermission = UsagePermission.hasUsageAccess(this)
        paired = store.isPaired
        limitHours = store.limitHours
        if (hasPermission) usage = UsageRepository.getUsageToday(this)
    }

    private fun pairDevice(url: String, pin: String) {
        val cleanUrl = ApiClient.normalizeUrl(url)
        busy = true
        status = "Đang ghép nối..."
        thread {
            try {
                val r = ApiClient.pair(
                    cleanUrl, pin,
                    "${Build.MANUFACTURER} ${Build.MODEL}",
                    "Android ${Build.VERSION.RELEASE}"
                )
                store.saveServerUrl(cleanUrl)
                store.savePairing(r.deviceId, r.deviceToken, r.dailyLimitHours)
                mainHandler.post {
                    serverUrl = cleanUrl
                    limitHours = r.dailyLimitHours
                    paired = true
                    busy = false
                    status = "Ghép nối thành công: ${r.deviceId}"
                    vpnController.configureBackend(cleanUrl, r.deviceToken)
                }
            } catch (e: Exception) {
                mainHandler.post {
                    busy = false
                    status = "Lỗi: ${e.message}"
                }
            }
        }
    }

    private fun sendHeartbeat() {
        val token = store.deviceToken ?: return
        val url = store.serverUrl
        thread {
            try {
                val list = UsageRepository.getUsageToday(this)
                val minutes = (list.sumOf { it.totalMs } / 60_000).toInt().coerceIn(0, 1440)
                val limit = ApiClient.heartbeat(url, token, minutes)
                store.limitHours = limit
                val time = SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date())
                mainHandler.post {
                    usage = list
                    limitHours = limit
                    status = "Đã gửi $minutes phút lúc $time"
                    vpnController.syncBackendNow()
                }
            } catch (e: ApiException) {
                mainHandler.post {
                    if (e.code == 401) {
                        store.clearPairing()
                        paired = false
                        status = "Thiết bị không còn được ghép nối. Nhập PIN mới."
                        vpnController.configureBackend(store.serverUrl, "", syncImmediately = false)
                    } else {
                        status = "Gửi lỗi: ${e.message}"
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { status = "Gửi lỗi: ${e.message}" }
            }
        }
    }

    private fun unpair() {
        store.clearPairing()
        paired = false
        status = "Đã hủy ghép nối trên máy này"
        vpnController.configureBackend(store.serverUrl, "", syncImmediately = false)
    }
}

@Composable
fun MainScreen(
    hasPermission: Boolean,
    paired: Boolean,
    serverUrl: String,
    limitHours: Int,
    status: String,
    busy: Boolean,
    usage: List<AppUsage>,
    vpnController: VpnController,
    onOpenSettings: () -> Unit,
    onPair: (String, String) -> Unit,
    onHeartbeat: () -> Unit,
    onUnpair: () -> Unit
) {
    // Đã ghép nối và có quyền thì gửi heartbeat ngay, rồi lặp lại mỗi 60 giây
    LaunchedEffect(paired, hasPermission) {
        if (paired && hasPermission) {
            while (true) {
                onHeartbeat()
                delay(60_000)
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .padding(16.dp)
    ) {
        when {
            !hasPermission -> PermissionPart(onOpenSettings)
            !paired -> PairPart(serverUrl, status, busy, onPair)
            else -> DashboardPart(
                serverUrl = serverUrl,
                limitHours = limitHours,
                status = status,
                usage = usage,
                vpnController = vpnController,
                onHeartbeat = onHeartbeat,
                onUnpair = onUnpair
            )
        }
    }
}

@Composable
fun PermissionPart(onOpenSettings: () -> Unit) {
    Text("Cần cấp quyền", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    Text("Ứng dụng cần quyền truy cập dữ liệu sử dụng để thống kê thời gian dùng máy.")
    Spacer(Modifier.height(16.dp))
    Button(onClick = onOpenSettings) { Text("Mở Cài đặt để cấp quyền") }
}

@Composable
fun PairPart(
    serverUrl: String,
    status: String,
    busy: Boolean,
    onPair: (String, String) -> Unit
) {
    var urlInput by remember { mutableStateOf(serverUrl) }
    var pinInput by remember { mutableStateOf("") }

    Text("Ghép nối với phụ huynh", style = MaterialTheme.typography.headlineSmall)
    Spacer(Modifier.height(8.dp))
    Text("Nhập mã PIN 6 số hiển thị trên web của phụ huynh.")
    Spacer(Modifier.height(16.dp))

    OutlinedTextField(
        value = urlInput,
        onValueChange = { urlInput = it },
        label = { Text("Địa chỉ server") },
        singleLine = true,
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = pinInput,
        onValueChange = { pinInput = it.filter { c -> c.isDigit() }.take(6) },
        label = { Text("Mã PIN 6 số") },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        modifier = Modifier.fillMaxWidth()
    )
    Spacer(Modifier.height(16.dp))
    Button(
        onClick = { onPair(urlInput, pinInput) },
        enabled = !busy && pinInput.length == 6 && urlInput.isNotBlank()
    ) {
        Text(if (busy) "Đang kết nối..." else "Kết nối")
    }
    if (status.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(status)
    }
}

@Composable
fun DashboardPart(
    serverUrl: String,
    limitHours: Int,
    status: String,
    usage: List<AppUsage>,
    vpnController: VpnController,
    onHeartbeat: () -> Unit,
    onUnpair: () -> Unit
) {
    val total = usage.sumOf { it.totalMs }
    LazyColumn(modifier = Modifier.fillMaxSize()) {
        item {
            Text(
                "Hôm nay: ${UsageRepository.formatDuration(total)} / ${limitHours}h",
                style = MaterialTheme.typography.headlineSmall
            )
            Spacer(Modifier.height(4.dp))
            Text("Server: $serverUrl", style = MaterialTheme.typography.bodySmall)
            if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodySmall)
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onHeartbeat) { Text("Gửi ngay") }
                OutlinedButton(onClick = onUnpair) { Text("Hủy ghép nối") }
            }
            Spacer(Modifier.height(12.dp))
        }
        item {
            VpnDashboardSection(controller = vpnController)
            Spacer(Modifier.height(12.dp))
        }
        items(usage) { app ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(app.appName)
                Text(UsageRepository.formatDuration(app.totalMs))
            }
        }
    }
}