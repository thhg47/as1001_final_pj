package com.example.parentalcontrol.vpn

import com.example.parentalcontrol.dns.BackendConfigSnapshot
import com.example.parentalcontrol.dns.DnsBackendBridge
import com.example.parentalcontrol.dns.DnsBlockMode
import com.example.parentalcontrol.dns.DnsDecision
import com.example.parentalcontrol.dns.DnsEvaluation
import com.example.parentalcontrol.dns.DnsPolicyEngine
import com.example.parentalcontrol.dns.ParsedDnsQuery
import com.example.parentalcontrol.dns.RuleSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * Một dòng nhật ký truy vấn DNS hiển thị trên giao diện.
 */
data class DnsLogEntry(
    val id: Long,
    val timeLabel: String,
    val domain: String,
    val qType: String,
    val decision: DnsDecision,
    val source: RuleSource,
    val reportedToBackend: Boolean = false
)

/**
 * Trạng thái tổng hợp cho [com.example.parentalcontrol.ui.vpn.VpnDashboardSection].
 */
data class VpnUiState(
    val isRunning: Boolean = false,
    val isSyncing: Boolean = false,
    val upstreamDns: String = "1.1.1.3",
    val blockMode: DnsBlockMode = DnsBlockMode.NXDOMAIN,
    val totalQueries: Int = 0,
    val blockedCount: Int = 0,
    val warnedCount: Int = 0,
    val activeRuleCount: Int = 0,
    val manualBlockedDomains: List<String> = emptyList(),
    val recentLogs: List<DnsLogEntry> = emptyList(),
    val backendConnected: Boolean = false,
    val lastSyncLabel: String? = null,
    val isPrivateDnsActive: Boolean = false,
    val statusMessage: String? = null,
    val lastError: String? = null
)

/**
 * Runtime dùng chung giữa [DnsVpnService] (background) và [VpnController] (UI),
 * đảm bảo không mất trạng thái khi xoay màn hình hoặc đóng/mở lại Activity.
 */
object VpnRuntime {

    private const val MAX_RECENT_LOGS = 50

    val policyEngine = DnsPolicyEngine()
    val backendBridge = DnsBackendBridge()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val logIdGen = AtomicLong(1L)

    private val _uiState = MutableStateFlow(
        VpnUiState(
            activeRuleCount = policyEngine.getAllActiveBlockedDomains().size,
            manualBlockedDomains = policyEngine.getManualBlockedDomains()
        )
    )
    val uiState: StateFlow<VpnUiState> = _uiState.asStateFlow()

    fun setVpnRunning(running: Boolean, message: String? = null) {
        _uiState.update { state ->
            state.copy(
                isRunning = running,
                statusMessage = message ?: state.statusMessage,
                lastError = if (running) null else state.lastError
            )
        }
    }

    fun setPrivateDnsActive(active: Boolean) {
        _uiState.update { it.copy(isPrivateDnsActive = active) }
    }

    fun setError(message: String?) {
        _uiState.update { it.copy(lastError = message) }
    }

    fun setBlockMode(mode: DnsBlockMode) {
        _uiState.update { it.copy(blockMode = mode) }
    }

    fun setUpstreamDns(upstream: String) {
        val clean = upstream.trim().ifEmpty { "1.1.1.3" }
        _uiState.update { it.copy(upstreamDns = clean) }
    }

    fun refreshRuleSummary() {
        _uiState.update {
            it.copy(
                activeRuleCount = policyEngine.getAllActiveBlockedDomains().size,
                manualBlockedDomains = policyEngine.getManualBlockedDomains()
            )
        }
    }

    fun clearBackendConnection() {
        policyEngine.updateBackendConfig(BackendConfigSnapshot())
        _uiState.update {
            it.copy(
                isSyncing = false,
                backendConnected = false,
                lastSyncLabel = null,
                activeRuleCount = policyEngine.getAllActiveBlockedDomains().size
            )
        }
    }

    fun clearLogs() {
        policyEngine.clearDebounceHistory()
        _uiState.update {
            it.copy(
                recentLogs = emptyList(),
                totalQueries = 0,
                blockedCount = 0,
                warnedCount = 0
            )
        }
    }

    /**
     * Đồng bộ cấu hình từ Backend (`/api/v1/device/config` hoặc `/api/v1/device/heartbeat`).
     */
    fun syncBackend(useHeartbeat: Boolean = false, screenTimeMinutes: Int = 0) {
        if (backendBridge.deviceToken.isBlank()) return
        scope.launch {
            _uiState.update { it.copy(isSyncing = true) }
            val result: Result<BackendConfigSnapshot> = if (useHeartbeat) {
                backendBridge.sendHeartbeat(screenTimeMinutes)
            } else {
                backendBridge.fetchConfig()
            }

            result.onSuccess { snapshot ->
                policyEngine.updateBackendConfig(snapshot)
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        backendConnected = true,
                        lastSyncLabel = formatNowTime(),
                        activeRuleCount = policyEngine.getAllActiveBlockedDomains().size,
                        manualBlockedDomains = policyEngine.getManualBlockedDomains(),
                        lastError = null
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isSyncing = false,
                        backendConnected = false,
                        statusMessage = "Chạy chế độ cục bộ (chưa kết nối Backend: ${err.message ?: "offline"})"
                    )
                }
            }
        }
    }

    /**
     * Ghi nhận kết quả lọc một truy vấn DNS thật từ [TunPacketHandler].
     */
    fun onDnsPacketEvaluated(query: ParsedDnsQuery, evaluation: DnsEvaluation) {
        recordEvaluation(
            domain = evaluation.normalizedDomain,
            qTypeName = query.qTypeName,
            evaluation = evaluation
        )
    }

    /**
     * Kiểm tra nhanh một tên miền ngay từ ô test trên UI (không cần chờ trình duyệt gửi DNS).
     */
    fun testDomainFromUi(rawDomain: String): DnsEvaluation? {
        val trimmed = rawDomain.trim()
        if (trimmed.isEmpty()) return null

        // Cho phép test ngay cả trong cửa sổ debounce bằng cách kiểm tra rồi ghi log test
        val evaluation = policyEngine.evaluate(trimmed)
        if (evaluation.normalizedDomain.isEmpty()) return null

        val forcedLogEval = if (evaluation.shouldRecordLog) {
            evaluation
        } else {
            evaluation.copy(
                shouldRecordLog = true,
                shouldNotifyBackend = evaluation.decision != DnsDecision.ALLOW
            )
        }
        recordEvaluation(
            domain = forcedLogEval.normalizedDomain,
            qTypeName = "TEST",
            evaluation = forcedLogEval
        )
        return forcedLogEval
    }

    private fun recordEvaluation(domain: String, qTypeName: String, evaluation: DnsEvaluation) {
        var createdEntryId: Long? = null

        _uiState.update { state ->
            val nextTotal = state.totalQueries + 1
            val nextBlocked = state.blockedCount + if (evaluation.decision == DnsDecision.BLOCK) 1 else 0
            val nextWarned = state.warnedCount + if (evaluation.decision == DnsDecision.WARN) 1 else 0

            val updatedLogs = if (evaluation.shouldRecordLog) {
                val entryId = logIdGen.getAndIncrement()
                createdEntryId = entryId
                val entry = DnsLogEntry(
                    id = entryId,
                    timeLabel = formatNowTime(),
                    domain = domain,
                    qType = qTypeName,
                    decision = evaluation.decision,
                    source = evaluation.source,
                    reportedToBackend = false
                )
                (listOf(entry) + state.recentLogs).take(MAX_RECENT_LOGS)
            } else {
                state.recentLogs
            }

            state.copy(
                totalQueries = nextTotal,
                blockedCount = nextBlocked,
                warnedCount = nextWarned,
                recentLogs = updatedLogs
            )
        }

        val entryId = createdEntryId
        if (entryId != null && evaluation.shouldNotifyBackend && backendBridge.deviceToken.isNotBlank()) {
            scope.launch {
                val res = backendBridge.reportDnsEvent(evaluation)
                if (res.isSuccess) {
                    _uiState.update { state ->
                        state.copy(
                            backendConnected = true,
                            recentLogs = state.recentLogs.map { item ->
                                if (item.id == entryId) item.copy(reportedToBackend = true) else item
                            }
                        )
                    }
                }
            }
        }
    }

    private fun formatNowTime(): String {
        val formatter = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        return formatter.format(Date())
    }
}
