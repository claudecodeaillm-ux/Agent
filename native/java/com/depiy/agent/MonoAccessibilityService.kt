package com.depiy.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 모노드피 화면 조작 서비스.
 *
 * 사용자가 안드로이드 설정 > 접근성에서 직접 켜야 동작한다.
 * 플러그인(MonoPlugin)이 정적 [instance]를 통해 호출한다.
 *
 * 클릭은 두 가지를 모두 쓴다:
 *  1) dispatchGesture 로 실제 손가락 탭 (70ms, 화면 밖 좌표는 보정) — WebView/Compose/삼성 앱에서 가장 잘 먹는다.
 *  2) 실패/취소되면 노드의 ACTION_CLICK 으로 폴백.
 */
class MonoAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MonoAccessibilityService? = null
            private set

        /** 영문/줄임말 → 실제 앱 이름(한글) */
        private val ALIASES: Map<String, String> = mapOf(
            "settings" to "설정", "camera" to "카메라", "instagram" to "인스타그램", "insta" to "인스타그램",
            "youtube" to "유튜브", "kakaotalk" to "카카오톡", "kakao" to "카카오톡", "gallery" to "갤러리",
            "photos" to "갤러리", "phone" to "전화", "dialer" to "전화", "message" to "메시지", "messages" to "메시지",
            "sms" to "메시지", "clock" to "시계", "alarm" to "시계", "calendar" to "캘린더", "maps" to "지도",
            "map" to "지도", "naver" to "네이버", "chrome" to "크롬", "browser" to "인터넷", "calculator" to "계산기",
            "gmail" to "지메일", "mail" to "메일", "playstore" to "플레이 스토어", "store" to "플레이 스토어"
        )

        /** 자기 자신(모노드피) 패키지. 다른 앱을 찾다가 자기 자신을 여는 일이 없게 검색에서 뺀다. */
        const val SELF_PACKAGE = "com.depiy.agent"

        private fun normAppName(s: String) = s.lowercase().replace(" ", "").replace("_", "").replace("-", "")

        /** 기기 설정을 뜻하는 이름들 (정규화 비교용) */
        private val SETTINGS_NAMES: Set<String> = setOf(
            "설정", "갤럭시설정", "삼성설정", "기기설정", "시스템설정", "폰설정", "휴대폰설정", "핸드폰설정",
            "안드로이드설정", "디바이스설정", "settings", "setting", "systemsettings", "devicesettings"
        )

        /**
         * "설정", "갤럭시 설정", "기기 설정 앱", "settings" 처럼 기기 설정을 여는 요청인지 판단한다.
         * 이런 요청은 화면에 보이는 '설정' 버튼(모노드피 자체 설정 등)을 누르지 않고
         * 무조건 안드로이드 시스템 설정(com.android.settings)을 연다.
         */
        fun isSettingsRequest(raw: String): Boolean {
            val n = normAppName(raw.trim())
            if (n.isEmpty()) return false
            val core = n.removeSuffix("앱").removeSuffix("어플").removeSuffix("어플리케이션")
            if (n in SETTINGS_NAMES || core in SETTINGS_NAMES) return true
            if (core.contains("설정") && core.length <= 12 &&
                (core.contains("갤럭시") || core.contains("기기") || core.contains("시스템") || core.contains("폰") ||
                 core.contains("휴대폰") || core.contains("안드로이드") || core.contains("삼성") || core.contains("디바이스"))) return true
            return false
        }

        /** 시스템 설정 인텐트: com.android.settings 런치 인텐트를 우선, 없으면 ACTION_SETTINGS */
        fun settingsIntent(pm: PackageManager): Intent {
            val launch = try { pm.getLaunchIntentForPackage("com.android.settings") } catch (t: Throwable) { null }
            val intent = launch ?: Intent(android.provider.Settings.ACTION_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return intent
        }

        /** ACTION_SETTINGS 폴백 인텐트 */
        fun settingsActionIntent(): Intent =
            Intent(android.provider.Settings.ACTION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)

        /**
         * 설치된 런처 앱 목록에서 이름(한글/영문/별칭/부분일치)으로 (label, packageName, activityName) 을 찾는다.
         * Android 11+ 에서는 매니페스트 <queries> 에 MAIN/LAUNCHER 가 있어야 전체 목록이 보인다.
         * - 기기 설정 요청은 무조건 com.android.settings 로 돌려준다.
         * - 자기 자신(com.depiy.agent)은 검색 대상에서 제외한다.
         */
        fun findAppTarget(pm: PackageManager, raw: String): Triple<String, String, String>? {
            val name = raw.trim()
            if (name.isEmpty()) return null
            if (isSettingsRequest(name)) {
                val label = try {
                    pm.getApplicationLabel(pm.getApplicationInfo("com.android.settings", 0)).toString()
                } catch (t: Throwable) { "설정" }
                return Triple(label.ifEmpty { "설정" }, "com.android.settings", "com.android.settings.Settings")
            }
            val main = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(main, 0)
            val apps = ArrayList<Triple<String, String, String>>()
            for (ri in resolved) {
                val ai = ri.activityInfo ?: continue
                if (ai.packageName == SELF_PACKAGE) continue   /* 자기 자신은 다른 앱을 찾을 때 열지 않는다 */
                val label = try { ri.loadLabel(pm).toString() } catch (e: Exception) { ai.packageName }
                if (apps.none { it.second == ai.packageName }) apps.add(Triple(label, ai.packageName, ai.name))
            }
            fun norm(s: String) = normAppName(s)
            val q = norm(name)
            val firstWord = norm(name.split(" ").firstOrNull() ?: name)
            val alias = ALIASES[q] ?: ALIASES[firstWord] ?: ALIASES.entries.firstOrNull {
                q.contains(it.key) || (it.key.length >= 2 && it.key.contains(firstWord))
            }?.value ?: ""
            val names = ArrayList<String>()
            names.add(q)
            if (alias.isNotEmpty()) names.add(norm(alias))
            if (firstWord.isNotEmpty() && firstWord != q) names.add(firstWord)
            for (n in names) {
                if (n.isEmpty()) continue
                val hit = apps.firstOrNull { norm(it.first) == n }
                    ?: apps.firstOrNull { norm(it.second).substringAfterLast('.') == n }
                    ?: apps.firstOrNull { norm(it.first).startsWith(n) }
                    ?: apps.firstOrNull { norm(it.first).contains(n) }
                    ?: apps.firstOrNull { it.second.lowercase().contains("." + n) }
                if (hit != null) return hit
            }
            return null
        }
    }

    /**
     * 접근성 서비스 컨텍스트에서 앱을 바로 실행한다.
     * Android 10+ 백그라운드 액티비티 시작 제한을 피하는 데 이 컨텍스트가 유리하다.
     * @return Triple(ok, packageName, label)
     */
    fun launchApp(raw: String): Triple<Boolean, String, String> {
        val wantsSettings = isSettingsRequest(raw)
        return try {
            if (wantsSettings) {
                /* 기기 설정 요청은 화면의 '설정' 버튼과 상관없이 시스템 설정을 바로 연다 */
                startActivity(settingsIntent(packageManager))
                return Triple(true, "com.android.settings", "설정")
            }
            val hit = findAppTarget(packageManager, raw) ?: return Triple(false, "", "")
            val intent = packageManager.getLaunchIntentForPackage(hit.second)
                ?: Intent().setClassName(hit.second, hit.third)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            startActivity(intent)
            Triple(true, hit.second, hit.first)
        } catch (t: Throwable) {
            if (wantsSettings) {
                /* 런치 인텐트가 실패하면 ACTION_SETTINGS 인텐트로 한 번 더 시도 */
                try {
                    startActivity(settingsActionIntent())
                    return Triple(true, "com.android.settings", "설정")
                } catch (t2: Throwable) {}
            }
            Triple(false, "", "")
        }
    }

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var gestureInFlight = 0

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 화면 변화 이벤트는 따로 저장하지 않는다. 필요할 때 rootInActiveWindow를 읽는다.
    }

    override fun onInterrupt() {
        // 필수 오버라이드
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    /** 실제 화면 픽셀 크기(상태바 포함). dispatchGesture 좌표계와 같다. */
    fun screenBounds(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(WindowManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val m = resources.displayMetrics
                m.widthPixels to m.heightPixels
            }
        } catch (t: Throwable) {
            val m = resources.displayMetrics
            m.widthPixels to m.heightPixels
        }
    }

    /** 현재 화면의 노드 트리를 JSON 배열로 반환한다. (토큰 절약: 보이는 노드만·중복 제거·상한 160) */
    fun screenNodes(maxNodes: Int = 160): JSONArray {
        val out = JSONArray()
        val root = rootInActiveWindow ?: return out
        val (sw, sh) = screenBounds()
        collect(root, out, maxNodes, HashSet(), sw, sh)
        return out
    }

    /** 현재 포그라운드(활성 창) 패키지명. 모노드피 자신이면 "com.depiy.agent". */
    fun activePackage(): String {
        return try {
            rootInActiveWindow?.packageName?.toString().orEmpty()
        } catch (t: Throwable) { "" }
    }

    private fun collect(node: AccessibilityNodeInfo, out: JSONArray, maxNodes: Int, seen: MutableSet<String>, sw: Int, sh: Int) {
        if (out.length() >= maxNodes) return
        val isPw = try { node.isPassword } catch (t: Throwable) { false }
        val rawText = node.text?.toString()?.trim().orEmpty()
        val rawDesc = node.contentDescription?.toString()?.trim().orEmpty()
        // 비밀번호 입력칸은 실제 값을 절대 읽지 않고 마스킹한다 (모델·로그으로도 나가지 않게)
        val text = if (isPw) (if (rawText.isNotEmpty()) "[비밀번호]" else "") else rawText
        val desc = if (isPw) "" else rawDesc
        val visible = try { node.isVisibleToUser } catch (t: Throwable) { true }
        if (visible && (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable)) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            val bw = bounds.width()
            val bh = bounds.height()
            /* 텍스트 없는 큰 클릭 컨테이너·화면 밖·0크기·중복 노드는 모델 토큰만 먹으므로 뺀다 */
            val hugeEmptyContainer = text.isEmpty() && desc.isEmpty() && node.isClickable &&
                sw > 0 && sh > 0 && bw.toLong() * bh.toLong() > sw.toLong() * sh.toLong() * 6L / 10L
            val onScreen = bw > 0 && bh > 0 && bounds.right > 0 && bounds.bottom > 0 && bounds.left < sw && bounds.top < sh
            val key = text + "|" + desc + "|" + bounds.left + "," + bounds.top + "," + bounds.right + "," + bounds.bottom
            if (onScreen && !hugeEmptyContainer && seen.add(key)) {
                out.put(
                    JSONObject()
                        .put("text", text)
                        .put("description", desc)
                        .put("className", node.className?.toString() ?: "")
                        .put("packageName", node.packageName?.toString() ?: "")
                        .put("clickable", node.isClickable)
                        .put("enabled", node.isEnabled)
                        .put("editable", node.isEditable)
                        .put("password", isPw)
                        .put("visible", true)
                        .put("x", bounds.centerX())
                        .put("y", bounds.centerY())
                        .put("left", bounds.left)
                        .put("top", bounds.top)
                        .put("right", bounds.right)
                        .put("bottom", bounds.bottom)
                )
            }
        }
        for (i in 0 until node.childCount) {
            if (out.length() >= maxNodes) return
            val child = node.getChild(i) ?: continue
            collect(child, out, maxNodes, seen, sw, sh)
            @Suppress("DEPRECATION")
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) child.recycle()
        }
    }

    /** 화면에 보이는 텍스트를 줄 단위로 합쳐 반환한다. */
    fun screenText(): String {
        val lines = mutableListOf<String>()
        val nodes = screenNodes()
        for (i in 0 until nodes.length()) {
            val obj = nodes.optJSONObject(i) ?: continue
            val value = obj.optString("text").ifEmpty { obj.optString("description") }
            if (value.isNotEmpty() && value !in lines) lines.add(value)
        }
        return lines.joinToString("\n")
    }

    /**
     * 좌표를 탭한다.
     * - NaN/화면 밖 좌표는 화면 안으로 보정한다(모델이 잘못된 좌표를 줘도 헛클릭하지 않게).
     * - 지속 시간 70ms: 일부 기기/앱은 1~10ms 짜리 탭을 무시한다. 50~80ms 권장.
     * - 직전 제스처가 진행 중이면 새 제스처가 취소될 수 있어 잠깐 기다렸다 보낸다.
     * - 콜백은 정확히 한 번만 부른다(시스템이 콜백을 안 주는 경우 1.8초 뒤 false).
     */
    fun clickAt(x: Float, y: Float, callback: (Boolean) -> Unit) {
        if (x.isNaN() || y.isNaN() || x.isInfinite() || y.isInfinite()) {
            callback(false)
            return
        }
        val (w, h) = screenBounds()
        if (w <= 0 || h <= 0) {
            callback(false)
            return
        }
        val tx = x.coerceIn(1f, (w - 1).toFloat())
        val ty = y.coerceIn(1f, (h - 1).toFloat())
        val once = AtomicBoolean(false)
        val finish: (Boolean) -> Unit = { ok ->
            if (once.compareAndSet(false, true)) callback(ok)
        }
        val delay = if (gestureInFlight > 0) 120L else 0L
        main.postDelayed({
            if (!once.get()) {
                val path = Path().apply {
                    moveTo(tx, ty)
                    // 아주 미세한 이동을 넣어 일부 런처/앱에서도 '탭'으로 인식되게 (터치 슬롭 훨씬 아래)
                    lineTo(tx + 0.6f, ty + 0.6f)
                }
                val gesture = GestureDescription.Builder()
                    .addStroke(GestureDescription.StrokeDescription(path, 0, 70))
                    .build()
                gestureInFlight += 1
                val dispatched = try {
                    dispatchGesture(
                        gesture,
                        object : GestureResultCallback() {
                            override fun onCompleted(g: GestureDescription?) {
                                gestureInFlight = (gestureInFlight - 1).coerceAtLeast(0)
                                finish(true)
                            }
                            override fun onCancelled(g: GestureDescription?) {
                                gestureInFlight = (gestureInFlight - 1).coerceAtLeast(0)
                                finish(false)
                            }
                        },
                        main
                    )
                } catch (t: Throwable) {
                    gestureInFlight = (gestureInFlight - 1).coerceAtLeast(0)
                    false
                }
                if (!dispatched) finish(false)
                main.postDelayed({ finish(false) }, 1800)
            }
        }, delay)
    }

    private fun isOnScreen(n: AccessibilityNodeInfo, w: Int, h: Int): Boolean {
        val b = Rect()
        try { n.getBoundsInScreen(b) } catch (t: Throwable) { return false }
        if (b.width() <= 0 || b.height() <= 0) return false
        if (b.right <= 0 || b.bottom <= 0 || b.left >= w || b.top >= h) return false
        return true
    }

    private fun clickableSelfOrAncestor(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = n
        var guard = 0
        while (cur != null && guard < 30) {
            if (cur.isClickable && cur.isEnabled) return cur
            cur = try { cur.parent } catch (t: Throwable) { null }
            guard += 1
        }
        return null
    }

    /**
     * 텍스트(또는 설명)가 일치/포함되는 요소를 찾아 클릭한다.
     * 1) 보이는 후보 중 정확 일치·클릭 가능·위쪽 우선으로 고르고
     * 2) 노드 중심을 실제 터치(제스처)로 탭한다 (WebView·Compose·삼성 앱에서 가장 확실)
     * 3) 제스처가 실패/취소되면 클릭 가능한 조상의 ACTION_CLICK 으로 폴백.
     * @return (성공여부, x, y)
     */
    fun clickText(query: String, callback: (Boolean, Int, Int) -> Unit) {
        val root = rootInActiveWindow
        if (root == null) {
            callback(false, -1, -1)
            return
        }
        val targets = findNodes(root, query)
        if (targets.isEmpty()) {
            callback(false, -1, -1)
            return
        }
        val (w, h) = screenBounds()
        fun labelOf(n: AccessibilityNodeInfo): String =
            (n.text?.toString()?.trim().orEmpty().ifEmpty { n.contentDescription?.toString()?.trim().orEmpty() })
        val onScreen = targets.filter { isOnScreen(it, w, h) }
        val pool = if (onScreen.isNotEmpty()) onScreen else targets
        val chosen = pool.sortedWith(
            compareByDescending<AccessibilityNodeInfo> { labelOf(it) == query }
                .thenByDescending { it.isClickable || clickableSelfOrAncestor(it) != null }
                .thenByDescending { try { it.isVisibleToUser } catch (t: Throwable) { true } }
                .thenBy { val b = Rect(); it.getBoundsInScreen(b); b.top }
        ).first()
        val b = Rect()
        chosen.getBoundsInScreen(b)
        val cx = b.centerX()
        val cy = b.centerY()
        if (b.width() <= 0 || b.height() <= 0 || cx <= 0 || cy <= 0) {
            // 좌표를 못 얻는 노드는 ACTION_CLICK 만 시도
            val c = clickableSelfOrAncestor(chosen)
            val res = try { c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false } catch (t: Throwable) { false }
            callback(res, cx, cy)
            return
        }
        clickAt(cx.toFloat(), cy.toFloat()) { ok ->
            if (ok) {
                callback(true, cx, cy)
            } else {
                val c = clickableSelfOrAncestor(chosen)
                val res = try { c?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false } catch (t: Throwable) { false }
                callback(res, cx, cy)
            }
        }
    }

    private fun findNodes(root: AccessibilityNodeInfo, query: String): List<AccessibilityNodeInfo> {
        val out = ArrayList<AccessibilityNodeInfo>()
        try {
            val byText = root.findAccessibilityNodeInfosByText(query)
            if (byText != null) {
                for (n in byText) if (n != null && !out.contains(n)) out.add(n)
            }
        } catch (_: Throwable) {}
        collectByTraversal(root, query, out, 0)
        return out
    }

    private fun collectByTraversal(node: AccessibilityNodeInfo, query: String, out: MutableList<AccessibilityNodeInfo>, depth: Int) {
        if (depth > 60 || out.size > 200) return
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if ((text.isNotEmpty() && text.contains(query, ignoreCase = true)) ||
            (desc.isNotEmpty() && desc.contains(query, ignoreCase = true))) {
            if (!out.contains(node)) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val c = node.getChild(i) ?: continue
            collectByTraversal(c, query, out, depth + 1)
        }
    }

    /**
     * direction: "up" | "down" | "left" | "right"
     * 손가락 스와이프 방향 기준:
     *  - "down" (콘텐츠를 위로 올리기 / 아래쪽 내용 보기 / 앱 서랍 열기): 손가락을 화면 아래→위로 쓸어 올림
     *  - "up"   (콘텐츠를 아래로 내리기 / 위쪽 내용 보기): 손가락을 위→아래로 내림
     */
    fun scroll(direction: String, callback: (Boolean) -> Unit) {
        val (wi, hi) = screenBounds()
        val w = wi.toFloat()
        val h = hi.toFloat()
        if (w <= 0f || h <= 0f) { callback(false); return }
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "down" -> floatArrayOf(w / 2, h * 0.74f, w / 2, h * 0.26f) // 아래로 스크롤 = 손가락은 아래→위
            "up" -> floatArrayOf(w / 2, h * 0.26f, w / 2, h * 0.74f)
            "left" -> floatArrayOf(w * 0.8f, h / 2, w * 0.2f, h / 2)
            "right" -> floatArrayOf(w * 0.2f, h / 2, w * 0.8f, h / 2)
            else -> {
                callback(false)
                return
            }
        }
        val once = AtomicBoolean(false)
        val finish: (Boolean) -> Unit = { ok -> if (once.compareAndSet(false, true)) callback(ok) }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        val dispatched = try {
            dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        gestureInFlight = (gestureInFlight - 1).coerceAtLeast(0)
                        finish(true)
                    }
                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        gestureInFlight = (gestureInFlight - 1).coerceAtLeast(0)
                        finish(false)
                    }
                },
                main
            )
        } catch (t: Throwable) { false }
        if (dispatched) {
            gestureInFlight += 1
            main.postDelayed({ finish(false) }, 4000)
        } else {
            finish(false)
        }
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    // ---- 화면 캡처: AccessibilityService.takeScreenshot (Android 11+, MediaProjection 팝업 없음) ----
    // 접근성 권한을 한 번만 켜 두면 매번 "화면 공유" 동의 팝업을 띄우지 않고 화면을 읽는다.
    data class ShotResult(
        val ok: Boolean,
        val base64: String? = null,
        val width: Int = 0,
        val height: Int = 0,
        val imageWidth: Int = 0,
        val imageHeight: Int = 0,
        val error: String = ""
    )

    @Volatile var lastShotError: String = ""
        private set

    fun canTakeScreenshotNow(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R

    private fun describeShotError(code: Int): String = when (code) {
        ERROR_TAKE_SCREENSHOT_INTERNAL_ERROR -> "internal_error"
        ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> "no_accessibility_access"
        ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> "interval_time_short"
        else -> "error_$code"
    }

    /**
     * 접근성 서비스의 takeScreenshot 으로 현재 화면을 캡처해 최대 maxWidth 폭 · JPEG quality 로
     * base64(NO_WRAP) 로 돌려준다. 결과는 메인 스레드 callback 으로 전달된다.
     */
    fun captureScreenshot(maxWidth: Int = 540, quality: Int = 65, callback: (ShotResult) -> Unit) {
        if (!canTakeScreenshotNow()) {
            callback(ShotResult(false, error = "api_too_low"))
            return
        }
        val maxRetry = 2
        fun attempt(n: Int) {
            try {
                takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        var hb: HardwareBuffer? = null
                        try {
                            hb = screenshot.hardwareBuffer
                            val wrapped: Bitmap? = Bitmap.wrapHardwareBuffer(hb, screenshot.colorSpace)
                            val sw: Bitmap? = wrapped?.copy(Bitmap.Config.ARGB_8888, false)
                            if (sw == null) {
                                callback(ShotResult(false, error = "empty_bitmap"))
                                return
                            }
                            val fullW = sw.width
                            val fullH = sw.height
                            val scaled: Bitmap = if (fullW > maxWidth) {
                                val h = (fullH.toFloat() * maxWidth / fullW).toInt().coerceAtLeast(1)
                                val s = Bitmap.createScaledBitmap(sw, maxWidth, h, true)
                                if (s !== sw) { try { sw.recycle() } catch (_: Throwable) {} }
                                s
                            } else sw
                            val out = ByteArrayOutputStream()
                            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
                            val b64 = Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
                            val iw = scaled.width
                            val ih = scaled.height
                            try { if (scaled !== sw) scaled.recycle() } catch (_: Throwable) {}
                            try { sw.recycle() } catch (_: Throwable) {}
                            callback(ShotResult(true, b64, fullW, fullH, iw, ih))
                        } catch (t: Throwable) {
                            lastShotError = "convert_failed: ${t.javaClass.simpleName}: ${t.message}"
                            callback(ShotResult(false, error = lastShotError))
                        } finally {
                            try { hb?.close() } catch (_: Throwable) {}
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (errorCode == ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT && n < maxRetry) {
                            // Android 는 takeScreenshot 호출 간격을 제한한다(≈1초) — 잠시 뒤 다시 시도
                            Handler(Looper.getMainLooper()).postDelayed({ attempt(n + 1) }, 1100)
                        } else {
                            lastShotError = describeShotError(errorCode)
                            callback(ShotResult(false, error = lastShotError))
                        }
                    }
                })
            } catch (t: Throwable) {
                lastShotError = "throw: ${t.javaClass.simpleName}: ${t.message}"
                callback(ShotResult(false, error = lastShotError))
            }
        }
        attempt(0)
    }

    /**
     * 포커스된 입력칸(없으면 화면의 첫 editable)에 텍스트를 넣는다.
     * 1) ACTION_FOCUS + ACTION_CLICK 으로 입력칸 활성화 → ACTION_SET_TEXT
     * 2) 실패하면 클립보드에 복사(ClipboardManager.setPrimaryClip) 후 ACTION_PASTE 폴백
     * 3) submit=true 면 IME 엔터(검색)까지 보낸다.
     */
    fun inputText(text: String, submit: Boolean = false): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null }
        val target = focused?.takeIf { it.isEditable } ?: findEditable(root) ?: return false
        try { target.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
        try { target.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) {}
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        var ok = try { target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (t: Throwable) { false }
        // 오래된 노드 참조로 실패했으면 최신 트리에서 다시 찾아 재시도
        if (!ok) {
            val fresh = rootInActiveWindow
            val ft = try { fresh?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null }
            val t2 = ft?.takeIf { it.isEditable } ?: fresh?.let { findEditable(it) }
            if (t2 != null) {
                try { t2.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
                ok = try { t2.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) } catch (t: Throwable) { false }
            }
        }
        // ACTION_SET_TEXT 를 막는 앱 → 클립보드 복사 + ACTION_PASTE 폴백
        if (!ok) {
            try {
                val cm = getSystemService(ClipboardManager::class.java)
                if (cm != null) {
                    cm.setPrimaryClip(ClipData.newPlainText("mono", text))
                    val fresh = rootInActiveWindow
                    val f2 = try { fresh?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null }
                    val t3 = f2?.takeIf { it.isEditable } ?: fresh?.let { findEditable(it) } ?: target
                    try { t3.performAction(AccessibilityNodeInfo.ACTION_FOCUS) } catch (_: Throwable) {}
                    try { t3.performAction(AccessibilityNodeInfo.ACTION_CLICK) } catch (_: Throwable) {}
                    ok = try { t3.performAction(AccessibilityNodeInfo.ACTION_PASTE) } catch (t: Throwable) { false }
                }
            } catch (_: Throwable) {}
        }
        if (ok && submit) imeEnter(target)
        return ok
    }

    /** IME 검색/엔터 동작 (API 30+ ACTION_IME_ENTER, 그 전에는 에디터 액션 대체 불가 → false) */
    fun imeEnter(node: AccessibilityNodeInfo): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            } else false
        } catch (t: Throwable) { false }
    }

    /** 포커스된 입력칸에 엔터(검색)를 보낸다. */
    fun submitText(): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = try { root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) } catch (t: Throwable) { null }
        val target = focused?.takeIf { it.isEditable } ?: findEditable(root) ?: return false
        return imeEnter(target)
    }

    private fun findEditable(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        if (node.isEditable && node.isEnabled) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditable(child)
            if (found != null) return found
        }
        return null
    }
}
