package com.example.parentalcontrol.dns

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DomainMatcherTest {

    @Test
    fun normalizeDomain_handlesUrlsPortsWildcardsAndTrailingDots() {
        assertEquals("tiktok.com", DomainMatcher.normalizeDomain("TikTok.COM."))
        assertEquals("m.facebook.com", DomainMatcher.normalizeDomain("https://m.facebook.com/watch?v=123"))
        assertEquals("example.vn", DomainMatcher.normalizeDomain("domain: *.Example.VN:8080/"))
        assertEquals("sub.site.org", DomainMatcher.normalizeDomain("  sub.site.org  "))
        assertNull(DomainMatcher.normalizeDomain("chặn đánh"))
        assertNull(DomainMatcher.normalizeDomain("localhost"))
        assertNull(DomainMatcher.normalizeDomain(""))
    }

    @Test
    fun matches_exactAndSubdomain_withoutFalsePositives() {
        assertTrue(DomainMatcher.matches("facebook.com", "facebook.com"))
        assertTrue(DomainMatcher.matches("m.facebook.com", "facebook.com"))
        assertTrue(DomainMatcher.matches("API.V2.FACEBOOK.COM.", "facebook.com"))

        // Không được khớp nhầm tên miền có hậu tố giống nhưng khác ranh giới dấu chấm
        assertFalse(DomainMatcher.matches("notfacebook.com", "facebook.com"))
        assertFalse(DomainMatcher.matches("facebook.com.evil.org", "facebook.com"))
        assertFalse(DomainMatcher.matches("google.com", "facebook.com"))
    }

    @Test
    fun findMatchingRule_prefersMostSpecificSubdomainRule() {
        val rules = mapOf(
            "example.com" to "root-rule",
            "ads.example.com" to "sub-rule"
        )
        val hitSub = DomainMatcher.findMatchingRule("cdn.ads.example.com", rules)
        assertEquals("ads.example.com" to "sub-rule", hitSub)

        val hitRoot = DomainMatcher.findMatchingRule("www.example.com", rules)
        assertEquals("example.com" to "root-rule", hitRoot)

        assertNull(DomainMatcher.findMatchingRule("other-example.com", rules))
    }
}
