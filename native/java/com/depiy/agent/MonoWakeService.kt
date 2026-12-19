package com.depiy.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import kotlin.math.abs

/**
 * 'hey mono' 상시 청취 + 화면 조작 에이전트 백그라운드 펌프를 담당하는 ForegroundService.
 *
 * - AudioRecord 16kHz -> openWakeWord(ONNX) 추론 -> 감지 시 똑딱 소리 + 오버레이 + 'wake' 이벤트.
 * - 화면 조작 세션(JS 에이전트 루프)이 다른 앱 위에서도 계속 돌도록, 네이티브에서 주기적으로
 *   WebView 의 window.__monoPump() 를 호출해 준다(액션 PUMP_ON/PUMP_OFF). 백그라운드에서
 *   WebView 타이머가 스로틀되어도 펌프는 evaluateJavascript 로 JS 를 직접 깨운다.
 * - 액션:
 *     WAKE_ON  : hey mono 상시 청취를 원함 (설정 토글 ON)
 *     HOLD     : 연속 음성 청취/펌프가 서비스를 유지하도록 깨워 둠
 *     PUMP_ON  : 화면 조작 펌프 시작
 *     PUMP_OFF : 화면 조작 펌프 중지
 *     STOP     : hey mono 끔 (다른 용도로 서비스가 필요하면 유지)
 */
class MonoWakeService : Service() {

    companion object {
        var onWake: ((Float) -> Unit)? = null
        var onError: ((String) -> Unit)? = null
        /** WebView 의 window.__monoPump() 를 호출하는 콜백 (MonoWakePlugin 이 설정) */
        @Volatile var pumpTick: (() -> Unit)? = null

        @Volatile var running = false
        /** 연속 음성 청취(MonoWakePlugin.startContinuousListening)가 마이크를 쓰는 동안 true */
        @Volatile var micYielded = false
        /** 화면 조작 에이전트 펌프가 도는 중 */
        @Volatile var pumpHold = false
        /** hey mono 상시 청취를 원함 (설정 토글 ON) */
        @Volatile var wakeWanted = false

        /** 진단용 상태 (JS wakeStatus 로 확인) */
        @Volatile var lastScore = 0f
        @Volatile var lastError = ""
        @Volatile var engineModel = ""
        @Volatile var audioSource = ""
        @Volatile var listening = false

        const val ACTION_WAKE_ON = "WAKE_ON"
        const val ACTION_HOLD = "HOLD"
        const val ACTION_PUMP_ON = "PUMP_ON"
        const val ACTION_PUMP_OFF = "PUMP_OFF"
        const val ACTION_STOP = "STOP"

        private const val CHANNEL_ID = "mono_wake"
        private const val NOTIF_ID = 2026
        private const val TAG = "MonoWakeService"

        // 실제 목소리(한국어 억양 포함)에서 합성음 검증(≥0.9)보다 점수가 낮게 나오는 것을 고려해
        // 공식 예시(0.5)보다 낮추되, 2프레임 연속이거나 강한 점수(0.6↑)일 때만 깨운다.
        // (헷갈리는 구절·노이즈 측정값은 0.02 미만)
        const val THRESHOLD = 0.35f
        const val STRONG_THRESHOLD = 0.6f
        const val DEBOUNCE_MS = 2500L
        private const val PUMP_INTERVAL_MS = 110L
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1280

        fun startPump(context: Context) = sendAction(context, ACTION_PUMP_ON)
        fun stopPump(context: Context) = sendAction(context, ACTION_PUMP_OFF)

        fun sendAction(context: Context, action: String) {
            val i = Intent(context, MonoWakeService::class.java).setAction(action)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(i)
                } else {
                    context.startService(i)
                }
            } catch (t: Throwable) {
                // 이미 포그라운드 서비스가 돌고 있으면 startService 로도 onStartCommand 가 전달된다
                try { context.startService(i) } catch (_: Throwable) {}
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private var thread: Thread? = null
    @Volatile private var stopFlag = false
    private var lastWakeAt = 0L
    private var foregroundStarted = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var pumpRunnable: Runnable? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        var stopNow = false
        when (action) {
            ACTION_STOP -> {
                wakeWanted = false
                if (!micYielded && !pumpHold) stopNow = true
            }
            ACTION_PUMP_ON -> pumpHold = true
            ACTION_PUMP_OFF -> {
                pumpHold = false
                if (!wakeWanted && !micYielded) stopNow = true
            }
            ACTION_HOLD -> { /* 서비스 유지만 */ }
            ACTION_WAKE_ON -> wakeWanted = true
            else -> wakeWanted = true   // null(재시작 포함)
        }
        if (stopNow) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!ensureForeground()) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (action == ACTION_WAKE_ON || action == null) {
            if (!running) startListenThread()
        }
        if (pumpHold) startPumpLoop() else stopPumpLoop()
        updateNotification()
        return START_STICKY
    }

    private fun startListenThread() {
        running = true
        stopFlag = false
        lastError = ""
        lastScore = 0f
        thread = Thread({ listenLoop() }, "mono-wake-listen").apply { isDaemon = true; start() }
    }

    private fun notificationText(): String = when {
        pumpHold && micYielded -> "화면을 조작하는 중이에요 · 말하면 바로 실행해요"
        pumpHold -> "화면을 조작하는 중이에요 · 다른 앱에서도 계속 실행해요"
        micYielded -> "연속 청취 중 · 끄려면 모노드피에서 중지하세요"
        wakeWanted -> "\"hey mono\"라고 불러보세요"
        else -> "모노드피가 실행 중이에요"
    }

    private fun buildNotification(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "모노드피 웨이크워드", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, MonoWakeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val b = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("모노드피")
            .setContentText(notificationText())
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
        if (wakeWanted || micYielded) {
            @Suppress("DEPRECATION")
            b.addAction(0, "끄기", stopIntent)
        }
        return b.build()
    }

    /** Android 14+ FGS 시작 제한(SecurityException 등)을 잡아 JS 에 오류를 전달한다. */
    private fun ensureForeground(): Boolean {
        try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, notif)
            }
            foregroundStarted = true
            acquireWakeLock()
            return true
        } catch (t: Throwable) {
            val msg = "포그라운드 서비스를 시작하지 못했어요: ${t.javaClass.simpleName}: ${t.message}"
            lastError = msg
            Log.e(TAG, msg, t)
            notifyError(msg)
            return false
        }
    }

    private fun updateNotification() {
        if (!foregroundStarted) return
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {}
    }

    private fun acquireWakeLock() {
        try {
            if (wakeLock?.isHeld == true) return
            val pm = getSystemService(PowerManager::class.java) ?: return
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "monodepiy:agentservice").apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Throwable) {}
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (_: Throwable) {}
        wakeLock = null
    }

    private fun notifyError(msg: String) {
        try { onError?.invoke(msg) } catch (_: Throwable) {}
    }

    /* ---------- 화면 조작 에이전트 백그라운드 펌프 ---------- */

    private fun startPumpLoop() {
        if (pumpRunnable != null) return
        val r = object : Runnable {
            override fun run() {
                if (!pumpHold || stopFlag) { pumpRunnable = null; return }
                try { pumpTick?.invoke() } catch (_: Throwable) {}
                main.postDelayed(this, PUMP_INTERVAL_MS)
            }
        }
        pumpRunnable = r
        main.post(r)
    }

    private fun stopPumpLoop() {
        pumpRunnable?.let { main.removeCallbacks(it) }
        pumpRunnable = null
    }

    /* ---------- hey mono 상시 청취 루프 ---------- */

    private fun micBusy(): Boolean = MonoOverlay.showing || micYielded

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    private fun openRecorder(preferMic: Boolean): AudioRecord? {
        val sources = if (preferMic) {
            intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        } else {
            intArrayOf(MediaRecorder.AudioSource.VOICE_RECOGNITION, MediaRecorder.AudioSource.MIC)
        }
        for (src in sources) {
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                rec = AudioRecord(
                    src, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, FRAME_SAMPLES * 2 * 4)
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    try { rec.release() } catch (_: Throwable) {}
                    lastError = "AudioRecord 초기화 실패 (source=$src)"
                    continue
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    try { rec.release() } catch (_: Throwable) {}
                    lastError = "마이크 녹음을 시작하지 못했어요 (source=$src)"
                    continue
                }
                audioSource = if (src == MediaRecorder.AudioSource.MIC) "MIC" else "VOICE_RECOGNITION"
                lastError = ""
                return rec
            } catch (t: Throwable) {
                lastError = "마이크를 열지 못했어요 (source=$src): ${t.javaClass.simpleName}: ${t.message}"
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun releaseRecorder(rec: AudioRecord?) {
        if (rec == null) return
        try { if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop() } catch (_: Throwable) {}
        try { rec.release() } catch (_: Throwable) {}
    }

    private fun listenLoop() {
        var engine: WakeWordEngine? = null
        var record: AudioRecord? = null
        var preferMic = false
        listening = false
        try {
            while (!stopFlag && wakeWanted && micBusy()) sleepQuiet(60)
            if (stopFlag || !wakeWanted) return
            try {
                engine = WakeWordEngine(applicationContext)
                engineModel = engine.modelName
            } catch (t: Throwable) {
                val msg = "웨이크워드 모델을 불러오지 못했어요: ${t.javaClass.simpleName}: ${t.message}"
                lastError = msg
                notifyError(msg)
                return
            }
            val pcm = ShortArray(FRAME_SAMPLES)
            var softHits = 0
            var quietSamples = 0L
            while (!stopFlag && wakeWanted) {
                if (micBusy()) {
                    listening = false
                    releaseRecorder(record); record = null
                    while (micBusy() && !stopFlag && wakeWanted) sleepQuiet(60)
                    continue
                }
                if (record == null) {
                    record = openRecorder(preferMic)
                    if (record == null) {
                        // 마이크를 다른 앱이 쓰고 있거나 권한 문제일 수 있으니 바로 죽지 않고 재시도
                        notifyError(lastError.ifEmpty { "마이크를 열지 못했어요" })
                        sleepQuiet(1200)
                        continue
                    }
                    listening = true
                }
                var read = 0
                var interrupted = false
                while (read < FRAME_SAMPLES && !stopFlag && wakeWanted) {
                    if (micBusy()) { interrupted = true; break }
                    val n = try {
                        record.read(pcm, read, FRAME_SAMPLES - read)
                    } catch (t: Throwable) {
                        lastError = "마이크 읽기 오류: ${t.message}"
                        -1
                    }
                    if (n <= 0) { interrupted = true; break }
                    read += n
                }
                if (interrupted) {
                    if (!micBusy() && !stopFlag) {
                        // 다른 앱이 마이크를 점유했을 수 있으므로 잠깐 쉬고 레코더를 새로 연다
                        releaseRecorder(record); record = null
                        sleepQuiet(350)
                    }
                    continue
                }

                // openWakeWord 규격: 16-bit PCM 범위(-32768..32767) 그대로 float 로 전달한다.
                // (÷32768 로 -1..1 정규화하면 공식 분류기들은 점수가 0에 붙어 반응하지 않는다)
                var sumAbs = 0L
                val frame = FloatArray(FRAME_SAMPLES)
                for (i in 0 until FRAME_SAMPLES) {
                    val s = pcm[i].toInt()
                    frame[i] = s.toFloat()
                    sumAbs += abs(s)
                }
                val score = try {
                    engine.process(frame)
                } catch (t: Throwable) {
                    lastError = "웨이크워드 추론 오류: ${t.message}"
                    -1f
                }
                if (score >= 0f) {
                    lastScore = score
                    if (score >= THRESHOLD) softHits += 1 else softHits = 0
                    val now = System.currentTimeMillis()
                    if ((score >= STRONG_THRESHOLD || softHits >= 2) && now - lastWakeAt > DEBOUNCE_MS) {
                        lastWakeAt = now
                        softHits = 0
                        onDetected(score)
                    }
                }
                // 디지털 무음 감시: VOICE_RECOGNITION 소스가 침묵만 돌려주는 기기에서는 MIC 로 전환
                if (sumAbs / FRAME_SAMPLES < 2) quietSamples += FRAME_SAMPLES else quietSamples = 0
                if (quietSamples > SAMPLE_RATE * 4L) {
                    quietSamples = 0
                    if (!preferMic) {
                        preferMic = true
                        releaseRecorder(record); record = null
                    }
                }
            }
        } catch (t: Throwable) {
            lastError = "웨이크워드 서비스 오류: ${t.javaClass.simpleName}: ${t.message}"
            notifyError(lastError)
        } finally {
            listening = false
            releaseRecorder(record)
            engine?.close()
            running = false
            if (!stopFlag && !pumpHold && !micYielded) stopSelf()
        }
    }

    private fun onDetected(score: Float) {
        // 똑딱 소리
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Handler(Looper.getMainLooper()).postDelayed({ try { tg.release() } catch (e: Exception) {} }, 300)
        } catch (_: Throwable) {}
        if (MonoOverlay.canDraw(this)) {
            // 다른 앱 위 오버레이(Dynamic Island + 글로우 + 부엉이)로 명령 청취
            MonoOverlay.show(this)
        } else {
            // 오버레이 권한이 없으면 앱을 앞으로
            try {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    )
                )
            } catch (_: Throwable) {}
        }
        try { onWake?.invoke(score) } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        stopFlag = true
        running = false
        listening = false
        pumpHold = false
        stopPumpLoop()
        releaseWakeLock()
        try { if (foregroundStarted) stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) {}
        foregroundStarted = false
        super.onDestroy()
    }
}
