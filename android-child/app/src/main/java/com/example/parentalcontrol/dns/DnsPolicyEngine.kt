package com.example.parentalcontrol.dns

/**
 * Quyết định xử lý một truy vấn DNS.
 */
enum class DnsDecision {
    /** Cho phép phân giải qua upstream DNS. */
    ALLOW,

    /** Cho phép phân giải nhưng ghi cảnh báo và báo về backend nếu bật warnNotify. */
    WARN,

    /** Chặn ngay tại local (NXDOMAIN hoặc 0.0.0.0 / ::) và báo cảnh báo về backend. */
    BLOCK
}

/**
 * Nguồn quy tắc đã khớp với tên miền.
 */
enum class RuleSource {
    NONE,
    DEFAULT_BLOCKLIST,
    BACKEND_RULE,
    MANUAL_TEST
}

/**
 * Quy tắc tên miền được ánh xạ từ backend hoặc danh sách cục bộ.
 */
data class DomainRule(
    val normalizedDomain: String,
    val level: String, // "Danger" hoặc "Warning"
    val rawKeyword: String,
    val source: RuleSource
)

/**
 * Cấu hình đồng bộ từ API `/api/v1/device/config` và `/api/v1/device/heartbeat`.
 */
data class BackendConfigSnapshot(
    val dailyLimitHours: Int = 3,
    val blockDanger: Boolean = true,
    val warnNotify: Boolean = true,
    val dangerThreshold: Double = 0.75,
    val rawRules: List<BackendRuleItem> = emptyList()
)

data class BackendRuleItem(
    val id: Long,
    val keyword: String,
    val level: String
)

/**
 * Kết quả đánh giá một truy vấn DNS từ [DnsPolicyEngine].
 */
data class DnsEvaluation(
    val normalizedDomain: String,
    val decision: DnsDecision,
    val source: RuleSource,
    val matchedRule: DomainRule?,
    val shouldRecordLog: Boolean,
    val shouldNotifyBackend: Boolean
)

/**
 * Bộ máy quyết định chính sách lọc DNS:
 * - Hợp nhất danh sách chặn mặc định, quy tắc đồng bộ từ Backend, và danh sách test nhanh từ UI.
 * - Hỗ trợ khớp chính xác + subdomain qua [DomainMatcher].
 * - Chống spam log và cảnh báo backend bằng cơ chế debounce (mặc định 15 giây / domain + quyết định).
 */
class DnsPolicyEngine(
    private val debounceWindowMs: Long = DEFAULT_DEBOUNCE_WINDOW_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    includeDefaultBlocklist: Boolean = true
) {
    private val lock = Any()

    private val defaultRules = LinkedHashMap<String, DomainRule>()
    private val backendRules = LinkedHashMap<String, DomainRule>()
    private val manualBlockedRules = LinkedHashMap<String, DomainRule>()

    private var blockDanger: Boolean = true
    private var warnNotify: Boolean = true
    private var dailyLimitHours: Int = 3

    // Theo dõi mốc thời gian log gần nhất theo "<decision>:<normalizedDomain>" để chống spam
    private val lastLoggedAtMs = HashMap<String, Long>()

    init {
        if (includeDefaultBlocklist) {
            DEFAULT_DANGER_DOMAINS.forEach { domain ->
                DomainMatcher.normalizeDomain(domain)?.let { norm ->
                    defaultRules[norm] = DomainRule(
                        normalizedDomain = norm,
                        level = LEVEL_DANGER,
                        rawKeyword = norm,
                        source = RuleSource.DEFAULT_BLOCKLIST
                    )
                }
            }
        }
    }

    /**
     * Cập nhật cấu hình & quy tắc mới nhất nhận từ `/api/v1/device/config` hoặc `/api/v1/device/heartbeat`.
     * Tự động trích xuất các quy tắc có dạng tên miền (vd: `domain:tiktok.com`, `tiktok.com`, `https://...`).
     */
    fun updateBackendConfig(snapshot: BackendConfigSnapshot) {
        synchronized(lock) {
            blockDanger = snapshot.blockDanger
            warnNotify = snapshot.warnNotify
            dailyLimitHours = snapshot.dailyLimitHours

            backendRules.clear()
            for (item in snapshot.rawRules) {
                val extracted = extractDomainFromRuleKeyword(item.keyword) ?: continue
                val level = if (item.level.equals(LEVEL_WARNING, ignoreCase = true)) {
                    LEVEL_WARNING
                } else {
                    LEVEL_DANGER
                }
                val existing = backendRules[extracted]
                // Nếu trùng domain ở nhiều rule, ưu tiên Danger hơn Warning
                if (existing == null || level == LEVEL_DANGER) {
                    backendRules[extracted] = DomainRule(
                        normalizedDomain = extracted,
                        level = level,
                        rawKeyword = item.keyword,
                        source = RuleSource.BACKEND_RULE
                    )
                }
            }
        }
    }

    /**
     * Thêm nhanh một tên miền vào danh sách chặn thủ công (dùng cho ô test nhanh trên UI).
     */
    fun addManualBlockedDomain(rawDomain: String): String? {
        val norm = DomainMatcher.normalizeDomain(rawDomain) ?: return null
        synchronized(lock) {
            manualBlockedRules[norm] = DomainRule(
                normalizedDomain = norm,
                level = LEVEL_DANGER,
                rawKeyword = norm,
                source = RuleSource.MANUAL_TEST
            )
        }
        return norm
    }

    /**
     * Gỡ bỏ tên miền khỏi danh sách chặn thủ công.
     */
    fun removeManualBlockedDomain(rawDomain: String): Boolean {
        val norm = DomainMatcher.normalizeDomain(rawDomain) ?: return false
        synchronized(lock) {
            return manualBlockedRules.remove(norm) != null
        }
    }

    fun getManualBlockedDomains(): List<String> = synchronized(lock) {
        manualBlockedRules.keys.toList()
    }

    fun getAllActiveBlockedDomains(): List<DomainRule> = synchronized(lock) {
        val combined = LinkedHashMap<String, DomainRule>()
        combined.putAll(defaultRules)
        combined.putAll(backendRules)
        combined.putAll(manualBlockedRules)
        combined.values.toList()
    }

    fun clearDebounceHistory() {
        synchronized(lock) {
            lastLoggedAtMs.clear()
        }
    }

    /**
     * Đánh giá tên miền truy vấn DNS.
     *
     * Thứ tự ưu tiên:
     * 1. Danh sách test nhanh trên UI (`MANUAL_TEST`) -> luôn `BLOCK`
     * 2. Quy tắc đồng bộ từ Backend (`BACKEND_RULE`) -> `Danger` thành `BLOCK` (nếu `blockDanger = true`, ngược lại `WARN`); `Warning` thành `WARN`
     * 3. Danh sách nguy hiểm mặc định (`DEFAULT_BLOCKLIST`) -> `BLOCK` (nếu `blockDanger = true`, ngược lại `WARN`)
     */
    fun evaluate(rawDomain: String): DnsEvaluation {
        val normalized = DomainMatcher.normalizeDomain(rawDomain)
            ?: return DnsEvaluation(
                normalizedDomain = rawDomain.trim().lowercase(),
                decision = DnsDecision.ALLOW,
                source = RuleSource.NONE,
                matchedRule = null,
                shouldRecordLog = false,
                shouldNotifyBackend = false
            )

        synchronized(lock) {
            val manualHit = DomainMatcher.findMatchingRule(normalized, manualBlockedRules)?.second
            val backendHit = if (manualHit == null) {
                DomainMatcher.findMatchingRule(normalized, backendRules)?.second
            } else {
                null
            }
            val defaultHit = if (manualHit == null && backendHit == null) {
                DomainMatcher.findMatchingRule(normalized, defaultRules)?.second
            } else {
                null
            }

            val hit = manualHit ?: backendHit ?: defaultHit
            val decision = when {
                hit == null -> DnsDecision.ALLOW
                hit.source == RuleSource.MANUAL_TEST -> DnsDecision.BLOCK
                hit.level == LEVEL_DANGER -> if (blockDanger) DnsDecision.BLOCK else DnsDecision.WARN
                hit.level == LEVEL_WARNING -> DnsDecision.WARN
                else -> DnsDecision.ALLOW
            }

            val now = clockMs()
            val debounceKey = "${decision.name}:$normalized"
            val lastSeen = lastLoggedAtMs[debounceKey]
            val shouldLog = lastSeen == null || (now - lastSeen) >= debounceWindowMs
            if (shouldLog) {
                lastLoggedAtMs[debounceKey] = now
                pruneExpiredDebounceEntries(now)
            }

            val shouldNotifyBackend = shouldLog && (
                decision == DnsDecision.BLOCK ||
                    (decision == DnsDecision.WARN && warnNotify)
                )

            return DnsEvaluation(
                normalizedDomain = normalized,
                decision = decision,
                source = hit?.source ?: RuleSource.NONE,
                matchedRule = hit,
                shouldRecordLog = shouldLog,
                shouldNotifyBackend = shouldNotifyBackend
            )
        }
    }

    private fun pruneExpiredDebounceEntries(now: Long) {
        if (lastLoggedAtMs.size <= 512) return
        val iterator = lastLoggedAtMs.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value >= debounceWindowMs) {
                iterator.remove()
            }
        }
    }

    companion object {
        const val DEFAULT_DEBOUNCE_WINDOW_MS = 15_000L
        const val LEVEL_DANGER = "Danger"
        const val LEVEL_WARNING = "Warning"

        /**
         * Trích xuất tên miền từ quy tắc backend:
         * - Nhận các rule có tiền tố `domain:` (vd: `domain:tiktok.com`)
         * - Hoặc URL (vd: `https://sub.example.com/abc`)
         * - Hoặc rule viết thẳng dưới dạng hostname không chứa khoảng trắng (vd: `tiktok.com`)
         * Các rule từ khóa văn bản thuần (vd: `chặn đánh`, `đồ ngu`) trả về `null`.
         */
        fun extractDomainFromRuleKeyword(keyword: String): String? {
            val trimmed = keyword.trim()
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
            val hasExplicitPrefix = trimmed.lowercase().startsWith("domain:") ||
                trimmed.contains("://")
            return DomainMatcher.normalizeDomain(trimmed, allowUnderscore = hasExplicitPrefix)
        }

        /**
         * Danh sách tên miền mẫu có hại/cờ bạc/18+ dùng mặc định khi chưa đồng bộ kịp từ phụ huynh.
         */
        val DEFAULT_DANGER_DOMAINS: List<String> = listOf(
            "pornhub.com",
            "xvideos.com",
            "xnxx.com",
            "xhamster.com",
            "redtube.com",
            "onlyfans.com",
            "1xbet.com",
            "bet365.com",
            "fun88.com",
            "w88.com",
            "kubet.com",
            "go88.com",
            "sunwin.com",
            "rikvip.com",
            "phishing-test.local",
            "malware-test.local"
        )
    }
}
