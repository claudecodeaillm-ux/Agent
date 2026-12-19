package com.depiy.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/**
 * 모노드피 화면 조작 서비스.
 *
 * 사용자가 안드로이드 설정 > 접근성에서 직접 켜야 동작한다.
 * 플러그인(MonoPlugin)이 정적 [instance]를 통해 호출한다.
 */
class MonoAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: MonoAccessibilityService? = null
            private set
    }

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

    /** 현재 화면의 노드 트리를 JSON 배열로 반환한다. */
    fun screenNodes(maxNodes: Int = 500): JSONArray {
        val out = JSONArray()
        val root = rootInActiveWindow ?: return out
        collect(root, out, maxNodes)
        return out
    }

    private fun collect(node: AccessibilityNodeInfo, out: JSONArray, maxNodes: Int) {
        if (out.length() >= maxNodes) return
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable) {
            val bounds = Rect()
            node.getBoundsInScreen(bounds)
            out.put(
                JSONObject()
                    .put("text", text)
                    .put("description", desc)
                    .put("className", node.className?.toString() ?: "")
                    .put("packageName", node.packageName?.toString() ?: "")
                    .put("clickable", node.isClickable)
                    .put("enabled", node.isEnabled)
                    .put("x", bounds.centerX())
                    .put("y", bounds.centerY())
                    .put("left", bounds.left)
                    .put("top", bounds.top)
                    .put("right", bounds.right)
                    .put("bottom", bounds.bottom)
            )
        }
        for (i in 0 until node.childCount) {
            if (out.length() >= maxNodes) return
            val child = node.getChild(i) ?: continue
            collect(child, out, maxNodes)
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

    /** 좌표를 탭한다. */
    fun clickAt(x: Float, y: Float, callback: (Boolean) -> Unit) {
        val path = Path().apply { moveTo(x, y) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60))
            .build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = callback(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = callback(false)
            },
            null
        )
        if (!dispatched) callback(false)
    }

    /**
     * 텍스트(또는 설명)가 일치/포함되는 요소를 찾아 클릭한다.
     * 먼저 ACTION_CLICK 가능한 조상을 시도하고, 안 되면 중심 좌표를 탭한다.
     * 찾은 요소의 중심 좌표를 반환한다. 못 찾으면 null.
     */
    fun clickText(query: String, callback: (Boolean, Int, Int) -> Unit) {
        val root = rootInActiveWindow
        if (root == null) {
            callback(false, -1, -1)
            return
        }
        val target = findNode(root, query)
        if (target == null) {
            callback(false, -1, -1)
            return
        }
        val bounds = Rect()
        target.getBoundsInScreen(bounds)
        var clickable: AccessibilityNodeInfo? = target
        while (clickable != null && !clickable.isClickable) {
            clickable = clickable.parent
        }
        if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
            callback(true, bounds.centerX(), bounds.centerY())
            return
        }
        clickAt(bounds.centerX().toFloat(), bounds.centerY().toFloat()) { ok ->
            callback(ok, bounds.centerX(), bounds.centerY())
        }
    }

    private fun findNode(root: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        // 1) 시스템 텍스트 검색 (부분 일치)
        val byText = root.findAccessibilityNodeInfosByText(query)
        if (!byText.isNullOrEmpty()) {
            // 정확히 일치하는 것을 우선
            return byText.firstOrNull { it.text?.toString()?.trim() == query } ?: byText[0]
        }
        // 2) contentDescription까지 포함해 직접 순회
        return findByTraversal(root, query)
    }

    private fun findByTraversal(node: AccessibilityNodeInfo, query: String): AccessibilityNodeInfo? {
        val text = node.text?.toString().orEmpty()
        val desc = node.contentDescription?.toString().orEmpty()
        if (text.contains(query, ignoreCase = true) || desc.contains(query, ignoreCase = true)) {
            return node
        }
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findByTraversal(child, query)
            if (found != null) return found
        }
        return null
    }

    /** direction: "up" | "down" | "left" | "right" (콘텐츠를 미는 방향이 아니라 손가락 스와이프 방향) */
    fun scroll(direction: String, callback: (Boolean) -> Unit) {
        val metrics = resources.displayMetrics
        val w = metrics.widthPixels.toFloat()
        val h = metrics.heightPixels.toFloat()
        val (x1, y1, x2, y2) = when (direction.lowercase()) {
            "down" -> floatArrayOf(w / 2, h * 0.75f, w / 2, h * 0.25f) // 아래로 스크롤 = 위로 스와이프
            "up" -> floatArrayOf(w / 2, h * 0.25f, w / 2, h * 0.75f)
            "left" -> floatArrayOf(w * 0.8f, h / 2, w * 0.2f, h / 2)
            "right" -> floatArrayOf(w * 0.2f, h / 2, w * 0.8f, h / 2)
            else -> {
                callback(false)
                return
            }
        }
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 300))
            .build()
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = callback(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = callback(false)
            },
            null
        )
        if (!dispatched) callback(false)
    }

    fun goBack(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    fun goHome(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /** 포커스된 입력칸(없으면 화면의 첫 editable)에 텍스트를 넣는다. */
    fun inputText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        val target = focused?.takeIf { it.isEditable } ?: findEditable(root) ?: return false
        target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = android.os.Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text
            )
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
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
