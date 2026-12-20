package com.depiy.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MonoFastUtilsTest {

    @Test
    fun evalCodeProblemChecksEmptyAndLength() {
        assertNull(MonoFastUtils.evalCodeProblem("document.title"))
        assertEquals("code가 필요해요.", MonoFastUtils.evalCodeProblem(""))
        assertEquals("code가 필요해요.", MonoFastUtils.evalCodeProblem("   "))
        assertEquals(
            "JS 코드가 너무 길어요 (최대 20000자).",
            MonoFastUtils.evalCodeProblem("a".repeat(MonoFastUtils.MAX_EVAL_CODE + 1))
        )
        assertNull(MonoFastUtils.evalCodeProblem("a".repeat(MonoFastUtils.MAX_EVAL_CODE)))
    }

    @Test
    fun deeplinkAppAllowlist() {
        assertEquals("youtube", MonoFastUtils.normalizeDeeplinkApp("YouTube"))
        assertEquals("youtube", MonoFastUtils.normalizeDeeplinkApp("유튜브"))
        assertEquals("coupang", MonoFastUtils.normalizeDeeplinkApp("쿠팡"))
        assertEquals("naver", MonoFastUtils.normalizeDeeplinkApp("네이버"))
        assertEquals("google", MonoFastUtils.normalizeDeeplinkApp(" Google "))
        assertNull(MonoFastUtils.normalizeDeeplinkApp("evil"))
        assertNull(MonoFastUtils.normalizeDeeplinkApp(null))
    }
}
