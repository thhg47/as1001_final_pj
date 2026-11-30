package com.example.parentalcontrol.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DnsPolicyEngineTest {

    @Test
    fun updateBackendConfig_extractsDomainRulesAndIgnoresChatKeywords() {
        val engine = DnsPolicyEngine(includeDefaultBlocklist = false)
        engine.updateBackendConfig(
            BackendConfigSnapshot(
                dailyLimitHours = 3,
                blockDanger = true,
                warnNotify = true,
                dangerThreshold = 0.75,
                rawRules = listOf(
                    BackendRuleItem(1, "chặn đánh", "Danger"),
                    BackendRuleItem(2, "đồ ngu", "Warning"),
                    BackendRuleItem(3, "domain:tiktok.com", "Danger"),
                    BackendRuleItem(4, "reddit.com", "Warning")
                )
            )
        )

        val blocked = engine.evaluate("v16.tiktok.com")
        assertEquals(DnsDecision.BLOCK, blocked.decision)
        assertEquals(RuleSource.BACKEND_RULE, blocked.source)
        assertTrue(blocked.shouldNotifyBackend)

        val warned = engine.evaluate("old.reddit.com")
        assertEquals(DnsDecision.WARN, warned.decision)
        assertEquals(RuleSource.BACKEND_RULE, warned.source)
        assertTrue(warned.shouldNotifyBackend)

        val allowed = engine.evaluate("vnexpress.net")
        assertEquals(DnsDecision.ALLOW, allowed.decision)
        assertNull(allowed.matchedRule)
        assertFalse(allowed.shouldNotifyBackend)
    }

    @Test
    fun evaluate_respectsBlockDangerAndWarnNotifyFlags() {
        val engine = DnsPolicyEngine(includeDefaultBlocklist = false)
        engine.updateBackendConfig(
            BackendConfigSnapshot(
                blockDanger = false,
                warnNotify = false,
                rawRules = listOf(
                    BackendRuleItem(1, "domain:tiktok.com", "Danger"),
                    BackendRuleItem(2, "reddit.com", "Warning")
                )
            )
        )

        val dangerAsWarn = engine.evaluate("tiktok.com")
        assertEquals(DnsDecision.WARN, dangerAsWarn.decision)
        assertFalse(dangerAsWarn.shouldNotifyBackend)

        val warnSilent = engine.evaluate("reddit.com")
        assertEquals(DnsDecision.WARN, warnSilent.decision)
        assertFalse(warnSilent.shouldNotifyBackend)
    }

    @Test
    fun evaluate_debouncesRepeatedQueriesWithin15Seconds() {
        var nowMs = 100_000L
        val engine = DnsPolicyEngine(
            debounceWindowMs = 15_000L,
            clockMs = { nowMs },
            includeDefaultBlocklist = false
        )
        assertNotNull(engine.addManualBlockedDomain("tiktok.com"))

        // Lần 1 tại t = 100s -> ghi log & báo backend
        val first = engine.evaluate("tiktok.com")
        assertEquals(DnsDecision.BLOCK, first.decision)
        assertTrue(first.shouldRecordLog)
        assertTrue(first.shouldNotifyBackend)

        // Lần 2 tại t = 105s (trong 15s) -> vẫn BLOCK gói tin, nhưng KHÔNG spam log/backend
        nowMs = 105_000L
        val second = engine.evaluate("tiktok.com")
        assertEquals(DnsDecision.BLOCK, second.decision)
        assertFalse(second.shouldRecordLog)
        assertFalse(second.shouldNotifyBackend)

        // Subdomain khác (m.tiktok.com) tại t = 106s -> vẫn ghi log riêng vì khác domain chuẩn hóa
        nowMs = 106_000L
        val sub = engine.evaluate("m.tiktok.com")
        assertEquals(DnsDecision.BLOCK, sub.decision)
        assertTrue(sub.shouldRecordLog)

        // Sau 15s (t = 115.001s) -> tiktok.com được phép ghi log lại
        nowMs = 115_001L
        val third = engine.evaluate("tiktok.com")
        assertEquals(DnsDecision.BLOCK, third.decision)
        assertTrue(third.shouldRecordLog)
        assertTrue(third.shouldNotifyBackend)
    }

    @Test
    fun manualBlockedDomain_canBeAddedAndRemoved() {
        val engine = DnsPolicyEngine(includeDefaultBlocklist = false)
        assertEquals("game.example.vn", engine.addManualBlockedDomain("https://GAME.example.vn/play"))
        assertEquals(DnsDecision.BLOCK, engine.evaluate("sub.game.example.vn").decision)

        assertTrue(engine.removeManualBlockedDomain("game.example.vn"))
        assertEquals(DnsDecision.ALLOW, engine.evaluate("sub.game.example.vn").decision)
    }
}
