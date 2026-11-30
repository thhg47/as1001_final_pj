package com.example.parentalcontrol.dns

import java.net.IDN
import java.util.Locale

/**
 * Chuẩn hóa tên miền và kiểm tra khớp chính xác (exact) hoặc tên miền con (subdomain).
 *
 * Ví dụ: rule "facebook.com" sẽ khớp "facebook.com", "m.facebook.com", "www.facebook.com."
 * nhưng KHÔNG khớp "notfacebook.com" hay "facebook.com.evil.org".
 */
object DomainMatcher {

    private val HOSTNAME_LABEL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val DNS_QUERY_LABEL_REGEX = Regex("^[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?$")

    /**
     * Chuẩn hóa input (có thể kèm scheme http/https, đường dẫn, cổng, khoảng trắng, dấu chấm cuối)
     * về tên miền ASCII/lowercase dạng chuẩn, hoặc `null` nếu không hợp lệ.
     */
    fun normalizeDomain(raw: String, allowUnderscore: Boolean = true): String? {
        var value = raw.trim().lowercase(Locale.ROOT)
        if (value.isEmpty()) return null

        // Cho phép người dùng/phụ huynh nhập tiền tố "domain:" hoặc URL đầy đủ
        if (value.startsWith("domain:")) {
            value = value.removePrefix("domain:").trim()
        }
        val schemeIdx = value.indexOf("://")
        if (schemeIdx >= 0) {
            value = value.substring(schemeIdx + 3)
        }
        // Cắt path, query, fragment
        val slashIdx = value.indexOfAny(charArrayOf('/', '?', '#'))
        if (slashIdx >= 0) {
            value = value.substring(0, slashIdx)
        }
        // Cắt userinfo nếu có (user:pass@host)
        val atIdx = value.lastIndexOf('@')
        if (atIdx >= 0) {
            value = value.substring(atIdx + 1)
        }
        // Cắt port nếu có (chỉ với host:port, bỏ qua địa chỉ IPv6)
        val colonIdx = value.lastIndexOf(':')
        if (colonIdx > 0 && value.indexOf(':') == colonIdx) {
            value = value.substring(0, colonIdx)
        }
        // Bỏ wildcard "*." nếu nhập dạng "*.example.com"
        if (value.startsWith("*.")) {
            value = value.removePrefix("*.")
        }
        // Bỏ các dấu chấm thừa ở đầu/cuối
        value = value.trim('.')
        if (value.isEmpty() || value.length > 253) return null

        val ascii = try {
            IDN.toASCII(value, IDN.ALLOW_UNASSIGNED).lowercase(Locale.ROOT)
        } catch (_: IllegalArgumentException) {
            return null
        }

        if (!isValidHostname(ascii, allowUnderscore = allowUnderscore)) return null
        return ascii
    }

    /**
     * Kiểm tra chuỗi thuần có dạng hostname hợp lệ (có ít nhất 2 nhãn phân tách bằng dấu chấm).
     */
    fun isValidHostname(host: String, allowUnderscore: Boolean = false): Boolean {
        if (host.isEmpty() || host.length > 253) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        val regex = if (allowUnderscore) DNS_QUERY_LABEL_REGEX else HOSTNAME_LABEL_REGEX
        return labels.all { label ->
            label.isNotEmpty() && label.length <= 63 && regex.matches(label)
        }
    }

    /**
     * Trả về `true` nếu [candidateDomain] khớp chính xác hoặc là subdomain của [ruleDomain].
     * Cả hai tham số đều được chuẩn hóa trước khi so sánh.
     */
    fun matches(candidateDomain: String, ruleDomain: String): Boolean {
        val candidate = normalizeDomain(candidateDomain) ?: return false
        val rule = normalizeDomain(ruleDomain) ?: return false
        return matchesNormalized(candidate, rule)
    }

    /**
     * Phiên bản tối ưu cho hot-path sau khi cả hai chuỗi đã được chuẩn hóa lowercase không có dấu chấm cuối.
     */
    fun matchesNormalized(normalizedCandidate: String, normalizedRule: String): Boolean {
        if (normalizedCandidate == normalizedRule) return true
        return normalizedCandidate.length > normalizedRule.length &&
            normalizedCandidate.endsWith(normalizedRule) &&
            normalizedCandidate[normalizedCandidate.length - normalizedRule.length - 1] == '.'
    }

    /**
     * Tìm rule khớp nhất (ưu tiên khớp chính xác hoặc rule cụ thể dài nhất) trong [rules].
     * Hỗ trợ tra cứu nhanh theo từng hậu tố nhãn (suffix lookup) với độ phức tạp O(số nhãn).
     */
    fun <T> findMatchingRule(candidateDomain: String, rulesByNormalizedDomain: Map<String, T>): Pair<String, T>? {
        val normalized = normalizeDomain(candidateDomain) ?: return null
        var current: String = normalized
        while (true) {
            val hit = rulesByNormalizedDomain[current]
            if (hit != null) {
                return current to hit
            }
            val dotIdx = current.indexOf('.')
            if (dotIdx < 0 || dotIdx + 1 >= current.length) break
            current = current.substring(dotIdx + 1)
        }
        return null
    }
}
