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

/**
 * 'hey mono' 상시 청취 ForegroundService.
 * AudioRecord 16kHz -> openWakeWord(ONNX) 추론 -> 감지 시 똑딱 소리,
 * 앱을 앞으로 가져오고 MonoWakePlugin에 이벤트를 전달한다.
 */
class MonoWakeService : Service() {

    companion object {
        var onWake: ((Float) -> Unit)? = null
        @Volatile var running = false
        /** 연속 음성 청취(MonoWakePlugin.startContinuousListening)가 마이크를 쓰는 동안 true.
         *  그동안은 웨이크워드 AudioRecord를 멈춰 마이크를 양보하고, false가 되면 다시 듣는다. */
        @Volatile var micYielded = false
        private const val CHANNEL_ID = "mono_wake"
        private const val NOTIF_ID = 2026
        private const val THRESHOLD = 0.5f
    }

    private var thread: Thread? = null
    @Volatile private var stopFlag = false
    private var lastWakeAt = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "STOP") { stopSelf(); return START_NOT_STICKY }
        startForegroundWithNotification()
        if (!running) {
            running = true
            stopFlag = false
            thread = Thread { listenLoop() }.apply { isDaemon = true; start() }
        }
        return START_STICKY
    }

    private fun startForegroundWithNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "모노드피 웨이크워드", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("모노드피가 듣고 있어요")
            .setContentText(if (micYielded) "연속 청취 중 · 끄려면 모노드피에서 중지하세요" else "\"hey mono\"라고 불러보세요")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun micBusy(): Boolean = MonoOverlay.showing || micYielded

    private fun listenLoop() {
        var engine: WakeWordEngine? = null
        var record: AudioRecord? = null
        try {
            // 연속 청취가 마이크를 쓰는 동안에는 엔진·레코더를 만들지 않고 기다린다
            while (!stopFlag && micBusy()) {
                try { Thread.sleep(60) } catch (e: InterruptedException) { break }
            }
            if (stopFlag) return
            engine = WakeWordEngine(applicationContext)
            val minBuf = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            record = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, 1280 * 2 * 4)
            )
            var recording = false
            try {
                record.startRecording()
                recording = record.recordingState == AudioRecord.RECORDSTATE_RECORDING
            } catch (e: Exception) {
                recording = false
            }
            if (recording) {
                val pcm = ShortArray(1280)
                while (!stopFlag) {
                    // 웨이크 직후 오버레이가 명령을 듣는 동안, 또는 연속 음성 청취 중에는 마이크를
                    // 양보했다가 끝나면 다시 웨이크워드 청취를 재개한다.
                    if (micBusy()) {
                        if (recording) {
                            try { record.stop() } catch (e: Exception) {}
                            recording = false
                        }
                        while (micBusy() && !stopFlag) {
                            try { Thread.sleep(60) } catch (e: InterruptedException) { break }
                        }
                        if (stopFlag) break
                        try {
                            record.startRecording()
                            recording = record.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        } catch (e: Exception) {
                            recording = false
                        }
                        if (!recording) break
                        continue
                    }
                    var read = 0
                    while (read < 1280 && !stopFlag) {
                        val n = record.read(pcm, read, 1280 - read)
                        if (n <= 0) {
                            // 마이크를 잠깐 쓸 수 없거나 권한이 없을 때 바쁜 루프가 되지 않게
                            try { Thread.sleep(30) } catch (e: InterruptedException) {}
                            break
                        }
                        read += n
                    }
                    if (read < 1280) continue
                    val frame = FloatArray(1280) { pcm[it] / 32768f }
                    val score = try { engine.process(frame) } catch (e: Exception) { -1f }
                    val now = System.currentTimeMillis()
                    if (score >= THRESHOLD && now - lastWakeAt > 3000) {
                        lastWakeAt = now
                        onDetected(score)
                    }
                }
            }
        } catch (e: Exception) {
            // 모델/마이크 오류 시 서비스가 유령 알림을 남기지 않도록 종료한다
        } finally {
            try { if (record?.recordingState == AudioRecord.RECORDSTATE_RECORDING) record?.stop() } catch (e: Exception) {}
            try { record?.release() } catch (e: Exception) {}
            engine?.close()
            running = false
            if (!stopFlag) stopSelf()
        }
    }

    private fun onDetected(score: Float) {
        // 똑딱 소리
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 100)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Handler(Looper.getMainLooper()).postDelayed({ try { tg.release() } catch (e: Exception) {} }, 300)
        } catch (e: Exception) {}
        if (MonoOverlay.canDraw(this)) {
            // 다른 앱 위 오버레이(Dynamic Island + 글로우 + 부엉이)로 명령 청취
            MonoOverlay.show(this)
        } else {
            // 오버레이 권한이 없으면 앱을 앞으로
            try {
                startActivity(
                    Intent(this, MainActivity::class.java).addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
                    )
                )
            } catch (e: Exception) {}
        }
        onWake?.invoke(score)
    }

    override fun onDestroy() {
        stopFlag = true
        running = false
        super.onDestroy()
    }
}
