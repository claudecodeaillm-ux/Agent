package com.depiy.agent

/**
 * 모노드피 초고속 화면 조작 모드용 순수 유틸.
 * Android 프레임워크에 의존하지 않아 JVM 단위 테스트로 검증한다.
 */
object MonoFastUtils {
    const val MAX_EVAL_CODE = 20000

    /** WebView evalJs로 넘길 JS 코드를 검증한다. 문제가 없으면 null, 있으면 오류 문구. */
    fun evalCodeProblem(code: String?): String? {
        val c = code?.trim().orEmpty()
        if (c.isEmpty()) return "code가 필요해요."
        if (c.length > MAX_EVAL_CODE) return "JS 코드가 너무 길어요 (최대 ${MAX_EVAL_CODE}자)."
        return null
    }

    /** 딥링크 검색·열기 대상 앱 키를 허용 목록으로 정규화한다 (허용 밖이면 null). */
    fun normalizeDeeplinkApp(app: String?): String? {
        return when (app?.trim()?.lowercase().orEmpty()) {
            "youtube", "유튜브" -> "youtube"
            "coupang", "쿠팡" -> "coupang"
            "naver", "네이버" -> "naver"
            "google", "구글" -> "google"
            else -> null
        }
    }
}
