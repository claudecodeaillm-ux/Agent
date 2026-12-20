package com.depiy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MonoBrowserUtilsTest {

    @Test
    fun chromeUserAgentStripsWebViewTokens() {
        val samsung = "Mozilla/5.0 (Linux; Android 15; SM-S942N Build/AP3A.240905.015; wv) " +
            "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/131.0.6778.135 Mobile Safari/537.36"
        val ua = MonoBrowserUtils.chromeUserAgent(samsung)
        assertFalse("wv token should be removed: $ua", ua.contains(" wv"))
        assertFalse("Version/4.0 should be removed: $ua", ua.contains("Version/4.0"))
        assertTrue(ua.startsWith("Mozilla/5.0 (Linux; Android 15; SM-S942N Build/AP3A.240905.015)"))
        assertTrue(ua.contains("Chrome/131.0.6778.135 Mobile Safari/537.36"))
        assertFalse(ua.contains("( "))

        val blank = MonoBrowserUtils.chromeUserAgent("")
        assertTrue(blank.contains("Chrome/"))
        assertTrue(blank.contains("Mobile Safari/537.36"))
    }

    @Test
    fun safeHttpUrlAllowsOnlyHttpAndHttps() {
        assertEquals("https://m.soundcloud.com/discover", MonoBrowserUtils.safeHttpUrl("  https://m.soundcloud.com/discover "))
        assertEquals("http://example.com/a?b=1", MonoBrowserUtils.safeHttpUrl("http://example.com/a?b=1"))
        assertNull(MonoBrowserUtils.safeHttpUrl("javascript:alert(1)"))
        assertNull(MonoBrowserUtils.safeHttpUrl("intent://scan/#Intent;scheme=zxing;end"))
        assertNull(MonoBrowserUtils.safeHttpUrl("file:///etc/passwd"))
        assertNull(MonoBrowserUtils.safeHttpUrl("data:text/html,hi"))
        assertNull(MonoBrowserUtils.safeHttpUrl(""))
        assertNull(MonoBrowserUtils.safeHttpUrl(null))
    }

    @Test
    fun regionTextBuildsKoreanNeighborhoodString() {
        assertEquals(
            "대전 서구 괴정동",
            MonoBrowserUtils.regionText("대전", "서구", "괴정동", null, null)
        )
        // 동이 없으면 도로명으로 대신한다
        assertEquals(
            "대전 서구 괴정로",
            MonoBrowserUtils.regionText("대전", "서구", null, "괴정로", null)
        )
        // 중복 조각은 한 번만
        assertEquals(
            "서울특별시 종로구",
            MonoBrowserUtils.regionText("서울특별시", "종로구", "종로구", null, null)
        )
        // 모두 비면 featureName
        assertEquals(
            "용문동",
            MonoBrowserUtils.regionText("", null, " ", null, "용문동")
        )
        assertEquals("", MonoBrowserUtils.regionText(null, null, null, null, null))
    }

    @Test
    fun toPxConvertsCssPixelsWithScale() {
        assertEquals(1080, MonoBrowserUtils.toPx(360.0, 3.0))
        assertEquals(0, MonoBrowserUtils.toPx(0.0, 2.75))
        assertEquals(248, MonoBrowserUtils.toPx(90.0, 2.75))
        // 잘못된 배율은 1로 처리
        assertEquals(100, MonoBrowserUtils.toPx(100.0, 0.0))
        assertEquals(100, MonoBrowserUtils.toPx(100.0, Double.NaN))
    }
}
