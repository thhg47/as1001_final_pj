package com.example.parentalcontrol.dns

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets

/**
 * Kết nối trực tiếp với Backend FastAPI hiện có (`backends/main.py`) qua HTTP/JSON thuần
 * (không cần thêm dependency ngoài như Retrofit/OkHttp để tránh xung đột Gradle với app nền).
 *
 * Hỗ trợ:
 * - `GET /api/v1/device/config`
 * - `POST /api/v1/device/heartbeat`
 * - `POST /api/v1/device/messages`
 */
class DnsBackendBridge(
    @Volatile var baseUrl: String = DEFAULT_EMULATOR_BASE_URL,
    @Volatile var deviceToken: String = DEFAULT_DEMO_DEVICE_TOKEN
) {

    /**
     * Cập nhật URL backend và token thiết bị (ví dụ lấy từ `EncryptedSharedPreferences`).
     */
    fun configure(baseUrl: String, deviceToken: String) {
        this.baseUrl = normalizeBaseUrl(baseUrl)
        this.deviceToken = deviceToken.trim()
    }

    /**
     * Gọi `GET /api/v1/device/config` để lấy giới hạn giờ, settings và bảng rules mới nhất.
     */
    suspend fun fetchConfig(): Result<BackendConfigSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val responseBody = executeRequest(
                method = "GET",
                path = "/device/config",
                jsonBody = null
            )
            parseConfigSnapshot(responseBody)
        }
    }

    /**
     * Gọi `POST /api/v1/device/heartbeat` báo thời gian sử dụng máy và nhận cấu hình mới nhất.
     */
    suspend fun sendHeartbeat(screenTimeMinutes: Int): Result<BackendConfigSnapshot> = withContext(Dispatchers.IO) {
        runCatching {
            val clampedMinutes = screenTimeMinutes.coerceIn(0, 1440)
            val payload = JSONObject().apply {
                put("screen_time_minutes", clampedMinutes)
            }
            val responseBody = executeRequest(
                method = "POST",
                path = "/device/heartbeat",
                jsonBody = payload.toString()
            )
            parseConfigSnapshot(responseBody)
        }
    }

    /**
     * Đẩy cảnh báo tên miền bị chặn hoặc cảnh báo về `POST /api/v1/device/messages`.
     * Backend sẽ ghi log, phân loại và tự động đẩy thông báo Telegram cho phụ huynh.
     */
    suspend fun reportDnsEvent(evaluation: DnsEvaluation): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val text = buildReportMessage(evaluation)
            val payload = JSONObject().apply {
                put("app", APP_LABEL_DNS_GUARD)
                put("text", text)
            }
            executeRequest(
                method = "POST",
                path = "/device/messages",
                jsonBody = payload.toString()
            )
            Unit
        }
    }

    private fun buildReportMessage(evaluation: DnsEvaluation): String {
        val ruleSuffix = evaluation.matchedRule?.let { " (quy tắc: ${it.rawKeyword})" } ?: ""
        return when (evaluation.decision) {
            DnsDecision.BLOCK ->
                "Đã chặn truy cập tên miền nguy hiểm: ${evaluation.normalizedDomain}$ruleSuffix"
            DnsDecision.WARN ->
                "Cảnh báo truy cập tên miền nhạy cảm: ${evaluation.normalizedDomain}$ruleSuffix"
            DnsDecision.ALLOW ->
                "Truy cập tên miền: ${evaluation.normalizedDomain}"
        }
    }

    private fun executeRequest(method: String, path: String, jsonBody: String?): String {
        val token = deviceToken.trim()
        require(token.isNotEmpty()) { "Chưa cấu hình X-Device-Token" }

        val targetUrl = "${normalizeBaseUrl(baseUrl)}$path"
        val conn = (URL(targetUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("Accept", "application/json")
            setRequestProperty("X-Device-Token", token)
            if (jsonBody != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
        }

        return try {
            if (jsonBody != null) {
                OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                    writer.write(jsonBody)
                    writer.flush()
                }
            }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else conn.errorStream
            val bodyText = if (stream != null) {
                BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { it.readText() }
            } else {
                ""
            }
            if (status !in 200..299) {
                throw IllegalStateException("HTTP $status từ $path: $bodyText")
            }
            bodyText
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        const val DEFAULT_EMULATOR_BASE_URL = "http://10.0.2.2:8080/api/v1"
        const val DEFAULT_DEMO_DEVICE_TOKEN = "demo-device-token"
        const val APP_LABEL_DNS_GUARD = "DNS Guard"
        private const val TIMEOUT_MS = 4_000

        fun normalizeBaseUrl(rawUrl: String): String {
            var trimmed = rawUrl.trim().trimEnd('/')
            if (trimmed.isEmpty()) return DEFAULT_EMULATOR_BASE_URL
            if (!trimmed.endsWith("/api/v1")) {
                trimmed = "$trimmed/api/v1"
            }
            return trimmed
        }

        internal fun parseConfigSnapshot(jsonText: String): BackendConfigSnapshot {
            val root = JSONObject(jsonText)
            val dailyLimit = root.optInt("daily_limit_hours", 3)

            val settingsObj = root.optJSONObject("settings")
            val blockDanger = settingsObj?.optBoolean("block_danger", true) ?: true
            val warnNotify = settingsObj?.optBoolean("warn_notify", true) ?: true
            val dangerThreshold = settingsObj?.optDouble("danger_threshold", 0.75) ?: 0.75

            val rulesJson = root.optJSONArray("rules") ?: JSONArray()
            val rules = ArrayList<BackendRuleItem>(rulesJson.length())
            for (i in 0 until rulesJson.length()) {
                val obj = rulesJson.optJSONObject(i) ?: continue
                val keyword = obj.optString("keyword", "").trim()
                if (keyword.isEmpty()) continue
                rules.add(
                    BackendRuleItem(
                        id = obj.optLong("id", 0L),
                        keyword = keyword,
                        level = obj.optString("level", DnsPolicyEngine.LEVEL_DANGER)
                    )
                )
            }

            return BackendConfigSnapshot(
                dailyLimitHours = dailyLimit,
                blockDanger = blockDanger,
                warnNotify = warnNotify,
                dangerThreshold = dangerThreshold,
                rawRules = rules
            )
        }
    }
}
