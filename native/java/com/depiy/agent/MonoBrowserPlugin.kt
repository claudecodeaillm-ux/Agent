package com.depiy.agent

import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin

/**
 * 모노드피 인앱 브라우저 플러그인.
 *
 * JS 사용법:
 *   const B = window.Capacitor.Plugins.MonoBrowser;
 *   await B.openBrowser({ url, x, y, width, height, dpr });   // WebView 열기/보여주기(같은 URL 이면 재로드 안 함)
 *   await B.navigateBrowser({ url, x, y, width, height, dpr }); // 새 주소 로드
 *   await B.goBack(); await B.goForward(); await B.reload();
 *   await B.hideBrowser();   // 채팅 탭·모달에 가리지 않게 숨김 (WebView 유지)
 *   await B.closeBrowser();  // 숨기고 WebView 제거
 *   await B.setBrowserBounds({ x, y, width, height, dpr });
 *   await B.browserState();
 *   B.addListener("browserState", (state) => { ... }); // URL·제목·뒤로/앞으로·loading·visible
 */
@CapacitorPlugin(name = "MonoBrowser")
class MonoBrowserPlugin : Plugin() {

    private var browser: MonoBrowserView? = null

    private fun browser(): MonoBrowserView {
        val act = activity ?: throw IllegalStateException("액티비티를 찾을 수 없어요")
        var b = browser
        if (b == null) {
            b = MonoBrowserView(act)
            b.listener = object : MonoBrowserView.Listener {
                override fun onState(state: JSObject) {
                    try {
                        notifyListeners("browserState", state)
                    } catch (_: Exception) {
                    }
                }
            }
            browser = b
        }
        return b
    }

    /** CSS 픽셀 좌표를 Android 레이아웃 픽셀로 바꾼다. dpr 이 없으면 화면 밀도를 쓴다. */
    private fun boundsOf(call: PluginCall): IntArray? {
        val w = call.getDouble("width") ?: return null
        val h = call.getDouble("height") ?: return null
        val x = call.getDouble("x") ?: 0.0
        val y = call.getDouble("y") ?: 0.0
        val density = (activity?.resources ?: context.resources).displayMetrics.density.toDouble()
        val dpr = call.getDouble("dpr")?.takeIf { it in 0.25..6.0 } ?: density
        return intArrayOf(
            MonoBrowserUtils.toPx(x, dpr),
            MonoBrowserUtils.toPx(y, dpr),
            maxOf(1, MonoBrowserUtils.toPx(w, dpr)),
            maxOf(1, MonoBrowserUtils.toPx(h, dpr))
        )
    }

    @PluginMethod
    fun openBrowser(call: PluginCall) {
        val raw = call.getString("url")?.trim().orEmpty()
        if (raw.isNotEmpty() && MonoBrowserUtils.safeHttpUrl(raw) == null) {
            call.reject("http/https 주소만 열 수 있어요.")
            return
        }
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        val bounds = boundsOf(call)
        val url = if (raw.isEmpty()) null else raw
        act.runOnUiThread {
            try {
                call.resolve(browser().open(url, bounds, false))
            } catch (e: Exception) {
                call.reject("브라우저를 열지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun navigateBrowser(call: PluginCall) {
        val raw = call.getString("url")?.trim().orEmpty()
        val url = MonoBrowserUtils.safeHttpUrl(raw) ?: return call.reject("http/https 주소가 필요해요.")
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        val bounds = boundsOf(call)
        act.runOnUiThread {
            try {
                call.resolve(browser().open(url, bounds, true))
            } catch (e: Exception) {
                call.reject("페이지를 열지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun setBrowserBounds(call: PluginCall) {
        val bounds = boundsOf(call) ?: return call.resolve(JSObject().put("ok", false).put("reason", "no_bounds"))
        val act = activity ?: return call.resolve(JSObject().put("ok", false))
        act.runOnUiThread {
            try {
                call.resolve(browser().setBounds(bounds))
            } catch (e: Exception) {
                call.reject("브라우저 크기를 바꾸지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun hideBrowser(call: PluginCall) {
        val act = activity ?: return call.resolve(JSObject().put("ok", true).put("visible", false))
        act.runOnUiThread {
            try {
                call.resolve(browser().hide())
            } catch (e: Exception) {
                call.reject("브라우저를 숨기지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun closeBrowser(call: PluginCall) {
        val act = activity ?: return call.resolve(JSObject().put("ok", true).put("visible", false).put("closed", true))
        act.runOnUiThread {
            try {
                call.resolve(browser().close())
            } catch (e: Exception) {
                call.reject("브라우저를 닫지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun goBack(call: PluginCall) {
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        act.runOnUiThread {
            try {
                call.resolve(browser().goBack())
            } catch (e: Exception) {
                call.reject("뒤로 가지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun goForward(call: PluginCall) {
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        act.runOnUiThread {
            try {
                call.resolve(browser().goForward())
            } catch (e: Exception) {
                call.reject("앞으로 가지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun reload(call: PluginCall) {
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        act.runOnUiThread {
            try {
                call.resolve(browser().reload())
            } catch (e: Exception) {
                call.reject("새로고침하지 못했어요: ${e.message}")
            }
        }
    }

    @PluginMethod
    fun browserState(call: PluginCall) {
        try {
            call.resolve(browser().state())
        } catch (e: Exception) {
            call.resolve(JSObject().put("ok", false).put("visible", false).put("hasWebView", false))
        }
    }

    /** 인앱 WebView 페이지 안에서 JS를 실행한다. 검색창·버튼을 DOM으로 직접 조작할 때 쓴다. */
    @PluginMethod
    fun evalJs(call: PluginCall) {
        val rawCode = call.getString("code")?.trim().orEmpty()
        val problem = MonoFastUtils.evalCodeProblem(rawCode)
        if (problem != null) {
            call.resolve(JSObject().put("ok", false).put("reason", "invalid_code").put("error", problem))
            return
        }
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        val b = browser
        if (b == null || !b.hasWebView()) {
            call.resolve(JSObject().put("ok", false).put("reason", "no_webview").put("error", "인앱 브라우저가 열려 있지 않아요"))
            return
        }
        act.runOnUiThread {
            try {
                b.evalJs(rawCode) { raw ->
                    val ret = JSObject().put("ok", raw != null).put("result", raw ?: "")
                    if (raw != null) {
                        try {
                            val s = raw.trim()
                            if (s.startsWith("\"")) {
                                val inner = org.json.JSONTokener(s).nextValue() as? String
                                if (inner != null) ret.put("value", inner)
                            } else {
                                ret.put("value", raw)
                            }
                        } catch (_: Exception) {
                        }
                    }
                    call.resolve(ret)
                }
            } catch (e: Exception) {
                call.reject("JS를 실행하지 못했어요: ${e.message}")
            }
        }
    }

    override fun handleOnDestroy() {
        try {
            browser?.close()
        } catch (_: Exception) {
        }
        browser = null
        super.handleOnDestroy()
    }
}
