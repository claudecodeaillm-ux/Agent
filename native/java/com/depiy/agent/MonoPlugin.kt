package com.depiy.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.location.Geocoder
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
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
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback
import org.json.JSONArray
import java.util.Locale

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
@CapacitorPlugin(
    name = "MonoPlugin",
    permissions = [
        Permission(
            alias = "location",
            strings = [
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION
            ]
        )
    ]
)
class MonoPlugin : Plugin() {

    private val main = Handler(Looper.getMainLooper())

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
            .put("package", svc.activePackage())
            .put("width", w)
            .put("height", h)
        call.resolve(ret)
    }

    private fun fnum(call: PluginCall, key: String): Float? =
        call.getFloat(key) ?: call.getString(key)?.trim()?.toFloatOrNull()

    @PluginMethod
    fun clickAt(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        val x = fnum(call, "x") ?: return call.reject("x가 필요해요.")
        val y = fnum(call, "y") ?: return call.reject("y가 필요해요.")
        svc.clickAt(x, y) { ok ->
            val (sw, sh) = svc.screenBounds()
            call.resolve(
                JSObject().put("ok", ok)
                    .put("x", x).put("y", y)
                    .put("screenW", sw).put("screenH", sh)
            )
        }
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
     * 딥링크/외부 URL을 Android 인텐트(Intent.ACTION_VIEW)로 바로 연다.
     * "유튜브에서 OO 검색해줘" 같은 명령을 모델 호출 없이 0초에 여는 데 쓴다.
     * https 주소는 유튜브·쿠팡 등 설치된 앱의 앱 링크로 연결되고, 없으면 기본 브라우저로 열린다.
     */
    @PluginMethod
    fun openUrl(call: PluginCall) {
        val raw = (call.getString("url") ?: "").trim()
        val url = MonoBrowserUtils.safeHttpUrl(raw)
        if (url == null) {
            call.resolve(JSObject().put("ok", false).put("error", "http/https 주소만 열 수 있어요."))
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            val svc = service()
            if (svc != null) svc.startActivity(intent) else context.startActivity(intent)
            call.resolve(
                JSObject().put("ok", true).put("url", url)
                    .put("via", if (svc != null) "accessibility-intent" else "intent")
            )
        } catch (t: Throwable) {
            call.resolve(JSObject().put("ok", false).put("error", t.message ?: "URL을 열지 못했어요."))
        }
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

    /**
     * 접근성 서비스(Android 11+)가 연결돼 있으면 AccessibilityService.takeScreenshot 으로
     * 바로 캡처할 수 있으므로 MediaProjection 동의 팝업을 띄우지 않는다.
     * (접근성 권한을 한 번만 켜 두면 매번 "화면 공유" 팝업을 누를 필요가 없다)
     */
    private fun accessibilityScreenshotReady(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && service() != null
    }

    /** 화면 캡처 준비: 접근성 자동 캡처면 팝업 없이 즉시 성공, 아니면 MediaProjection 동의 창을 띄운다. */
    @PluginMethod
    fun requestScreenCapture(call: PluginCall) {
        if (accessibilityScreenshotReady()) {
            call.resolve(JSObject().put("ok", true).put("already", true).put("mode", "accessibility"))
            return
        }
        if (MonoScreenCaptureService.instance != null) {
            call.resolve(JSObject().put("ok", true).put("already", true).put("mode", "mediaprojection"))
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
        val maxW = call.getInt("maxWidth") ?: MonoScreenCaptureService.MAX_SEND_WIDTH
        val quality = call.getInt("quality") ?: 65
        // 1) 접근성 서비스 takeScreenshot 우선 (팝업 없음, Android 11+)
        val a11y = if (accessibilityScreenshotReady()) service() else null
        if (a11y != null) {
            try {
                a11y.captureScreenshot(maxW, quality) { shot ->
                    if (shot.ok && shot.base64 != null) {
                        call.resolve(JSObject().put("ok", true).put("base64", shot.base64)
                            .put("width", shot.width).put("height", shot.height)
                            .put("imageWidth", shot.imageWidth).put("imageHeight", shot.imageHeight)
                            .put("mime", "image/jpeg").put("mode", "accessibility"))
                        return@captureScreenshot
                    }
                    // 실패하면 MediaProjection 이 이미 떠 있을 때만 그쪽으로, 없으면 오류를 돌려준다
                    val mp = MonoScreenCaptureService.instance
                    if (mp != null) {
                        Thread {
                            val b64 = try { mp.captureBase64(maxW, quality) } catch (e: Exception) { null }
                            main.post {
                                if (b64 != null) {
                                    call.resolve(JSObject().put("ok", true).put("base64", b64)
                                        .put("width", mp.width).put("height", mp.height)
                                        .put("imageWidth", mp.imageWidth).put("imageHeight", mp.imageHeight)
                                        .put("mime", "image/jpeg").put("mode", "mediaprojection"))
                                } else {
                                    call.resolve(JSObject().put("ok", false).put("reason", "no_frame"))
                                }
                            }
                        }.start()
                    } else {
                        call.resolve(JSObject().put("ok", false).put("reason", "screenshot_failed").put("error", shot.error))
                    }
                }
            } catch (t: Throwable) {
                call.resolve(JSObject().put("ok", false).put("reason", "screenshot_failed")
                    .put("error", "${t.javaClass.simpleName}: ${t.message}"))
            }
            return
        }
        // 2) 접근성 서비스가 없거나 Android 10 이하일 때만 기존 MediaProjection 캡처
        val svc = MonoScreenCaptureService.instance
        if (svc == null) {
            call.resolve(JSObject().put("ok", false).put("reason", "not_started"))
            return
        }
        Thread {
            val b64 = try { svc.captureBase64(maxW, quality) } catch (e: Exception) { null }
            main.post {
                if (b64 == null) {
                    call.resolve(JSObject().put("ok", false).put("reason", "no_frame"))
                } else {
                    call.resolve(JSObject().put("ok", true).put("base64", b64)
                        .put("width", svc.width).put("height", svc.height)
                        .put("imageWidth", svc.imageWidth).put("imageHeight", svc.imageHeight)
                        .put("mime", "image/jpeg").put("mode", "mediaprojection"))
                }
            }
        }.start()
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
        val text = call.getString("text") ?: ""
        val submit = (call.getBoolean("submit") ?: false) || (call.getBoolean("enter") ?: false)
        val ok = svc.inputText(text, submit)
        call.resolve(JSObject().put("ok", ok))
    }

    @PluginMethod
    fun pressEnter(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        call.resolve(JSObject().put("ok", svc.submitText()))
    }

    /**
     * 설치된 앱을 이름(한글·영문·별칭·부분일치)으로 찾아 바로 실행한다.
     * 접근성 서비스가 켜져 있으면 접근성 서비스 컨텍스트에서 startActivity 한다
     * (Android 10+ 백그라운드 액티비티 시작 제한을 피하기에 더 안정적).
     * 꺼져 있으면 플러그인(앱) 컨텍스트로 폴백한다.
     * (Android 11+ 에서는 매니페스트 <queries> 에 MAIN/LAUNCHER 인텐트가 있어야 전체 목록을 본다.)
     */
    @PluginMethod
    fun launchApp(call: PluginCall) {
        val raw = (call.getString("name") ?: call.getString("app") ?: call.getString("text") ?: call.getString("query") ?: "").trim()
        if (raw.isEmpty()) return call.reject("앱 이름이 필요해요")
        try {
            val svc = service()
            if (svc != null) {
                val (ok, pkg, label) = svc.launchApp(raw)
                if (ok) call.resolve(JSObject().put("ok", true).put("packageName", pkg).put("label", label).put("via", "accessibility"))
                else call.resolve(JSObject().put("ok", false).put("reason", "not_found"))
                return
            }
            val pm = context.packageManager
            /* 기기 설정("설정", "갤럭시 설정", "settings" …)은 화면의 '설정' 버튼과 상관없이
               무조건 시스템 설정(com.android.settings)을 연다. */
            if (MonoAccessibilityService.isSettingsRequest(raw)) {
                try {
                    context.startActivity(MonoAccessibilityService.settingsIntent(pm))
                    call.resolve(JSObject().put("ok", true).put("packageName", "com.android.settings").put("label", "설정").put("via", "app"))
                } catch (t: Throwable) {
                    context.startActivity(MonoAccessibilityService.settingsActionIntent())
                    call.resolve(JSObject().put("ok", true).put("packageName", "com.android.settings").put("label", "설정").put("via", "app-intent"))
                }
                return
            }
            val hit = MonoAccessibilityService.findAppTarget(pm, raw)
            if (hit == null) {
                call.resolve(JSObject().put("ok", false).put("reason", "not_found"))
                return
            }
            val intent = pm.getLaunchIntentForPackage(hit.second)
                ?: Intent().setClassName(hit.second, hit.third)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            context.startActivity(intent)
            call.resolve(JSObject().put("ok", true).put("packageName", hit.second).put("label", hit.first).put("via", "app"))
        } catch (t: Throwable) {
            call.reject("앱을 실행하지 못했어요: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    @PluginMethod
    fun openApp(call: PluginCall) = launchApp(call)

    // ---- 비밀값 안전 저장소 (Android Keystore AES-GCM + SharedPreferences) ----

    private fun securePrefs(): android.content.SharedPreferences =
        context.getSharedPreferences("mono_secure", Context.MODE_PRIVATE)

    private fun secureAlias(key: String): String {
        val d = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
        return "k_" + d.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun secureMasterKey(): javax.crypto.SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey("mono_secure_master", null) as? javax.crypto.SecretKey)?.let { return it }
        val gen = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore")
        gen.init(
            android.security.keystore.KeyGenParameterSpec.Builder(
                "mono_secure_master",
                android.security.keystore.KeyProperties.PURPOSE_ENCRYPT or android.security.keystore.KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return gen.generateKey()
    }

    @PluginMethod
    fun secureSet(call: PluginCall) {
        val key = call.getString("key") ?: return call.reject("key가 필요해요")
        val value = call.getString("value") ?: return call.reject("value가 필요해요")
        try {
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, secureMasterKey())
            val iv = cipher.iv
            val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
            val blob = android.util.Base64.encodeToString(iv + ct, android.util.Base64.NO_WRAP)
            securePrefs().edit().putString(secureAlias(key), blob).apply()
            call.resolve(JSObject().put("ok", true))
        } catch (t: Throwable) {
            call.reject("보안 저장에 실패했어요: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    @PluginMethod
    fun secureGet(call: PluginCall) {
        val key = call.getString("key") ?: return call.reject("key가 필요해요")
        val blob = securePrefs().getString(secureAlias(key), null)
        if (blob == null) {
            call.resolve(JSObject().put("ok", true).put("value", org.json.JSONObject.NULL))
            return
        }
        try {
            val raw = android.util.Base64.decode(blob, android.util.Base64.NO_WRAP)
            if (raw.size < 13) return call.reject("저장된 값이 손상됐어요")
            val iv = raw.copyOfRange(0, 12)
            val ct = raw.copyOfRange(12, raw.size)
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, secureMasterKey(), javax.crypto.spec.GCMParameterSpec(128, iv))
            val plain = String(cipher.doFinal(ct), Charsets.UTF_8)
            call.resolve(JSObject().put("ok", true).put("value", plain))
        } catch (t: Throwable) {
            call.reject("보안 저장값을 읽지 못했어요: " + (t.message ?: t.javaClass.simpleName))
        }
    }

    @PluginMethod
    fun secureRemove(call: PluginCall) {
        val key = call.getString("key") ?: return call.reject("key가 필요해요")
        securePrefs().edit().remove(secureAlias(key)).apply()
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun goHome(call: PluginCall) {
        val svc = service() ?: return call.reject("접근성 서비스가 켜져 있지 않아요.")
        call.resolve(JSObject().put("ok", svc.goHome()))
    }

    /** 오버레이 핀 커서를 (x,y)로 이동시켜 클릭 지점 표시. */
    @PluginMethod
    fun moveOwl(call: PluginCall) {
        val x = fnum(call, "x") ?: return call.reject("x가 필요해요.")
        val y = fnum(call, "y") ?: return call.reject("y가 필요해요.")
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
        val a11yShot = accessibilityScreenshotReady()
        call.resolve(JSObject()
            .put("accessibility", accessibilityEnabled())
            .put("capture", MonoScreenCaptureService.instance != null || a11yShot)
            .put("mediaProjection", MonoScreenCaptureService.instance != null)
            .put("screenshot", a11yShot)
            .put("captureMode", if (a11yShot) "accessibility" else if (MonoScreenCaptureService.instance != null) "mediaprojection" else "none")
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

    // ---- 현재 위치 (날씨·지역 컨텍스트용) ----

    private fun hasLocationPermission(): Boolean {
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    /** 권한 팝업 없이 현재 위치 권한 보유 여부만 알려준다(앱 시작 시 조용한 갱신 판단용). */
    @PluginMethod
    fun hasLocationPermission(call: PluginCall) {
        call.resolve(JSObject().put("granted", hasLocationPermission()))
    }

    /**
     * 현재 위치와 지역 이름을 돌려준다.
     * 첫 호출에서 위치 권한이 없으면 런타임 권한 팝업을 한 번 띄우고,
     * 허용되면 LocationManager 로 좌표를 얻어 Geocoder(Locale.KOREAN)로 "대전 서구 괴정동" 같은
     * 지역명을 만들어 { ok: true, lat, lon, region } 을 반환한다.
     * silent=true 면 팝업 없이 { ok:false, permission:"denied" } 를 반환한다.
     */
    @PluginMethod
    fun getLocation(call: PluginCall) {
        if (!hasLocationPermission()) {
            if (call.getBoolean("silent", false) == true) {
                call.resolve(
                    JSObject().put("ok", false).put("permission", "denied").put("silent", true)
                        .put("message", "위치 권한이 아직 허용되지 않았어요.")
                )
                return
            }
            requestPermissionForAlias("location", call, "locationPermissionCallback")
            return
        }
        resolveLocation(call)
    }

    @PermissionCallback
    fun locationPermissionCallback(call: PluginCall) {
        if (!hasLocationPermission()) {
            call.resolve(
                JSObject().put("ok", false).put("permission", "denied")
                    .put("message", "위치 권한을 허용하지 않아 현재 위치를 알 수 없어요.")
            )
            return
        }
        resolveLocation(call)
    }

    @SuppressLint("MissingPermission")
    private fun lastKnownLocation(lm: LocationManager): Location? {
        var best: Location? = null
        try {
            for (provider in lm.getProviders(true)) {
                val loc = try {
                    lm.getLastKnownLocation(provider)
                } catch (_: Exception) {
                    null
                }
                if (loc != null && (best == null || loc.time > best!!.time)) best = loc
            }
        } catch (_: Exception) {
        }
        return best
    }

    @SuppressLint("MissingPermission")
    private fun pickLocationProvider(lm: LocationManager): String? {
        val providers = try {
            lm.getProviders(true)
        } catch (_: Exception) {
            emptyList()
        }
        // 실내에서도 빠르게 잡히는 NETWORK 를 우선하고, 없으면 GPS 를 쓴다.
        if (providers.contains(LocationManager.NETWORK_PROVIDER)) return LocationManager.NETWORK_PROVIDER
        if (providers.contains(LocationManager.GPS_PROVIDER)) return LocationManager.GPS_PROVIDER
        return providers.firstOrNull { it != LocationManager.PASSIVE_PROVIDER && it != "fused" }
    }

    private fun resolveLocation(call: PluginCall) {
        val act = activity ?: return call.reject("액티비티를 찾을 수 없어요")
        val lm = try {
            act.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        } catch (e: Exception) {
            call.resolve(
                JSObject().put("ok", false).put("reason", "no_location_manager")
                    .put("message", "이 기기에서 위치 서비스를 쓸 수 없어요.")
            )
            return
        }
        val cached = lastKnownLocation(lm)
        val fresh = cached != null && System.currentTimeMillis() - cached.time <= 60_000L
        if (fresh) {
            finishLocation(call, cached!!)
            return
        }
        val provider = pickLocationProvider(lm)
        if (provider == null) {
            if (cached != null) finishLocation(call, cached, stale = true)
            else call.resolve(
                JSObject().put("ok", false).put("reason", "no_location")
                    .put("message", "켜져 있는 위치 공급자가 없어 현재 위치를 확인하지 못했어요.")
            )
            return
        }
        var done = false
        var listenerRef: LocationListener? = null
        val timeout = Runnable {
            if (done) return@Runnable
            done = true
            try {
                listenerRef?.let { lm.removeUpdates(it) }
            } catch (_: Exception) {
            }
            val fallback = lastKnownLocation(lm) ?: cached
            if (fallback != null) {
                finishLocation(call, fallback, stale = true)
            } else {
                call.resolve(
                    JSObject().put("ok", false).put("reason", "timeout")
                        .put("message", "현재 위치를 확인하는 데 시간이 오래 걸려요.")
                )
            }
        }
        val listener = object : LocationListener {
            override fun onLocationChanged(location: Location) {
                if (done) return
                done = true
                main.removeCallbacks(timeout)
                try {
                    lm.removeUpdates(this)
                } catch (_: Exception) {
                }
                finishLocation(call, location)
            }

            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {}

            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        }
        listenerRef = listener
        try {
            lm.requestLocationUpdates(provider, 0L, 0f, listener, Looper.getMainLooper())
            main.postDelayed(timeout, 6000L)
        } catch (e: Exception) {
            if (cached != null) {
                finishLocation(call, cached, stale = true)
            } else {
                call.resolve(
                    JSObject().put("ok", false).put("reason", "request_failed")
                        .put("message", "위치를 요청하지 못했어요: ${e.message}")
                )
            }
        }
    }

    /** 좌표를 Geocoder(Locale.KOREAN)로 역지오코딩해 { ok, lat, lon, region } 을 돌려준다. */
    private fun finishLocation(call: PluginCall, loc: Location, stale: Boolean = false) {
        val lat = loc.latitude
        val lon = loc.longitude
        val accuracy = if (loc.hasAccuracy()) loc.accuracy.toDouble() else -1.0
        val timestamp = loc.time
        val appCtx = context.applicationContext
        Thread {
            var region = ""
            var geocoded = false
            try {
                @Suppress("DEPRECATION")
                val addresses = Geocoder(appCtx, Locale.KOREAN).getFromLocation(lat, lon, 1)
                val a = addresses?.firstOrNull()
                if (a != null) {
                    geocoded = true
                    region = MonoBrowserUtils.regionText(
                        a.adminArea, a.locality, a.subLocality, a.thoroughfare, a.featureName
                    )
                }
            } catch (_: Exception) {
            }
            main.post {
                val out = JSObject()
                    .put("ok", true)
                    .put("lat", lat)
                    .put("lon", lon)
                    .put("region", region)
                    .put("geocoded", geocoded)
                    .put("accuracy", accuracy)
                    .put("source", if (stale) "lastKnown" else "live")
                    .put("timestamp", timestamp)
                if (region.isBlank()) out.put("regionNote", "지역 이름은 확인하지 못했어요.")
                call.resolve(out)
            }
        }.start()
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
