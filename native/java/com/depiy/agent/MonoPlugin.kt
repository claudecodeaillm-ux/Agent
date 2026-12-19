package com.depiy.agent

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import androidx.activity.result.ActivityResult
import com.getcapacitor.JSObject
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.ActivityCallback
import com.getcapacitor.annotation.CapacitorPlugin
import org.json.JSONArray

/**
 * 모노드피 네이티브 플러그인.
 *
 * JS 사용법:
 *   const Mono = window.Capacitor.Plugins.MonoPlugin;
 *   await Mono.isAccessibilityEnabled();        // { enabled: boolean }
 *   await Mono.openAccessibilitySettings();
 *   await Mono.getScreenText();                 // { text: string, nodes: [...], width, height }
 *   await Mono.clickAt({ x: 540, y: 1200 });    // { ok: boolean }
 *   await Mono.clickText({ text: "확인" });      // { ok, x, y }
 *   await Mono.scroll({ direction: "down" });   // { ok }
 *   await Mono.goBack();                        // { ok }
 *   await Mono.showPickle({ x: 540, y: 1200 }); // { ok, overlay: boolean }
 */
@CapacitorPlugin(name = "MonoPlugin")
class MonoPlugin : Plugin() {

    private fun service(): MonoAccessibilityService? = MonoAccessibilityService.instance

    /** 실제 화면 픽셀 크기 (click_at 좌표 기준). */
    private fun screenSize(): Pair<Int, Int> {
        return try {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val b = wm.maximumWindowMetrics.bounds
                b.width() to b.height()
            } else {
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        } catch (e: Exception) {
            0 to 0
        }
    }

    private fun accessibilityEnabled(): Boolean {
        if (service() != null) return true
        val expected = ComponentName(context, MonoAccessibilityService::class.java)
        // 1) AccessibilityManager가 알려주는 켜진 서비스 목록 (가장 확실)
        try {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE)
                as android.view.accessibility.AccessibilityManager
            val infos = am.getEnabledAccessibilityServiceList(
                android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
            )
            if (infos.any {
                    it.resolveInfo.serviceInfo.packageName == expected.packageName &&
                        it.resolveInfo.serviceInfo.name == expected.className
                }) return true
        } catch (_: Exception) {
            // 아래 문자열 파싱으로 폴백
        }
        // 2) Settings.Secure 문자열 파싱.
        //    기기/제조사에 따라 "pkg/pkg.Class" 전체형과 "pkg/.Class" 축약형이
        //    섞여 저장되므로, ComponentName으로 풀어서 패키지+클래스로 비교한다.
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { entry ->
            val cn = ComponentName.unflattenFromString(entry.trim()) ?: return@any false
            cn.packageName == expected.packageName && cn.className == expected.className
        }
    }

    @PluginMethod
    fun isAccessibilityEnabled(call: PluginCall) {
        call.resolve(JSObject().put("enabled", accessibilityEnabled()))
    }

    @PluginMethod
    fun openAccessibilitySettings(call: PluginCall) {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun getScreenText(call: PluginCall) {
        val svc = service()
        if (svc == null) {
            call.reject("접근성 서비스가 켜져 있지 않아요. openAccessibilitySettings로 설정을 열어 켜 주세요.")
            return
        }
        val nodes: JSONArray = svc.screenNodes()
        val (w, h) = screenSize()
        val ret = JSObject()
            .put("text", svc.screenText())
            .put("nodes", nodes)
            .put("width", w)
            .put("height", h)
        call.resolve(ret)
    }

    @PluginMethod
    fun clickAt(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        val x = call.getFloat("x") ?: return call.reject("x가 필요해요.")
        val y = call.getFloat("y") ?: return call.reject("y가 필요해요.")
        svc.clickAt(x, y) { ok -> call.resolve(JSObject().put("ok", ok)) }
    }

    @PluginMethod
    fun clickText(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        val text = call.getString("text") ?: return call.reject("text가 필요해요")
        svc.clickText(text) { ok, x, y ->
            call.resolve(JSObject().put("ok", ok).put("x", x).put("y", y))
        }
    }

    @PluginMethod
    fun scroll(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        val direction = call.getString("direction") ?: "down"
        svc.scroll(direction) { ok -> call.resolve(JSObject().put("ok", ok)) }
    }

    @PluginMethod
    fun goBack(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        call.resolve(JSObject().put("ok", svc.goBack()))
    }

    /**
     * 피클 커서를 오버레이로 띄워 (x, y)까지 날아가 클릭하는 연출.
     * "다른 앱 위에 표시" 권한이 없으면 권한 설정 화면을 열고 overlay:false로 응답한다.
     */
    @PluginMethod
    fun showPickle(call: PluginCall) {
        val x = call.getFloat("x") ?: return call.reject("x가 필요해요.")
        val y = call.getFloat("y") ?: return call.reject("y가 필요해요.")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
            call.resolve(JSObject().put("ok", false).put("overlay", false))
            return
        }

        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        act.runOnUiThread {
            try {
                showPickleOverlay(act, x, y)
                call.resolve(JSObject().put("ok", true).put("overlay", true))
            } catch (e: Exception) {
                call.reject("피클 오버레이 실패: ${e.message}")
            }
        }
    }

    // ---- 화면 조작 세션 (Joyride식, 자체 구현) ----

    /** MediaProjection 캡처 동의 창을 띄운다. 허용되면 캡처 서비스 시작. */
    @PluginMethod
    fun requestScreenCapture(call: PluginCall) {
        if (MonoScreenCaptureService.instance != null) {
            call.resolve(JSObject().put("ok", true).put("already", true))
            return
        }
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        val mpm = act.getSystemService(android.media.projection.MediaProjectionManager::class.java)
            ?: return call.reject("MediaProjectionManager를 찾을 수 없어요")
        act.runOnUiThread {
            try {
                // Capacitor 7은 startActivityForResult(call, intent, callbackName) +
                // @ActivityCallback 흐름으로만 결과를 플러그인에 돌려준다.
                // 액티비티에 직접 startActivityForResult를 부르면 Bridge가 요청 코드를
                // 모르기 때문에 결과가 플러그인에 전달되지 않는다.
                startActivityForResult(call, mpm.createScreenCaptureIntent(), "screenCaptureResult")
            } catch (e: Exception) {
                call.reject("화면 캡처 요청 실패: ${e.message}")
            }
        }
    }

    /** 시스템 캡처 동의 창의 결과를 받는 콜백. */
    @ActivityCallback
    private fun screenCaptureResult(call: PluginCall?, result: ActivityResult) {
        if (call == null) return
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            try {
                val svc = Intent(context, MonoScreenCaptureService::class.java).apply {
                    putExtra(MonoScreenCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                    putExtra(MonoScreenCaptureService.EXTRA_DATA, data)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(svc)
                } else {
                    context.startService(svc)
                }
                call.resolve(JSObject().put("ok", true))
            } catch (e: Exception) {
                call.reject("화면 캡처 서비스 시작 실패: ${e.message}")
            }
        } else {
            call.resolve(JSObject().put("ok", false).put("reason", "denied"))
        }
    }

    @PluginMethod
    fun captureScreenshot(call: PluginCall) {
        val svc = MonoScreenCaptureService.instance
        val b64 = svc?.captureBase64()
        if (svc == null || b64 == null) {
            call.resolve(JSObject().put("ok", false)
                .put("reason", if (svc == null) "not_started" else "no_frame"))
            return
        }
        call.resolve(JSObject().put("ok", true).put("base64", b64)
            .put("width", svc.width).put("height", svc.height)
            .put("imageWidth", svc.imageWidth).put("imageHeight", svc.imageHeight)
            .put("mime", "image/jpeg"))
    }

    @PluginMethod
    fun stopScreenCapture(call: PluginCall) {
        MonoScreenCaptureService.instance?.stopCapture()
        MonoCursorOverlay.hide()
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun inputText(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        val text = call.getString("text") ?: return call.reject("text가 필요해요")
        call.resolve(JSObject().put("ok", svc.inputText(text)))
    }

    @PluginMethod
    fun goHome(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        call.resolve(JSObject().put("ok", svc.goHome()))
    }

    /** 오버레이 부엉이를 (x,y)로 이동시켜 클릭 지점 표시. */
    @PluginMethod
    fun moveOwl(call: PluginCall) {
        val x = call.getFloat("x") ?: return call.reject("x가 필요해요.")
        val y = call.getFloat("y") ?: return call.reject("y가 필요해요.")
        val label = call.getString("label")
        if (!MonoCursorOverlay.canDraw(context)) {
            call.resolve(JSObject().put("ok", false).put("overlay", false))
            return
        }
        MonoCursorOverlay.moveTo(context, x, y, label) { ok ->
            call.resolve(JSObject().put("ok", ok).put("overlay", ok))
        }
    }

    @PluginMethod
    fun hideOwl(call: PluginCall) {
        MonoCursorOverlay.hide()
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun sessionStatus(call: PluginCall) {
        call.resolve(JSObject()
            .put("accessibility", accessibilityEnabled())
            .put("capture", MonoScreenCaptureService.instance != null)
            .put("overlay", MonoCursorOverlay.canDraw(context))
            .put("statusOverlay", MonoStatusOverlay.canDraw(context))
            .put("pump", MonoWakeService.pumpHold))
    }

    // ---- 백그라운드 연속 실행 지원 ----

    /** 화면 조작 에이전트 루프(JS)를 백그라운드에서도 깨워주는 네이티브 펌프 시작/중지 */
    @PluginMethod
    fun startAgentPump(call: PluginCall) {
        try {
            MonoWakeService.startPump(context.applicationContext)
            call.resolve(JSObject().put("ok", true))
        } catch (e: Exception) {
            call.reject("백그라운드 펌프를 시작하지 못했어요: ${e.message}")
        }
    }

    @PluginMethod
    fun stopAgentPump(call: PluginCall) {
        try {
            MonoWakeService.stopPump(context.applicationContext)
            call.resolve(JSObject().put("ok", true))
        } catch (e: Exception) {
            call.resolve(JSObject().put("ok", false))
        }
    }

    /** 다른 앱 위에 뜨는 작업 상태 알약 표시/갱신/숨기기 */
    @PluginMethod
    fun showStatus(call: PluginCall) {
        val text = call.getString("text") ?: ""
        MonoStatusOverlay.show(context, text)
        call.resolve(JSObject().put("ok", true).put("overlay", MonoStatusOverlay.canDraw(context)))
    }

    @PluginMethod
    fun updateStatus(call: PluginCall) {
        val text = call.getString("text") ?: ""
        MonoStatusOverlay.update(context, text)
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun hideStatus(call: PluginCall) {
        MonoStatusOverlay.hide()
        call.resolve(JSObject().put("ok", true))
    }

    private fun showPickleOverlay(ctx: Context, targetX: Float, targetY: Float) {
        val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val pickle = TextView(ctx).apply {
            text = "🥒"
            textSize = 40f
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val size = (64 * ctx.resources.displayMetrics.density).toInt()
        val params = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            // 화면 아래쪽에서 출발
            this.x = (targetX - size / 2).toInt()
            this.y = ctx.resources.displayMetrics.heightPixels
        }
        wm.addView(pickle, params)

        val startY = params.y.toFloat()
        val endY = targetY - size / 2
        val durationMs = 550L
        val startTime = System.currentTimeMillis()
        val handler = Handler(Looper.getMainLooper())
        val interpolator = DecelerateInterpolator()

        fun frame() {
            val elapsed = System.currentTimeMillis() - startTime
            val t = (elapsed.toFloat() / durationMs).coerceIn(0f, 1f)
            val eased = interpolator.getInterpolation(t)
            params.y = (startY + (endY - startY) * eased).toInt()
            // 도착 직전 살짝 눌리는 클릭 연출
            val scale = if (t > 0.85f) 1f - (t - 0.85f) / 0.15f * 0.25f else 1f
            pickle.scaleX = scale
            pickle.scaleY = scale
            try {
                wm.updateViewLayout(pickle, params)
            } catch (_: IllegalArgumentException) {
                return // 이미 제거됨
            }
            if (t < 1f) {
                handler.postDelayed({ frame() }, 16)
            } else {
                handler.postDelayed({
                    try {
                        wm.removeView(pickle)
                    } catch (_: IllegalArgumentException) {
                        // 이미 제거됨
                    }
                }, 250)
            }
        }
        frame()
    }
}
