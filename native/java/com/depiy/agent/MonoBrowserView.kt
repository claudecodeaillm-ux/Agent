package com.depiy.agent

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import com.getcapacitor.JSObject

/**
 * 모노드피 인앱 브라우저: Capacitor BridgeActivity 루트(android.R.id.content) 위에
 * 네이티브 Android WebView 를 덮어 X-Frame-Options / CSP frame-ancestors 때문에
 * iframe 임베드가 막히는 사이트(m.soundcloud.com 등)도 직접 로드한다.
 *
 * - 웹의 상단 바(< > ↻ 주소 ↗ ✕)가 보낸 CSS 픽셀 좌표(x, y, width, height)를 배율로 바꿔
 *   그 영역에만 WebView 를 배치한다. (상단 바·하단 플로팅 버튼과 공존)
 * - 페이지 이동 때마다 URL·제목·뒤로/앞으로 가능 여부를 [Listener.onState] 로 웹에 알린다.
 * - 모든 메서드는 UI 스레드에서 호출해야 한다.
 */
class MonoBrowserView(private val activity: Activity) {

    interface Listener {
        fun onState(state: JSObject)
    }

    var listener: Listener? = null

    private var webView: WebView? = null
    private var lastRequestedUrl: String = ""
    private var bounds: IntArray? = null // [x, y, width, height] physical px
    private var currentTitle: String = ""
    private var loading: Boolean = false
    private var visible: Boolean = false

    fun hasWebView(): Boolean = webView != null

    /** 웹 좌표와 같은 원점을 쓰는 루트 컨테이너(Capacitor WebView 의 부모). */
    private fun root(): ViewGroup {
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        if (content != null) return content
        return activity.window.decorView as ViewGroup
    }

    private fun attach(wv: WebView) {
        val parent = root()
        try {
            parent.removeView(wv)
        } catch (_: Exception) {
        }
        val b = bounds
        if (parent is FrameLayout) {
            val lp = FrameLayout.LayoutParams(
                b?.get(2) ?: ViewGroup.LayoutParams.MATCH_PARENT,
                b?.get(3) ?: ViewGroup.LayoutParams.MATCH_PARENT
            )
            lp.gravity = Gravity.TOP or Gravity.START
            if (b != null) {
                lp.leftMargin = b[0]
                lp.topMargin = b[1]
            }
            parent.addView(wv, lp)
        } else {
            val lp = ViewGroup.MarginLayoutParams(
                b?.get(2) ?: ViewGroup.LayoutParams.MATCH_PARENT,
                b?.get(3) ?: ViewGroup.LayoutParams.MATCH_PARENT
            )
            if (b != null) {
                lp.leftMargin = b[0]
                lp.topMargin = b[1]
            }
            parent.addView(wv, lp)
        }
    }

    private fun applyBounds(wv: WebView, b: IntArray?) {
        bounds = b ?: return
        val lp = wv.layoutParams ?: return
        if (lp is ViewGroup.MarginLayoutParams) {
            lp.width = b[2]
            lp.height = b[3]
            lp.leftMargin = b[0]
            lp.topMargin = b[1]
            wv.layoutParams = lp
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(activity)
        wv.setBackgroundColor(Color.WHITE)
        val s = wv.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.setSupportZoom(true)
        s.builtInZoomControls = false
        s.displayZoomControls = false
        s.mediaPlaybackRequiresUserGesture = false
        s.javaScriptCanOpenWindowsAutomatically = true
        s.userAgentString = MonoBrowserUtils.chromeUserAgent(
            try {
                WebSettings.getDefaultUserAgent(activity)
            } catch (_: Exception) {
                ""
            }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        }
        try {
            CookieManager.getInstance().setAcceptCookie(true)
        } catch (_: Exception) {
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                return handleUri(request?.url ?: return true)
            }

            @Deprecated("Deprecated in Java")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                return handleUri(Uri.parse(url ?: ""))
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                loading = true
                emitState()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                loading = false
                emitState()
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                emitState()
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request == null || request.isForMainFrame) {
                    loading = false
                    emitState()
                }
            }

            override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
                // 렌더러가 죽으면 WebView 를 정리하고 웹에 상태를 알린다(앱 크래시 방지).
                destroyInternal()
                emitState()
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onReceivedTitle(view: WebView?, title: String?) {
                currentTitle = title?.trim().orEmpty()
                emitState()
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (newProgress >= 100 && loading) {
                    loading = false
                    emitState()
                }
            }
        }

        wv.setDownloadListener { url, _, _, _, _ ->
            // 파일 다운로드는 시스템 브라우저에 넘긴다.
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: Exception) {
            }
            emitState()
        }
        return wv
    }

    /**
     * URL 스킴 처리.
     * - http/https/about/data/blob/javascript: WebView 안에서 그대로 로드(false 반환)
     * - intent://: 안전하게 파싱해 외부 앱으로 열고, 없으면 browser_fallback_url 로 이동
     * - tel:, mailto:, market:, 앱 커스텀 스킴 등: 외부 앱으로 넘기고 WebView 는 막는다(true)
     */
    private fun handleUri(uri: Uri): Boolean {
        val scheme = (uri.scheme ?: "").lowercase()
        if (scheme == "http" || scheme == "https" || scheme == "about" || scheme == "data" || scheme == "blob" || scheme == "javascript") {
            return false
        }
        if (scheme == "intent") {
            try {
                val intent = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                intent.addCategory(Intent.CATEGORY_BROWSABLE)
                intent.component = null
                intent.selector = null
                try {
                    activity.startActivity(intent)
                } catch (_: ActivityNotFoundException) {
                    val fallback = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME)
                        .getStringExtra("browser_fallback_url")
                    val safe = MonoBrowserUtils.safeHttpUrl(fallback)
                    if (safe != null) {
                        webView?.loadUrl(safe)
                    }
                } catch (_: Exception) {
                }
            } catch (_: Exception) {
            }
            return true
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, uri)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            activity.startActivity(intent)
        } catch (_: Exception) {
            // 처리할 앱이 없으면 조용히 막는다 (WebView 오류 페이지 대신).
        }
        return true
    }

    /** 현재 브라우저 상태. 웹 상단 바 동기화에 쓴다. */
    fun state(): JSObject {
        val wv = webView
        val s = JSObject()
        s.put("ok", true)
        s.put("url", wv?.url ?: lastRequestedUrl)
        s.put("title", currentTitle.ifBlank { wv?.title ?: "" })
        s.put("canGoBack", try { wv?.canGoBack() ?: false } catch (_: Exception) { false })
        s.put("canGoForward", try { wv?.canGoForward() ?: false } catch (_: Exception) { false })
        s.put("loading", loading)
        s.put("visible", visible)
        s.put("hasWebView", wv != null)
        return s
    }

    private fun emitState() {
        try {
            listener?.onState(state())
        } catch (_: Exception) {
        }
    }

    /**
     * WebView 를 보여 주고 필요하면 URL 을 로드한다.
     * forceLoad=false: 같은 요청 URL 이 이미 로드돼 있으면(설정 모달을 닫고 돌아올 때 등)
     *                    페이지를 다시 불러오지 않고 보여 주기만 한다.
     */
    fun open(url: String?, newBounds: IntArray?, forceLoad: Boolean): JSObject {
        if (newBounds != null) bounds = newBounds
        var wv = webView
        if (wv == null) {
            wv = createWebView()
            webView = wv
            lastRequestedUrl = ""
            currentTitle = ""
            loading = false
            attach(wv)
        } else {
            applyBounds(wv, bounds)
        }
        val target = url?.trim().orEmpty()
        val shouldLoad = target.isNotEmpty() && (forceLoad || target != lastRequestedUrl || wv.url == null)
        if (shouldLoad) {
            lastRequestedUrl = target
            currentTitle = ""
            loading = true
            wv.loadUrl(target)
        }
        wv.visibility = View.VISIBLE
        try {
            wv.bringToFront()
        } catch (_: Exception) {
        }
        visible = true
        emitState()
        return state()
    }

    fun setBounds(newBounds: IntArray): JSObject {
        bounds = newBounds
        val wv = webView
        if (wv != null) applyBounds(wv, newBounds)
        return state()
    }

    fun hide(): JSObject {
        val wv = webView
        if (wv != null) {
            try {
                wv.visibility = View.GONE
            } catch (_: Exception) {
            }
        }
        visible = false
        emitState()
        return state()
    }

    fun close(): JSObject {
        destroyInternal()
        return state().put("closed", true)
    }

    fun goBack(): JSObject {
        val wv = webView
        if (wv != null && wv.canGoBack()) {
            wv.goBack()
        }
        return state()
    }

    fun goForward(): JSObject {
        val wv = webView
        if (wv != null && wv.canGoForward()) {
            wv.goForward()
        }
        return state()
    }

    fun reload(): JSObject {
        val wv = webView
        if (wv != null) {
            loading = true
            if (wv.url.isNullOrBlank() && lastRequestedUrl.isNotBlank()) {
                wv.loadUrl(lastRequestedUrl)
            } else {
                wv.reload()
            }
        }
        emitState()
        return state()
    }

    /** 페이지 안에서 JS를 실행하고 결과(JSON 문자열)를 콜백으로 돌려준다. UI 스레드에서 호출해야 한다. */
    fun evalJs(code: String, callback: (String?) -> Unit) {
        val wv = webView
        if (wv == null) {
            callback(null)
            return
        }
        try {
            wv.evaluateJavascript(code) { value -> callback(value) }
        } catch (_: Exception) {
            callback(null)
        }
    }

    private fun destroyInternal() {
        val wv = webView
        webView = null
        if (wv != null) {
            try {
                (wv.parent as? ViewGroup)?.removeView(wv)
            } catch (_: Exception) {
            }
            try {
                wv.stopLoading()
            } catch (_: Exception) {
            }
            try {
                wv.loadUrl("about:blank")
            } catch (_: Exception) {
            }
            try {
                wv.removeAllViews()
            } catch (_: Exception) {
            }
            try {
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        lastRequestedUrl = ""
        currentTitle = ""
        loading = false
        visible = false
    }
}
