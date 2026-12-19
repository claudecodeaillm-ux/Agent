package com.depiy.agent

import android.Manifest
import android.content.Context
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

    // ---- 연속 음성 청취 (사용자가 끌 때까지 계속 듣는다) ----
    private var continuousRec: SpeechRecognizer? = null
    @Volatile private var continuousActive = false
    private var continuousRestartPending = false
    private var continuousFailStreak = 0
    private var continuousGen = 0L
    private var continuousSeq = 0
    private var wakeRequested = false      // JS가 hey mono(웨이크워드) 청취를 켜 둔 상태
    private val mutedStreams = ArrayList<Int>()

    // ---- 오프라인 음성 인식(Sherpa-ONNX Whisper-tiny) ----
    // 노래·영상이 멈추지 않게 AudioRecord 로 직접 듣는다(requestAudioFocus 없음).
    private var offlineCapture: OfflineSpeechCapture? = null
    private var offlineOnce: OfflineSpeechCapture? = null
    private var speechEngineActive = ""    // "sherpa" | "system" — 지금 도는 연속 청취 엔진
    private var onceOfflineActive = false

    override fun load() {
        super.load()
        // 오프라인 음성 모델(Whisper-tiny)이 있으면 미리 백그라운드에서 데워 둔다
        try { if (SherpaSpeech.enginePref(context) == SherpaSpeech.ENGINE_SHERPA) SherpaSpeech.warmup(context.applicationContext) } catch (e: Exception) {}
        // 저장된 웨이크워드 민감도를 먼저 적용해 서비스 시작 전부터 문턱이 맞도록 한다
        try {
            val lv = context.getSharedPreferences(MonoWakeService.PREFS_NAME, Context.MODE_PRIVATE)
                .getString(MonoWakeService.PREF_SENSITIVITY, null)
            if (lv != null) MonoWakeService.applySensitivity(lv)
        } catch (e: Exception) {}
        MonoWakeService.onWake = { score ->
            // 오버레이가 명령을 듣는 중이면 오버레이/대기시간 초과(onIdle) 쪽에서 이어서 이벤트를 보낸다
            if (!MonoOverlay.showing) {
                emitWake("", score.toDouble(), "openwakeword")
            }
        }
        MonoWakeService.onError = { msg ->
            emitWakeError(msg)
        }
        // 화면 조작 세션 백그라운드 펌프: WebView 가 백그라운드여도 JS 루프를 깨운다
        MonoWakeService.pumpTick = {
            main.post {
                try { bridge.webView.evaluateJavascript("window.__monoPump&&window.__monoPump()", null) } catch (e: Exception) {}
            }
        }
        MonoOverlay.onCommand = { command ->
            bringMainToFront()
            emitWake(command, 1.0, "overlay")
        }
        // 오버레이가 명령을 듣지 못하고 닫혔을 때: hey mono 는 감지됐으니 앱을 앞으로 가져와
        // 바로 연속 음성 청취(음성 패널)로 이어지게 한다.
        MonoOverlay.onIdle = {
            bringMainToFront()
            emitWake("", 1.0, "openwakeword")
        }
        injectWrapper()
    }

    private fun emitWake(command: String, score: Double, model: String) {
        val data = JSObject().put("command", command).put("score", score).put("model", model)
        notifyListeners("wake", data)
        val esc = command.replace("\\", "\\\\").replace("'", "\\'")
        main.post {
            try {
                bridge.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('mono:wake',{detail:{command:'$esc', source:'$model'}}));", null
                )
            } catch (e: Exception) {}
        }
    }

    private fun emitWakeError(message: String) {
        val data = JSObject().put("message", message)
        notifyListeners("wakeError", data)
        main.post {
            try {
                val esc = message.replace("\\", "\\\\").replace("'", "\\'")
                bridge.webView.evaluateJavascript(
                    "window.dispatchEvent(new CustomEvent('mono:wake-error',{detail:{message:'$esc'}}));", null
                )
            } catch (e: Exception) {}
        }
    }

    /** 다른 앱 위에 있을 때 메인 액티비티를 앞으로 가져온다 (오버레이 권한이 있으면 백그라운드에서도 허용) */
    private fun bringMainToFront() {
        try {
            val i = Intent(context, MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
            context.startActivity(i)
        } catch (e: Exception) {}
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
                startContinuousListening: function(){ return p.startContinuousListening(); },
                stopContinuousListening: function(){ return p.stopContinuousListening(); },
                continuousStatus: function(){ return p.continuousStatus(); },
                isContinuousListening: function(){ return p.continuousStatus().then(function(r){ return !!(r && r.active); }); },
                overlayStatus: function(){ return p.overlayStatus(); },
                requestOverlay: function(){ return p.requestOverlay(); },
                showOverlay: function(){ return p.showOverlay(); },
                wakeStatus: function(){ return p.wakeStatus ? p.wakeStatus() : Promise.resolve({}); },
                setSensitivity: function(o){ return p.setSensitivity ? p.setSensitivity(o) : Promise.resolve({ ok: true }); },
                bringToFront: function(){ return p.bringToFront ? p.bringToFront() : Promise.resolve({ ok: true }); },
                speechStatus: function(){ return p.speechStatus ? p.speechStatus() : Promise.resolve({}); },
                setSpeechEngine: function(o){ return p.setSpeechEngine ? p.setSpeechEngine(o) : Promise.resolve({ ok: true }); },
                recognizeMusic: function(o){ return p.recognizeMusic ? p.recognizeMusic(o || {}) : Promise.reject(new Error('이 APK에는 노래 인식이 없어요')); }
              };
            })();
        """.trimIndent()
        main.postDelayed({
            try { bridge.webView.evaluateJavascript(js, null) } catch (e: Exception) {}
        }, 500)
    }

    /** { running, model, lastScore, peakScore, sensitivity, threshold, strongThreshold, lastError, source, ... } */
    @PluginMethod
    fun wakeStatus(call: PluginCall) {
        call.resolve(JSObject()
            .put("running", MonoWakeService.running)
            .put("listening", MonoWakeService.listening)
            .put("model", MonoWakeService.engineModel)
            .put("lastScore", MonoWakeService.lastScore.toDouble())
            .put("peakScore", MonoWakeService.currentPeakScore().toDouble())
            .put("sensitivity", MonoWakeService.sensitivity)
            .put("threshold", MonoWakeService.threshold.toDouble())
            .put("strongThreshold", MonoWakeService.strongThreshold.toDouble())
            .put("lastError", MonoWakeService.lastError)
            .put("source", MonoWakeService.audioSource)
            .put("pumping", MonoWakeService.pumpHold)
            .put("micYielded", MonoWakeService.micYielded)
            .put("wakeWanted", MonoWakeService.wakeWanted)
            .put("wakeRequested", wakeRequested)
            .put("overlay", MonoOverlay.canDraw(context))
        )
    }

    /** 웨이크워드 민감도 설정: call.getString("level") = "low" | "normal" | "high" */
    @PluginMethod
    fun setSensitivity(call: PluginCall) {
        val raw = call.getString("level") ?: call.getString("sensitivity") ?: MonoWakeService.SENS_NORMAL
        val lv = when (raw.lowercase()) {
            MonoWakeService.SENS_LOW -> MonoWakeService.SENS_LOW
            MonoWakeService.SENS_HIGH -> MonoWakeService.SENS_HIGH
            else -> MonoWakeService.SENS_NORMAL
        }
        try {
            context.getSharedPreferences(MonoWakeService.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(MonoWakeService.PREF_SENSITIVITY, lv).apply()
        } catch (e: Exception) {}
        MonoWakeService.applySensitivity(lv)
        call.resolve(JSObject().put("ok", true)
            .put("sensitivity", MonoWakeService.sensitivity)
            .put("threshold", MonoWakeService.threshold.toDouble())
            .put("strongThreshold", MonoWakeService.strongThreshold.toDouble()))
    }

    @PluginMethod
    fun bringToFront(call: PluginCall) {
        bringMainToFront()
        call.resolve(JSObject().put("ok", true))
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
            // Activity 가 백그라운드로 내려가도 인식기가 유지되도록 애플리케이션 컨텍스트를 쓴다
            recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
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
        wakeRequested = true
        MonoWakeService.wakeWanted = true
        injectWrapper()
        // Android 14+ 마이크 FGS 는 앱이 포그라운드(while-in-use)일 때만 시작할 수 있다.
        // 오버레이 권한 설정 화면을 먼저 열면 앱이 곧바로 백그라운드로 가서 레이스가 나므로
        // 반드시 서비스를 먼저 시작하고, 권한 설정 화면은 잠시 뒤에 연다.
        val started = try {
            val intent = Intent(context, MonoWakeService::class.java).setAction(MonoWakeService.ACTION_WAKE_ON)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
            true
        } catch (t: Throwable) {
            MonoWakeService.lastError = "웨이크워드 서비스를 시작하지 못했어요: ${t.message}"
            emitWakeError(MonoWakeService.lastError)
            false
        }
        if (!started) {
            wakeRequested = false
            MonoWakeService.wakeWanted = false
            call.reject(MonoWakeService.lastError.ifEmpty { "웨이크워드 서비스를 시작하지 못했어요" })
            return
        }
        if (!MonoOverlay.canDraw(context)) {
            main.postDelayed({ try { MonoOverlay.requestPermission(context) } catch (e: Exception) {} }, 350)
        }
        call.resolve(JSObject().put("ok", true).put("overlay", MonoOverlay.canDraw(context)))
    }

    @PluginMethod
    fun stop(call: PluginCall) {
        main.post {
            listening = false
            wakeRequested = false
            MonoWakeService.wakeWanted = false
            try { recognizer?.cancel() } catch (e: Exception) {}
            // 연속 청취·화면 조작 펌프 중에는 포그라운드 서비스(마이크 타입)를 유지한다
            if (!continuousActive) sendStopToWakeService()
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
            // 연속 청취 중이면 잠시 멈추고 1회 듣기로 넘어간다 (인식기 두 개가 마이크를 다투지 않게)
            if (continuousActive) stopContinuousInternal()
            listening = false
            onceCall = call
            onceOfflineActive = false
            try { recognizer?.cancel() } catch (e: Exception) {}
            main.postDelayed({
                if (onceCall !== call) return@postDelayed
                // 기본: 노래·영상이 안 멈추는 오프라인 Sherpa-ONNX. 모델이 없거나 설정이 system 이면 기존 경로.
                if (useSherpa()) {
                    beginOnceOffline(call)
                    return@postDelayed
                }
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

    // ================= 오프라인 음성 인식 (Sherpa-ONNX Whisper-tiny) =================
    // Android 기본 SpeechRecognizer 는 켜질 때마다 오디오 포커스를 가져가 유튜브·음악을 멈추고,
    // 클라우드 API 일일 한도도 있다. AudioRecord 로 직접 마이크를 읽고(VAD → 로컬 Whisper)
    // 오디오 포커스를 절대 요청하지 않아 재생이 이어지고, 횟수 제한도 없다.

    /** 설정(pref)이 sherpa 이고 모델이 APK 에 있을 때만 오프라인 엔진을 쓴다. */
    private fun useSherpa(): Boolean {
        if (SherpaSpeech.enginePref(context) != SherpaSpeech.ENGINE_SHERPA) return false
        return SherpaSpeech.available(context)
    }

    private fun beginOnceOffline(call: PluginCall) {
        if (MonoOverlay.showing) { try { MonoOverlay.dismiss() } catch (e: Exception) {} }
        onceOfflineActive = true
        MonoWakeService.micYielded = true
        val cap = OfflineSpeechCapture(
            context.applicationContext,
            continuous = false,
            totalTimeoutMs = 12000,
            partialEnabled = false,
            onResult = { text ->
                main.post {
                    if (onceCall === call) {
                        onceCall = null
                        onceOfflineActive = false
                        offlineOnce = null
                        MonoWakeService.micYielded = false
                        call.resolve(JSObject().put("text", text).put("engine", "sherpa"))
                    }
                }
            },
            onError = { msg ->
                main.post {
                    if (onceCall === call) {
                        onceCall = null
                        onceOfflineActive = false
                        offlineOnce = null
                        MonoWakeService.micYielded = false
                        call.reject("음성 인식 오류: $msg")
                    }
                }
            },
            onTimeout = {
                main.post {
                    if (onceCall === call) {
                        onceCall = null
                        onceOfflineActive = false
                        offlineOnce = null
                        MonoWakeService.micYielded = false
                        call.resolve(JSObject().put("text", "").put("engine", "sherpa"))
                    }
                }
            }
        )
        offlineOnce = cap
        cap.start()
    }

    /** { pref, engine, sherpaAvailable, assetModel, loaded, lastError } */
    @PluginMethod
    fun speechStatus(call: PluginCall) {
        val pref = SherpaSpeech.enginePref(context)
        call.resolve(JSObject()
            .put("pref", pref)
            .put("engine", if (useSherpa()) "sherpa" else "system")
            .put("sherpaAvailable", SherpaSpeech.available(context))
            .put("assetModel", SherpaSpeech.assetModelPresent(context))
            .put("loaded", SherpaSpeech.isLoaded())
            .put("lastError", SherpaSpeech.lastError))
    }

    /** 오프라인 음성 인식 엔진 선택: { engine: "sherpa" | "system" } */
    @PluginMethod
    fun setSpeechEngine(call: PluginCall) {
        val raw = call.getString("engine") ?: call.getString("mode") ?: SherpaSpeech.ENGINE_SHERPA
        val e = if (raw == SherpaSpeech.ENGINE_SYSTEM) SherpaSpeech.ENGINE_SYSTEM else SherpaSpeech.ENGINE_SHERPA
        SherpaSpeech.setEnginePref(context, e)
        if (e == SherpaSpeech.ENGINE_SHERPA) SherpaSpeech.warmup(context.applicationContext)
        call.resolve(JSObject().put("ok", true).put("engine", e).put("pref", e)
            .put("sherpaAvailable", SherpaSpeech.available(context)))
    }

    // ---- 오픈소스 Shazam 음악 인식: recognizeMusic ----
    @PluginMethod
    fun recognizeMusic(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "micMusicCallback")
            return
        }
        startMusicRecognition(call)
    }

    @PermissionCallback
    fun micMusicCallback(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) startMusicRecognition(call)
        else call.reject("마이크 권한이 필요해요.")
    }

    private fun startMusicRecognition(call: PluginCall) {
        main.post {
            // 다른 청취가 마이크를 쓰고 있으면 잠시 멈춘다
            if (continuousActive) stopContinuousInternal()
            if (onceOfflineActive) {
                try { offlineOnce?.cancel() } catch (e: Exception) {}
                offlineOnce = null
                onceOfflineActive = false
                onceCall?.let { c -> onceCall = null; c.reject("노래 인식을 시작했어요") }
                MonoWakeService.micYielded = false
            }
            listening = false
            try { recognizer?.cancel() } catch (e: Exception) {}
            val dur = call.getInt("durationMs") ?: MonoMusicRecognizer.DEFAULT_DURATION_MS
            val started = MonoMusicRecognizer.recognize(
                context.applicationContext,
                durationMs = dur,
                onProgress = { msg ->
                    val d = JSObject().put("state", msg)
                    notifyListeners("musicState", d)
                    dispatchWeb("mono:music-state", d)
                },
                callback = { res ->
                    main.post {
                        val out = JSObject()
                            .put("ok", true)
                            .put("found", res.found)
                            .put("title", res.match?.title ?: "")
                            .put("artist", res.match?.artist ?: "")
                            .put("album", res.match?.album ?: "")
                            .put("releaseDate", res.match?.releaseDate ?: "")
                            .put("genre", res.match?.genre ?: "")
                            .put("coverArt", res.match?.coverArt ?: "")
                            .put("shazamUrl", res.match?.shazamUrl ?: "")
                            .put("message", res.message)
                            .put("statusCode", res.statusCode)
                            .put("engine", "shazam-oss")
                        call.resolve(out)
                    }
                }
            )
            if (!started) {
                // 이미 다른 인식이 돌고 있으면 recognize() 가 callback 을 즉시 불렀다
            }
        }
    }

    // ---- 연속 음성 청취 (startContinuousListening / stopContinuousListening) ----
    //
    // Android 내장 SpeechRecognizer는 한 문장이 끝나면 onResults/onError로 스스로 멈춘다.
    // 그래서 결과·오류·종료마다 짧은 간격으로 다시 startListening해서 끄기 전까지 계속 듣는다.
    // 침묵(no-match/timeout)은 오류로 세지 않고 빠르게 재시작하고, 실제 오류는 점점 긴
    // 백오프를 둔다. 같은 오류가 연속되면 인식기를 새로 만들어 망가진 인스턴스를 버린다.
    // 이벤트: continuousResult {text, seq} / continuousPartial {text} / continuousState {state, active, message?}

    private fun continuousAvailable(): Boolean {
        if (useSherpa()) return true
        return try { SpeechRecognizer.isRecognitionAvailable(context) } catch (e: Exception) { false }
    }

    private fun continuousIntent(): Intent =
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            // 문장이 끝나면 빨리 확정하고 다음 발화를 받도록 짧게
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 400L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 750L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 450L)
        }

    private fun ensureContinuousRecognizer(): SpeechRecognizer? {
        continuousRec?.let { return it }
        if (!continuousAvailable()) return null
        return try {
            // 다른 앱 화면을 조작하는 동안(액티비티가 백그라운드)에도 유지되도록 applicationContext 사용
            SpeechRecognizer.createSpeechRecognizer(context.applicationContext).also {
                it.setRecognitionListener(continuousListener)
                continuousRec = it
            }
        } catch (e: Exception) {
            null
        }
    }

    private fun dispatchWeb(eventName: String, data: JSObject) {
        val js = "window.dispatchEvent(new CustomEvent('" + eventName + "',{detail:" + data.toString() + "}));"
        main.post {
            try { bridge.webView.evaluateJavascript(js, null) } catch (e: Exception) {}
        }
    }

    private fun emitContinuousState(stateName: String, message: String? = null, active: Boolean = continuousActive) {
        val d = JSObject().put("state", stateName).put("active", active)
        if (!message.isNullOrEmpty()) d.put("message", message)
        notifyListeners("continuousState", d)
        dispatchWeb("mono:voice-state", d)
    }

    private fun emitContinuousPartial(text: String) {
        val d = JSObject().put("text", text)
        notifyListeners("continuousPartial", d)
        dispatchWeb("mono:voice-partial", d)
    }

    private fun emitContinuousResult(text: String) {
        continuousSeq += 1
        val d = JSObject().put("text", text).put("seq", continuousSeq)
        notifyListeners("continuousResult", d)
        dispatchWeb("mono:voice-result", d)
    }

    /** SpeechRecognizer가 시작·종료 때 내는 비프음 최소화: 알림·시스템 스트림을 세션 동안만 뮤트 */
    private fun muteBeeps(mute: Boolean) {
        val am = try { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager } catch (e: Exception) { null } ?: return
        if (mute) {
            if (mutedStreams.isNotEmpty()) return
            for (stream in intArrayOf(AudioManager.STREAM_NOTIFICATION, AudioManager.STREAM_SYSTEM)) {
                try {
                    if (!am.isStreamMute(stream)) {
                        am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, 0)
                        mutedStreams.add(stream)
                    }
                } catch (e: Exception) {}
            }
        } else {
            for (stream in mutedStreams) {
                try { am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, 0) } catch (e: Exception) {}
            }
            mutedStreams.clear()
        }
    }

    private fun startWakeServiceForHold() {
        try {
            val it = Intent(context, MonoWakeService::class.java).setAction(MonoWakeService.ACTION_HOLD)
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                try { context.startForegroundService(it) } catch (e: Exception) { context.startService(it) }
            } else {
                context.startService(it)
            }
        } catch (e: Exception) {}
    }

    private fun sendStopToWakeService() {
        // 액션 STOP: 펌프나 연속 청취가 서비스를 쓰고 있으면 서비스가 스스로 유지되고,
        // 없으면 종료한다. (백그라운드에서 startService 가 막히면 stopService 로 내린다)
        try {
            MonoWakeService.sendAction(context, MonoWakeService.ACTION_STOP)
        } catch (e: Exception) {}
    }

    private fun stopWakeServiceQuietly() {
        try {
            context.stopService(Intent(context, MonoWakeService::class.java))
        } catch (e: Exception) {}
    }

    @PluginMethod
    fun startContinuousListening(call: PluginCall) {
        if (getPermissionState("microphone") != PermissionState.GRANTED) {
            requestPermissionForAlias("microphone", call, "micContinuousCallback")
            return
        }
        beginContinuous(call)
    }

    @PermissionCallback
    fun micContinuousCallback(call: PluginCall) {
        if (getPermissionState("microphone") == PermissionState.GRANTED) beginContinuous(call)
        else call.reject("마이크 권한이 필요해요.")
    }

    private fun beginContinuous(call: PluginCall) {
        main.post {
            onceCall?.let { c ->
                onceCall = null
                c.reject("연속 청취로 전환됐어요")
            }
            if (continuousActive) {
                call.resolve(JSObject().put("ok", true).put("active", true).put("already", true))
                return@post
            }
            // 기본: 오프라인 Sherpa-ONNX(AudioRecord 직접, 오디오 포커스 없음 → 노래·영상 안 멈춤)
            if (useSherpa()) {
                // 웨이크 오버레이가 명령을 듣고 있었다면 정리하고 마이크를 넘겨받는다
                if (MonoOverlay.showing) { try { MonoOverlay.dismiss() } catch (e: Exception) {} }
                beginContinuousOffline(call)
                return@post
            }
            if (ensureContinuousRecognizer() == null) {
                call.reject("이 기기에서는 음성 인식을 쓸 수 없어요")
                return@post
            }
            // 웨이크 오버레이가 명령을 듣고 있었다면 정리하고 마이크를 넘겨받는다
            if (MonoOverlay.showing) { try { MonoOverlay.dismiss() } catch (e: Exception) {} }
            speechEngineActive = "system"
            continuousActive = true
            continuousRestartPending = false
            continuousFailStreak = 0
            // continuousSeq는 세션을 넘어 계속 증가시킨다. (중지→재개 뒤에도 JS의 seq 중복 제거와
            // 어긋나지 않도록 여기서 0으로 되돌리지 않는다)
            continuousGen += 1
            val gen = continuousGen
            // 웨이크워드 마이크를 양보시키고, 앱이 백그라운드로 가도 마이크를 쓸 수 있게
            // 포그라운드 서비스(마이크 타입)를 유지한다.
            MonoWakeService.micYielded = true
            startWakeServiceForHold()
            muteBeeps(true)
            emitContinuousState("listening", null, true)
            try {
                val r = continuousRec
                if (r == null) {
                    emitContinuousState("error", "음성 인식기를 만들지 못했어요", true)
                    scheduleContinuousRestart(600, gen)
                } else {
                    // 웨이크워드 AudioRecord 가 마이크를 놓을 시간을 조금 준 뒤 시작한다
                    main.postDelayed({
                        if (!continuousActive || gen != continuousGen) return@postDelayed
                        try { r.startListening(continuousIntent()) } catch (e: Exception) { scheduleContinuousRestart(500, gen) }
                    }, 220)
                }
            } catch (e: Exception) {
                scheduleContinuousRestart(500, gen)
            }
            call.resolve(JSObject().put("ok", true).put("active", true))
        }
    }

    @PluginMethod
    fun stopContinuousListening(call: PluginCall) {
        main.post {
            stopContinuousInternal()
            call.resolve(JSObject().put("ok", true).put("active", false))
        }
    }

    private fun beginContinuousOffline(call: PluginCall) {
        continuousActive = true
        continuousRestartPending = false
        continuousFailStreak = 0
        continuousGen += 1
        val gen = continuousGen
        speechEngineActive = "sherpa"
        MonoWakeService.micYielded = true
        startWakeServiceForHold()
        muteBeeps(false)   // 오프라인 엔진은 SpeechRecognizer 비프음이 없으니 스트림 뮤트 불필요
        emitContinuousState("listening", null, true)
        val cap = OfflineSpeechCapture(
            context.applicationContext,
            continuous = true,
            silenceMs = 700,
            onState = { st, msg ->
                main.post {
                    if (continuousActive && gen == continuousGen && (st == "listening" || st == "processing")) {
                        emitContinuousState(st, msg, true)
                    }
                }
            },
            onPartial = { text ->
                main.post { if (continuousActive && gen == continuousGen) emitContinuousPartial(text) }
            },
            onResult = { text ->
                main.post { if (continuousActive && gen == continuousGen) emitContinuousResult(text) }
            },
            onError = { msg ->
                main.post {
                    if (continuousActive && gen == continuousGen) emitContinuousState("error", msg, true)
                }
            }
        )
        offlineCapture = cap
        cap.start()
        call.resolve(JSObject().put("ok", true).put("active", true).put("engine", "sherpa"))
    }

    /** { active, available, engine, pref, sherpaAvailable } */
    @PluginMethod
    fun continuousStatus(call: PluginCall) {
        call.resolve(JSObject().put("active", continuousActive).put("available", continuousAvailable())
            .put("engine", if (continuousActive) speechEngineActive else if (useSherpa()) "sherpa" else "system")
            .put("pref", SherpaSpeech.enginePref(context))
            .put("sherpaAvailable", SherpaSpeech.available(context)))
    }

    private fun stopContinuousInternal() {
        val was = continuousActive
        continuousActive = false
        continuousGen += 1
        continuousRestartPending = false
        continuousFailStreak = 0
        try { offlineCapture?.cancel() } catch (e: Exception) {}
        offlineCapture = null
        try { continuousRec?.cancel() } catch (e: Exception) {}
        try { continuousRec?.destroy() } catch (e: Exception) {}
        continuousRec = null
        speechEngineActive = ""
        muteBeeps(false)
        // 웨이크워드 마이크 양보 해제. 웨이크워드 청취를 켜 둔 상태면 서비스가 다시 듣고,
        // 아니면 포그라운드 서비스를 내려 알림도 사라지게 한다.
        MonoWakeService.micYielded = false
        if (wakeRequested || MonoWakeService.pumpHold) startWakeServiceForHold() else stopWakeServiceQuietly()
        if (was) emitContinuousState("stopped", null, false)
    }

    private fun scheduleContinuousRestart(delayMs: Long, gen: Long) {
        if (!continuousActive || gen != continuousGen || continuousRestartPending) return
        continuousRestartPending = true
        main.postDelayed({
            if (gen != continuousGen) return@postDelayed
            continuousRestartPending = false
            if (!continuousActive) return@postDelayed
            val r = ensureContinuousRecognizer()
            if (r == null) {
                emitContinuousState("error", "이 기기에서는 음성 인식을 쓸 수 없어요", false)
                stopContinuousInternal()
                return@postDelayed
            }
            try {
                r.startListening(continuousIntent())
            } catch (e: Exception) {
                continuousFailStreak += 1
                scheduleContinuousRestart(minOf(500L + continuousFailStreak * 400L, 3000L), gen)
            }
        }, delayMs)
    }

    private val continuousListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (continuousActive) emitContinuousState("listening", null, true)
        }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {
            if (continuousActive) emitContinuousState("processing", null, true)
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onError(error: Int) {
            if (!continuousActive) return
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                emitContinuousState("error", "마이크 권한이 없어요", false)
                stopContinuousInternal()
                return
            }
            val gen = continuousGen
            val silence = error == SpeechRecognizer.ERROR_NO_MATCH ||
                error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
            if (silence) {
                // 아무 말도 안 한 것은 정상 — 짧게 쉬고 바로 다시 듣는다
                continuousFailStreak = 0
                scheduleContinuousRestart(180, gen)
                return
            }
            continuousFailStreak += 1
            val delay = when (error) {
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> 650L
                SpeechRecognizer.ERROR_CLIENT,
                SpeechRecognizer.ERROR_SERVER,
                SpeechRecognizer.ERROR_NETWORK,
                SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> minOf(350L + continuousFailStreak * 500L, 4000L)
                else -> minOf(350L + continuousFailStreak * 400L, 3000L)
            }
            // ERROR_CLIENT 등으로 인식기 인스턴스가 망가진 경우가 있어 연속 실패하면 새로 만든다
            if (continuousFailStreak >= 3) {
                val dead = continuousRec
                continuousRec = null
                continuousFailStreak = 0
                main.post { try { dead?.destroy() } catch (e: Exception) {} }
            }
            if (delay >= 800L) emitContinuousState("restarting", null, true)
            scheduleContinuousRestart(delay, gen)
        }

        override fun onPartialResults(partialResults: Bundle?) {
            if (!continuousActive) return
            val texts = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
            val text = texts.firstOrNull { it != null && it.isNotBlank() }?.trim().orEmpty()
            if (text.isNotEmpty()) emitContinuousPartial(text)
        }

        override fun onResults(results: Bundle?) {
            if (!continuousActive) return
            val gen = continuousGen
            val texts = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: arrayListOf()
            val text = texts.firstOrNull { it != null && it.isNotBlank() }?.trim().orEmpty()
            continuousFailStreak = 0
            if (text.isNotEmpty()) emitContinuousResult(text)
            emitContinuousState("listening", null, true)
            scheduleContinuousRestart(200, gen)
        }
    }

    override fun handleOnDestroy() {
        listening = false
        wakeRequested = false
        if (continuousActive) stopContinuousInternal()
        try { offlineOnce?.cancel() } catch (e: Exception) {}
        offlineOnce = null
        onceOfflineActive = false
        try { recognizer?.destroy() } catch (e: Exception) {}
        recognizer = null
        super.handleOnDestroy()
    }
}
