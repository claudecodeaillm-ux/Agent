package com.depiy.agent

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 노래·영상이 멈추지 않는 오프라인 음성 캡처 + 인식 세션.
 *
 * - AudioRecord 로 마이크를 직접 읽는다. **requestAudioFocus 를 절대 호출하지 않아**
 *   유튜브·음악이 계속 재생된다(Android 기본 SpeechRecognizer 는 오디오 포커스를 가져가 멈춤).
 * - AcousticEchoCanceler 가 기기에서 지원되면 켜서(음성 명령 모드) 스피커로 나오는 소리를 줄인다.
 * - VoiceVad(에너지 기반)로 말한 구간만 모아, 말이 끝나면(기본 700ms 침묵) 또는 12초에 도달하면
 *   Sherpa-ONNX Whisper-tiny 로 인식해 onResult 로 넘긴다. 발화 중에는 짧게 onPartial 도 보낸다.
 * - continuous=true 면 사용자가 멈출 때까지 발화마다 반복한다(웨이크워드 서비스의 micYielded 로
 *   웨이크워드 마이크는 잠시 양보된 상태에서 돈다).
 *
 * 콜백은 캡처/디코드 스레드에서 호출되므로 UI·플러그인 쪽에서 메인 스레드로 옮겨 호출한다.
 */
class OfflineSpeechCapture(
    private val context: Context,
    private val continuous: Boolean,
    private val silenceMs: Int = 700,
    private val minSpeechMs: Int = 240,
    private val maxUtteranceMs: Int = 12000,
    /** 1회성(listenOnce/오버레이)일 때 이 시간 안에 발화가 끝나지 않으면 onTimeout. 0이면 제한 없음 */
    private val totalTimeoutMs: Int = 0,
    private val partialEnabled: Boolean = true,
    private val partialIntervalMs: Int = 800,
    private val enableAec: Boolean = true,
    private val onState: ((String, String?) -> Unit)? = null,
    private val onPartial: ((String) -> Unit)? = null,
    private val onResult: ((String) -> Unit)? = null,
    private val onLevel: ((Float) -> Unit)? = null,
    private val onError: ((String) -> Unit)? = null,
    private val onTimeout: (() -> Unit)? = null
) {
    companion object {
        private const val TAG = "OfflineSpeechCapture"
        const val SAMPLE_RATE = 16000
        const val FRAME_MS = 20
        const val FRAME_SIZE = SAMPLE_RATE * FRAME_MS / 1000   // 320
        private const val PRE_ROLL_FRAMES = 16                  // 320ms
    }

    private val running = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val partialBusy = AtomicBoolean(false)
    private var thread: Thread? = null
    private var record: AudioRecord? = null
    private var aec: AcousticEchoCanceler? = null
    private val decodeExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "mono-sherpa-decode").apply { isDaemon = true }
    }
    @Volatile private var lastPartialText = ""
    @Volatile private var utteranceGen = 0
    @Volatile private var deliveredResult = false
    @Volatile private var startedAt = 0L

    fun isRunning(): Boolean = running.get()

    fun start() {
        if (!running.compareAndSet(false, true)) return
        cancelled.set(false)
        deliveredResult = false
        startedAt = SystemClock.elapsedRealtime()
        thread = Thread({ loop() }, "mono-offline-capture").apply { isDaemon = true; start() }
    }

    /** 결과를 버리지 않고 정상 종료한다 */
    fun stop() {
        running.set(false)
        try { record?.stop() } catch (_: Throwable) {}
    }

    /** 진행 중인 발화·결과를 버리고 즉시 종료한다 (연속 듣기 끄기, 오버레이 닫힘) */
    fun cancel() {
        cancelled.set(true)
        stop()
    }

    private fun emitError(msg: String) {
        if (cancelled.get()) return
        try { onError?.invoke(msg) } catch (_: Throwable) {}
    }

    private fun emitState(state: String, msg: String? = null) {
        if (cancelled.get()) return
        try { onState?.invoke(state, msg) } catch (_: Throwable) {}
    }

    private fun openRecorder(): AudioRecord? {
        val sources = intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.VOICE_RECOGNITION)
        for (src in sources) {
            var rec: AudioRecord? = null
            try {
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                rec = AudioRecord(
                    src, SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minBuf, FRAME_SIZE * 2 * 10)
                )
                if (rec.state != AudioRecord.STATE_INITIALIZED) {
                    try { rec.release() } catch (_: Throwable) {}
                    continue
                }
                rec.startRecording()
                if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    try { rec.release() } catch (_: Throwable) {}
                    continue
                }
                if (enableAec) enableAec(rec.audioSessionId)
                return rec
            } catch (t: Throwable) {
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    private fun enableAec(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.also { it.enabled = true }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "AEC not enabled: ${t.message}")
            aec = null
        }
    }

    private fun releaseAudio() {
        try { aec?.enabled = false; aec?.release() } catch (_: Throwable) {}
        aec = null
        val r = record
        record = null
        if (r != null) {
            try { if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) r.stop() } catch (_: Throwable) {}
            try { r.release() } catch (_: Throwable) {}
        }
    }

    private class ShortBuf(initial: Int = 16000) {
        private var data = ShortArray(initial)
        var size = 0
            private set

        fun clear() { size = 0 }

        fun add(src: ShortArray, n: Int = src.size) {
            if (size + n > data.size) {
                var cap = data.size * 2
                while (cap < size + n) cap *= 2
                data = data.copyOf(cap)
            }
            System.arraycopy(src, 0, data, size, n)
            size += n
        }

        fun toShortArray(): ShortArray = data.copyOf(size)
    }

    private fun toFloat(samples: ShortArray): FloatArray = FloatArray(samples.size) { samples[it] / 32768f }

    private fun loop() {
        try { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) } catch (_: Throwable) {}

        // 모델이 아직 안 데워졌으면 여기서 로드한다(첫 1회 몇 초 걸릴 수 있음). 실패해도 마이크는 열지 않는다.
        try {
            val r = SherpaSpeech.ensureLoaded(context.applicationContext)
            if (r == null) {
                emitError(SherpaSpeech.lastError.ifEmpty { "오프라인 음성 인식기를 불러오지 못했어요" })
                return
            }
        } catch (t: Throwable) {
            emitError("오프라인 음성 인식기 오류: ${t.message}")
            return
        }

        // 웨이크워드 서비스(AudioRecord)가 micYielded 를 보고 마이크를 놓을 시간을 준 뒤 연다
        try { Thread.sleep(180) } catch (_: InterruptedException) {}
        var rec: AudioRecord? = null
        for (tryNo in 0 until 4) {
            if (!running.get() || cancelled.get()) return
            rec = openRecorder()
            if (rec != null) break
            try { Thread.sleep(220) } catch (_: InterruptedException) {}
        }
        if (rec == null) {
            emitError("마이크를 열지 못했어요")
            return
        }
        record = rec
        emitState("listening")
        val vad = VoiceVad(
            sampleRate = SAMPLE_RATE, frameMs = FRAME_MS,
            minSpeechMs = minSpeechMs, silenceMs = silenceMs, maxUtteranceMs = maxUtteranceMs
        )
        val frame = ShortArray(FRAME_SIZE)
        val preRoll = ArrayDeque<ShortArray>()
        val utt = ShortBuf()
        var speechStarted = false
        var readErrors = 0
        // 모델 로드·레코더 준비에 걸린 시간은 제한 시간에서 뺀다 (실제로 듣기 시작한 때부터 계산)
        val deadline = if (!continuous && totalTimeoutMs > 0) SystemClock.elapsedRealtime() + totalTimeoutMs else Long.MAX_VALUE

        while (running.get()) {
            if (SystemClock.elapsedRealtime() >= deadline) {
                if (running.compareAndSet(true, false)) {
                    if (!cancelled.get()) {
                        try { onTimeout?.invoke() } catch (_: Throwable) {}
                    }
                }
                break
            }
            val n = try {
                rec!!.read(frame, 0, FRAME_SIZE)
            } catch (t: Throwable) {
                Log.w(TAG, "read error: ${t.message}")
                -1
            }
            if (n <= 0) {
                if (!running.get()) break
                readErrors += 1
                if (readErrors >= 3) {
                    // 다른 앱이 마이크를 잡았을 수 있어 레코더를 새로 연다
                    releaseAudio()
                    try { Thread.sleep(250) } catch (_: InterruptedException) {}
                    val again = openRecorder()
                    if (again == null) { emitError("마이크 읽기 오류가 계속돼요"); break }
                    rec = again; record = again; readErrors = 0
                } else {
                    try { Thread.sleep(40) } catch (_: InterruptedException) {}
                }
                continue
            }
            readErrors = 0

            val ev = vad.process(frame, n)
            try { onLevel?.invoke((vad.lastRms / 3500f).coerceIn(0f, 1f)) } catch (_: Throwable) {}

            when (ev) {
                VoiceVad.Event.NONE -> {
                    val copy = frame.copyOf(n)
                    preRoll.addLast(copy)
                    if (preRoll.size > PRE_ROLL_FRAMES) preRoll.removeFirst()
                }
                VoiceVad.Event.SPEECH_START -> {
                    speechStarted = true
                    utteranceGen += 1
                    lastPartialText = ""
                    partialBusy.set(false)
                    utt.clear()
                    while (preRoll.isNotEmpty()) utt.add(preRoll.removeFirst())
                    utt.add(frame, n)
                }
                VoiceVad.Event.SPEECH_CONTINUE -> {
                    if (!speechStarted) continue
                    utt.add(frame, n)
                    if (partialEnabled) maybePartial(utt)
                }
                VoiceVad.Event.SPEECH_END -> {
                    if (!speechStarted) continue
                    utt.add(frame, n)
                    val gen = ++utteranceGen
                    val longEnough = vad.longEnough()
                    val samples = utt.toShortArray()
                    speechStarted = false
                    vad.reset()
                    utt.clear()
                    preRoll.clear()
                    if (!longEnough) {
                        emitState("listening")
                        continue
                    }
                    emitState("processing")
                    partialBusy.set(true)
                    decodeExec.execute { decodeFinal(samples, gen) }
                }
            }
        }
        // 발화가 아닌 상태에서 멈췄으면 바로 정리, 디코드 중이면 결과를 기다려 마무리한다
        releaseAudio()
        try {
            decodeExec.shutdown()
            decodeExec.awaitTermination(20, TimeUnit.SECONDS)
        } catch (_: Throwable) {}
        if (!cancelled.get()) emitState("stopped")
    }

    private fun maybePartial(utt: ShortBuf) {
        val vadSpeechMs = 0 // partial 간격은 마지막 partial 시각 기준으로만 관리한다
        val now = SystemClock.elapsedRealtime()
        if (now - lastPartialAt < partialIntervalMs) return
        if (utt.size < SAMPLE_RATE * 400 / 1000) return
        if (!partialBusy.compareAndSet(false, true)) return
        lastPartialAt = now
        val gen = utteranceGen
        val snap = utt.toShortArray()
        decodeExec.execute {
            try {
                val text = SherpaSpeech.recognize(context.applicationContext, toFloat(snap), SAMPLE_RATE)
                if (!cancelled.get() && running.get() && gen == utteranceGen && text.isNotBlank() && text != lastPartialText) {
                    lastPartialText = text
                    try { onPartial?.invoke(text) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {
            } finally {
                partialBusy.set(false)
            }
        }
    }

    @Volatile private var lastPartialAt = 0L

    private fun decodeFinal(samples: ShortArray, gen: Int) {
        var text = ""
        var error: String? = null
        try {
            text = SherpaSpeech.recognize(context.applicationContext, toFloat(samples), SAMPLE_RATE)
        } catch (t: Throwable) {
            error = t.message ?: t.javaClass.simpleName
        }
        partialBusy.set(false)
        if (cancelled.get() || gen != utteranceGen) return
        if (error != null) {
            emitError("음성 인식 오류: $error")
            if (!continuous) stop()
            return
        }
        if (!continuous) {
            if (deliveredResult) return
            deliveredResult = true
            try { onResult?.invoke(text) } catch (_: Throwable) {}
            stop()
            return
        }
        if (text.isNotBlank()) {
            try { onResult?.invoke(text) } catch (_: Throwable) {}
        }
        if (running.get()) emitState("listening")
    }
}
