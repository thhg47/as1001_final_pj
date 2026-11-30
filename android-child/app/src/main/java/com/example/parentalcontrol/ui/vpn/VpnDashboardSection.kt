package com.example.parentalcontrol.ui.vpn

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.parentalcontrol.dns.DnsDecision
import com.example.parentalcontrol.dns.RuleSource
import com.example.parentalcontrol.vpn.DnsLogEntry
import com.example.parentalcontrol.vpn.VpnController
import com.example.parentalcontrol.vpn.VpnUiState

private val Slate900 = Color(0xFF0F172A)
private val Slate700 = Color(0xFF334155)
private val Slate500 = Color(0xFF64748B)
private val Slate200 = Color(0xFFE2E8F0)
private val Slate50 = Color(0xFFF8FAFC)
private val Blue600 = Color(0xFF2563EB)
private val Emerald600 = Color(0xFF059669)
private val Emerald100 = Color(0xFFD1FAE5)
private val Amber700 = Color(0xFFB45309)
private val Amber100 = Color(0xFFFEF3C7)
private val Red600 = Color(0xFFDC2626)
private val Red100 = Color(0xFFFEE2E2)

/**
 * Thành phần giao diện Jetpack Compose để nhúng trực tiếp vào màn hình chính của app trẻ em.
 * Không sử dụng nested LazyColumn nên có thể đặt an toàn bên trong `Column(verticalScroll)` hoặc `LazyColumn`.
 */
@Composable
fun VpnDashboardSection(
    controller: VpnController,
    modifier: Modifier = Modifier
) {
    val state by controller.uiState.collectAsState()

    VpnDashboardContent(
        state = state,
        onToggleVpn = { controller.toggleVpn() },
        onSyncBackend = { controller.syncBackendNow() },
        onAddBlockedDomain = { controller.addManualBlockedDomain(it) },
        onRemoveBlockedDomain = { controller.removeManualBlockedDomain(it) },
        onTestDomain = { controller.testDomain(it) },
        onClearLogs = { controller.clearLogs() },
        modifier = modifier
    )
}

@Composable
private fun VpnDashboardContent(
    state: VpnUiState,
    onToggleVpn: () -> Unit,
    onSyncBackend: () -> Unit,
    onAddBlockedDomain: (String) -> Boolean,
    onRemoveBlockedDomain: (String) -> Unit,
    onTestDomain: (String) -> Boolean,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var domainInput by remember { mutableStateOf("") }
    var inputError by remember { mutableStateOf<String?>(null) }

    Card(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        border = BorderStroke(1.dp, Slate200),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Header bật/tắt VPN
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(40.dp)
                            .clip(CircleShape)
                            .background(if (state.isRunning) Emerald100 else Slate50),
                        contentAlignment = Alignment.Center
                    ) {
                        ShieldIcon(
                            tint = if (state.isRunning) Emerald600 else Slate500,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Bảo vệ DNS (Local VPN)",
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Bold,
                                color = Slate900
                            )
                            StatusPill(
                                text = if (state.isRunning) "Đang bật" else "Đang tắt",
                                bg = if (state.isRunning) Emerald100 else Slate50,
                                fg = if (state.isRunning) Emerald600 else Slate500
                            )
                        }
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = buildSubtitleText(state),
                            fontSize = 12.sp,
                            color = Slate500,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                Switch(
                    checked = state.isRunning,
                    onCheckedChange = { onToggleVpn() },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Emerald600,
                        uncheckedThumbColor = Color.White,
                        uncheckedTrackColor = Color(0xFFCBD5E1)
                    )
                )
            }

            // Cảnh báo Private DNS / Lỗi nếu có
            if (state.isPrivateDnsActive) {
                BannerNotice(
                    text = "Thiết bị đang bật Private DNS (DoT). Hãy chuyển Private DNS sang Tắt trong Cài đặt mạng nếu trình duyệt bỏ qua bộ lọc.",
                    bg = Amber100,
                    fg = Amber700
                )
            }
            if (!state.lastError.isNullOrBlank()) {
                BannerNotice(
                    text = state.lastError,
                    bg = Red100,
                    fg = Red600
                )
            }

            // 2. Thống kê nhanh (Đã chặn / Tổng truy vấn / Quy tắc)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricBox(
                    label = "Đã chặn",
                    value = state.blockedCount.toString(),
                    valueColor = Red600,
                    modifier = Modifier.weight(1f)
                )
                MetricBox(
                    label = "Truy vấn DNS",
                    value = state.totalQueries.toString(),
                    valueColor = Blue600,
                    modifier = Modifier.weight(1f)
                )
                MetricBox(
                    label = "Quy tắc chặn",
                    value = state.activeRuleCount.toString(),
                    valueColor = Slate900,
                    modifier = Modifier.weight(1f)
                )
            }

            // Thanh trạng thái đồng bộ backend
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                val syncInfo = when {
                    state.isSyncing -> "Đang đồng bộ quy tắc từ Backend..."
                    state.backendConnected && state.lastSyncLabel != null ->
                        "Backend đã đồng bộ lúc ${state.lastSyncLabel}"
                    else -> "Chế độ cục bộ (chưa đồng bộ Backend)"
                }
                Text(
                    text = syncInfo,
                    fontSize = 11.sp,
                    color = if (state.backendConnected) Emerald600 else Slate500,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = onSyncBackend,
                    enabled = !state.isSyncing,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                ) {
                    Text("↻ Đồng bộ", fontSize = 12.sp)
                }
            }

            ThinDivider()

            // 3. Ô nhập domain test nhanh
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Kiểm tra & chặn nhanh tên miền",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Slate900
                )

                OutlinedTextField(
                    value = domainInput,
                    onValueChange = {
                        domainInput = it
                        inputError = null
                    },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Ví dụ: tiktok.com hoặc test-block.vn", fontSize = 13.sp) },
                    isError = inputError != null,
                    supportingText = inputError?.let { err ->
                        { Text(err, fontSize = 11.sp, color = Red600) }
                    },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Uri,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(
                        onDone = {
                            if (onAddBlockedDomain(domainInput)) {
                                domainInput = ""
                                inputError = null
                            } else {
                                inputError = "Tên miền chưa hợp lệ (vd: example.com)"
                            }
                        }
                    ),
                    shape = RoundedCornerShape(10.dp)
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            if (onAddBlockedDomain(domainInput)) {
                                domainInput = ""
                                inputError = null
                            } else {
                                inputError = "Tên miền chưa hợp lệ (vd: example.com)"
                            }
                        },
                        modifier = Modifier.weight(1f),
                        shape = RoundedCornerShape(10.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Slate900),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text("+ Thêm chặn & Test", fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = {
                            if (onTestDomain(domainInput)) {
                                inputError = null
                            } else {
                                inputError = "Tên miền chưa hợp lệ (vd: example.com)"
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Slate200),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp)
                    ) {
                        Text("Test quy tắc", fontSize = 12.sp, color = Slate700)
                    }
                }

                // Chips các domain đang chặn thử thủ công
                if (state.manualBlockedDomains.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        state.manualBlockedDomains.forEach { domain ->
                            Surface(
                                shape = RoundedCornerShape(20.dp),
                                color = Red100,
                                border = BorderStroke(1.dp, Color(0xFFFCA5A5))
                            ) {
                                Row(
                                    modifier = Modifier
                                        .clickable { onRemoveBlockedDomain(domain) }
                                        .padding(horizontal = 10.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Text(
                                        text = domain,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = Red600
                                    )
                                    Text(
                                        text = "×",
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Red600
                                    )
                                }
                            }
                        }
                    }
                }
            }

            ThinDivider()

            // 4. Danh sách log DNS gần đây
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "Nhật ký DNS gần đây",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Slate900
                    )
                    if (state.recentLogs.isNotEmpty()) {
                        TextButton(
                            onClick = onClearLogs,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Xóa log", fontSize = 11.sp, color = Slate500)
                        }
                    }
                }

                if (state.recentLogs.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Slate50)
                            .padding(vertical = 16.dp, horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Chưa có truy vấn DNS nào được ghi nhận. Bật VPN hoặc nhập tên miền ở trên để kiểm tra.",
                            fontSize = 12.sp,
                            color = Slate500
                        )
                    }
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(Slate50)
                            .padding(horizontal = 10.dp, vertical = 6.dp)
                    ) {
                        val visibleLogs = state.recentLogs.take(10)
                        visibleLogs.forEachIndexed { index, item ->
                            DnsLogRow(item = item)
                            if (index < visibleLogs.lastIndex) {
                                ThinDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DnsLogRow(item: DnsLogEntry) {
    val (badgeText, badgeBg, badgeFg) = when (item.decision) {
        DnsDecision.BLOCK -> Triple("CHẶN", Red100, Red600)
        DnsDecision.WARN -> Triple("CẢNH BÁO", Amber100, Amber700)
        DnsDecision.ALLOW -> Triple("CHO PHÉP", Emerald100, Emerald600)
    }

    val sourceLabel = when (item.source) {
        RuleSource.MANUAL_TEST -> "Test nhanh"
        RuleSource.BACKEND_RULE -> "Quy tắc PH"
        RuleSource.DEFAULT_BLOCKLIST -> "Blocklist"
        RuleSource.NONE -> "Hợp lệ"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.domain,
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = Slate900,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            val backendTag = if (item.reportedToBackend) " • Đã gửi Backend" else ""
            Text(
                text = "${item.timeLabel} • ${item.qType} • $sourceLabel$backendTag",
                fontSize = 11.sp,
                color = Slate500,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        StatusPill(text = badgeText, bg = badgeBg, fg = badgeFg)
    }
}

@Composable
private fun MetricBox(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(Slate50)
            .padding(horizontal = 10.dp, vertical = 10.dp)
    ) {
        Text(text = label, fontSize = 11.sp, color = Slate500, maxLines = 1)
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = value,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            color = valueColor
        )
    }
}

@Composable
private fun StatusPill(text: String, bg: Color, fg: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 8.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg
        )
    }
}

@Composable
private fun BannerNotice(text: String, bg: Color, fg: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(bg)
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Box(
            modifier = Modifier
                .size(18.dp)
                .clip(CircleShape)
                .background(fg),
            contentAlignment = Alignment.Center
        ) {
            Text("!", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White)
        }
        Text(
            text = text,
            fontSize = 11.sp,
            color = fg,
            lineHeight = 15.sp
        )
    }
}

@Composable
private fun ShieldIcon(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val shield = Path().apply {
            moveTo(w * 0.50f, h * 0.08f)
            lineTo(w * 0.86f, h * 0.22f)
            lineTo(w * 0.86f, h * 0.50f)
            cubicTo(w * 0.86f, h * 0.74f, w * 0.68f, h * 0.88f, w * 0.50f, h * 0.94f)
            cubicTo(w * 0.32f, h * 0.88f, w * 0.14f, h * 0.74f, w * 0.14f, h * 0.50f)
            lineTo(w * 0.14f, h * 0.22f)
            close()
        }
        drawPath(path = shield, color = tint, style = stroke)
        drawRoundRect(
            color = tint,
            topLeft = Offset(w * 0.37f, h * 0.44f),
            size = Size(w * 0.26f, h * 0.22f),
            cornerRadius = CornerRadius(w * 0.05f, w * 0.05f)
        )
    }
}

@Composable
private fun ThinDivider() {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(Slate200)
    )
}

private fun buildSubtitleText(state: VpnUiState): String {
    if (!state.statusMessage.isNullOrBlank()) return state.statusMessage
    val modeText = state.blockMode.name
    return "Upstream: ${state.upstreamDns} • Chế độ chặn: $modeText"
}
