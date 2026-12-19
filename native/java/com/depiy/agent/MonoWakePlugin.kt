package com.depiy.agent

import android.Manifest
import android.content.Intent
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import com.getcapacitor.JSObject
import com.getcapacitor.PermissionState
import com.getcapacitor.Plugin
import com.getcapacitor.PluginCall
import com.getcapacitor.PluginMethod
import com.getcapacitor.annotation.CapacitorPlugin
import com.getcapacitor.annotation.Permission
import com.getcapacitor.annotation.PermissionCallback

/**
 * 모노드피 네이티브 웨이크워드 플러그인.
 * WebView SpeechRecognition이 안 되는 APK에서 Android SpeechRecognizer로
 * 'hey mono / 헤이 모노 / 하이 모노'를 상시 청취한다.
 *
 * JS: const Wake = window.Capacitor.Plugins.MonoWake;
 *     await Wake.start(); await Wake.stop();
 *     Wake.addListener('wake', d => ...)  // { command }
 *     const { text } = await Wake.listenOnce();
 */
@CapacitorPlugin(
    name = "MonoWake",
    permissions = [Permission(strings = [Manifest.permission.RECORD_AUDIO], alias = "microphone")]
)
class MonoWakePlugin : Plugin() {

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var listening = false          // 상시 청취 중
    private var onceCall: PluginCall? = null
    private var restartPending = false

    override fun load() {
        super.load()
        MonoWakeService.onWake = { score ->
            // 오버레이가 명령을 듣는 중이면 빈 wake 이벤트는 보내지 않음 (명령 확정 시 전달)
            if (!MonoOverlay.showing) {
            val data = JSObject().put("command", "").put("score", score.toDouble()).put("model", "openwakeword")
            notifyListeners("wake", data)
            main.post {
                try { bridge.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('mono:wake',{detail:{command:''}}));", null) } catch (e: Exception) {}
            }
            }
        }
        MonoOverlay.onCommand = { command ->
            val data = JSObject().put("command", command).put("score", 1.0).put("model", "overlay")
            notifyListeners("wake", data)
            val esc = command.replace("\\", "\\\\").replace("'", "\\'")
            main.post {
                try { bridge.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('mono:wake',{detail:{command:'$esc'}}));", null) } catch (e: Exception) {}
            }
        }
        injectWrapper()
    }

    /** 오버레이 권한 상태: { granted } */
    @PluginMethod
    fun overlayStatus(call: PluginCall) {
        call.resolve(JSObject().put("granted", MonoOverlay.canDraw(context)))
    }

    /** 오버레이 권한 설정 화면 열기 (다른 앱 위에 표시) */
    @PluginMethod
    fun requestOverlay(call: PluginCall) {
        MonoOverlay.requestPermission(context)
        call.resolve(JSObject().put("ok", true)
            .put("granted", MonoOverlay.canDraw(context)))
    }

    /** 오버레이 미리보기/테스트 */
    @PluginMethod
    fun showOverlay(call: PluginCall) {
        if (!MonoOverlay.canDraw(context)) {
            MonoOverlay.requestPermission(context)
            call.reject("오버레이 권한이 필요해요. 설정에서 '다른 앱 위에 표시'를 허용해 주세요.")
            return
        }
        MonoOverlay.show(context)
        call.resolve(JSObject().put("ok", true))
    }

    /** 앱이 기대하는 window.MonoWake(listenOnce가 문자열 반환) 래퍼 주입 */
    private fun injectWrapper() {
        val js = """
            (function(){
              if(window.MonoWake && window.MonoWake._native) return;
              var p = window.Capacitor && window.Capacitor.Plugins && window.Capacitor.Plugins.MonoWake;
              if(!p) return;
              window.MonoWake = {
                _native: true,
                start: function(){ return p.start(); },
                stop: function(){ return p.stop(); },
                listenOnce: function(){ return p.listenOnce().then(function(r){ return (r && r.text) || ''; }); },
                addListener: function(ev, fn){ return p.addListener(ev, fn); },
                overlayStatus: function(){ return p.overlayStatus(); },
                requestOverlay: function(){ return p.requestOverlay(); },
                showOverlay: function(){ return p.showOverlay(); }
              };
            })();
        """.trimIndent()
        main.postDelayed({
            try { bridge.webView.evaluateJavascript(js, null) } catch (e: Exception) {}
        }, 500)
    }

    private fun clickSound() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            main.postDelayed({ try { tg.release() } catch (e: Exception) {} }, 300)
        } catch (e: Exception) {}
    }

    private fun wakeCommand(text: String): String? {
        val t = text.lowercase().trim()
        val patterns = listOf(
            Regex("^(hey|hi|hello)\\s*mono\\b[,.!?\\s]*(.*)$"),
            Regex("^(헤이|하이|해이)\\s*모노[,.!?\\s]*(.*)$"),
            Regex("^모노야[,.!?\\s]*(.*)$")
        )
        for (p in patterns) {
            val m = p.find(t) ?: continue
            return m.groupValues.getOrNull(2)?.trim() ?: ""
        }
        return null
    }

    private fun makeIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 1000L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
        }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (recognizer == null) {
            if (!SpeechRecognizer.isRecognitionAvailable(context)) return null
            recognizer = SpeechRecognizer.createSpeechRecognizer(context).apply {
                setRecognitionListener(listener)
            }
        }
        return recognizer
    }

    private fun beginListening() {
        val r = ensureRecognizer() ?: return
        try { r.startListening(makeIntent()) } catch (e: Exception) { scheduleRestart(800) }
    }

    private fun scheduleRestart(delayMs: Long) {
        if (!listening || restartPending) return
        restartPending = true
        main.postDelayed({
            restartPending = false
            if (listening) beginListening()
        }, delayMs)
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            onceCall?.let { call ->
                onceCall = null
                if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                    error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT) {
                    call.resolve(JSObject().put("text", ""))
                } else {
                    call.reject("음성 인식 오류 ($error)")
                }
                return
            }
            // 상시 청취: 오류 종류와 무관하게 잠시 쉬고 재시작
            val delay = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 600L
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> 3000L
                else -> 350L
            }
            scheduleRestart(delay)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!listening) return
            val texts = partialResults
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            for (t in texts) {
                val cmd = wakeCommand(t)
                if (cmd != null && cmd.isNotEmpty()) { fireWake(cmd); return }
            }
        }

        override fun onResults(results: Bundle?) {
            val texts = results
                ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
            onceCall?.let { call ->
                onceCall = null
                call.resolve(JSObject().put("text", texts.firstOrNull() ?: ""))
                return
            }
            if (listening) {
                for (t in texts) {
                    val cmd = wakeCommand(t)
                    if (cmd != null) { fireWake(cmd); return }
                }
                scheduleRestart(250)
            }
        }
    }

    private fun fireWake(command: String) {
        listening = false
        try { recognizer?.cancel() } catch (e: Exception) {}
        clickSound()
        val data = JSObject().put("command", command).put("score", 1.0).put("model", "speech-recognizer")
        notifyListeners("wake", data)
        val esc = command.replace("\\", "\\\\").replace("'", "\\'")
        main.post {
            try {
                bridge.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('mono:wake',{detail:{command:'$esc'}}));", null
                )
            } catch (e: Exception) {}
        }
    }

    @PluginMethod
    fun start(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "micPermissionCallback")
            return
        }
        startListening(call)
    }

    @PermissionCallback
    fun micPermissionCallback(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) startListening(call)
        else call.reject("마이크 권한이 필요해요.")
    }

    private fun startListening(call: PluginCall) {
        injectWrapper()
        if (!MonoOverlay.canDraw(context)) {
            // 다른 앱 위 오버레이를 쓰려면 권한 필요 -> 설정 화면 안내
            MonoOverlay.requestPermission(context)
        }
        // 상시 청취는 ForegroundService + openWakeWord(ONNX)가 담당
        val intent = android.content.Intent(context, MonoWakeService::class.java)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        call.resolve(JSObject().put("ok", true))
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        main.post {
            listening = false
            try { recognizer?.cancel() } catch (e: Exception) {}
            try {
                context.startService(
                    android.content.Intent(context, MonoWakeService::class.java).setAction("STOP")
                )
            } catch (e: Exception) {}
            call.resolve(JSObject().put("ok", true))
        }
    }

    @PluginMethod
    fun listenOnce(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "micOnceCallback")
            return
        }
        beginOnce(call)
    }

    @PermissionCallback
    fun micOnceCallback(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) beginOnce(call)
        else call.reject("마이크 권한이 필요해요.")
    }

    private fun beginOnce(call: PluginCall) {
        main.post {
            listening = false
            onceCall = call
            try { recognizer?.cancel() } catch (e: Exception) {}
            main.postDelayed({
                if (onceCall == null) return@postDelayed
                val r = ensureRecognizer()
                if (r == null) {
                    // 인식 서비스를 찾을 수 없을 때 응답이 영영 안 오면 듣는 중 상태로 멈추므로 거절한다
                    val c = onceCall
                    onceCall = null
                    c?.reject("이 기기에서는 음성 인식을 쓸 수 없어요")
                    return@postDelayed
                }
                try {
                    r.startListening(makeIntent())
                } catch (e: Exception) {
                    val c = onceCall
                    onceCall = null
                    c?.reject("음성 인식을 시작하지 못했어요: ${e.message}")
                }
            }, 200)
        }
    }

    override fun handleOnDestroy() {
        listening = false
        try { recognizer?.destroy() } catch (e: Exception) {}
        recognizer = null
        super.handleOnDestroy()
    }
}
