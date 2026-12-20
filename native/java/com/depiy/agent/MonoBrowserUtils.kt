package com.depiy.agent

/**
 * 인앱 WebView 브라우저·위치 기능에서 Android 프레임워크와 분리해 JVM 단위 테스트로 검증할 수 있는
 * 순수 함수 모음.
 */
object MonoBrowserUtils {

    private const val FALLBACK_CHROME_UA =
        "Mozilla/5.0 (Linux; Android 15; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /**
     * Android WebView 기본 User-Agent 에서 WebView 표식(`; wv`, `Version/4.0`)을 지워
     * 일반 모바일 Chrome UA 처럼 만든다. SoundCloud·YouTube 모바일 등이 WebView 를 차단하지 않도록.
     */
    fun chromeUserAgent(defaultUa: String?): String {
        val raw = defaultUa?.trim().orEmpty()
        if (raw.isEmpty()) return FALLBACK_CHROME_UA
        var ua = raw
        ua = ua.replace("; wv)", ")")
        ua = ua.replace("Version/4.0 ", "")
        ua = ua.replace(Regex(";\\s*wv\\b"), "")
        ua = ua.replace(Regex("\\s*wv\\s*(?=\\))"), "")
        ua = ua.replace(Regex("\\s{2,}"), " ")
        ua = ua.replace("( ", "(").replace(" )", ")")
        return if (ua.startsWith("Mozilla/")) ua else FALLBACK_CHROME_UA
    }

    /** 주소창·리다이렉트에서 WebView 에 직접 로드해도 되는 http/https URL 인지 검사한다. */
    fun safeHttpUrl(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        if (v.isEmpty()) return null
        val lower = v.lowercase()
        if (lower.startsWith("http://") || lower.startsWith("https://")) return v
        return null
    }

    /**
     * Geocoder 가 돌려준 주소 조각을 "대전 서구 괴정동" 같은 지역 문자열로 합친다.
     * 같은 값이 반복되면 한 번만 넣고, 동(洞)이 없으면 도로명(thoroughfare)을 대신 쓴다.
     */
    fun regionText(
        admin1: String?,
        locality: String?,
        subLocality: String?,
        thoroughfare: String?,
        featureName: String? = null
    ): String {
        val out = ArrayList<String>()
        fun add(v: String?) {
            val s = v?.trim().orEmpty()
            if (s.isNotEmpty() && !out.contains(s)) out.add(s)
        }
        add(admin1)
        add(locality)
        val sub = subLocality?.trim().orEmpty()
        if (sub.isNotEmpty()) add(sub) else add(thoroughfare)
        if (out.isEmpty()) add(featureName)
        return out.joinToString(" ")
    }

    /** CSS 픽셀 값에 배율(dpr/density)을 곱해 Android 레이아웃 픽셀로 바꾼다. */
    fun toPx(css: Double, scale: Double): Int {
        val s = if (scale.isFinite() && scale > 0.0) scale else 1.0
        return Math.round(css * s).toInt()
    }
}
