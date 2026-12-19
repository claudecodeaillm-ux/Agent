package com.depiy.agent

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * "이 노래 뭐야" — 지금 주변에서 들리는 노래를 오픈소스 Shazam 지문으로 찾는다.
 *
 * - AudioRecord(MIC)로 12초를 녹음한다. **requestAudioFocus 를 부르지 않으므로**
 *   폰에서 음악이 계속 재생되고, 스피커로 나오는 소리를 마이크로 받아 지문을 만든다.
 *   (AEC/노이즈억제를 켜지 않는다 — 재생 중인 음악 자체를 지워 버리기 때문)
 * - 웨이크워드 서비스가 마이크를 쓰고 있으면 micYielded 로 잠시 양보시킨다.
 * - 녹음이 끝나면 16kHz mono PCM → ShazamSignatureGenerator → ShazamClient(discovery v5).
 * - Apple Developer 유료 토큰 없이 동작하지만 Shazam 비공식 엔드포인트라, 실패·미인식 시
 *   [MusicRecognizeResult.message] 에 사람이 읽을 안내 문구를 담아 돌려준다.
 */
object MonoMusicRecognizer {
    private const val TAG = "MonoMusicRecognizer"
    const val SAMPLE_RATE = 16000
    const val DEFAULT_DURATION_MS = 12000

    private val busy = AtomicBoolean(false)
    @Volatile var lastError: String = ""
        private set
    @Volatile var lastDurationMs: Int = DEFAULT_DURATION_MS
        private set

    fun isBusy(): Boolean = busy.get()

    interface AudioSource {
        /** 16kHz mono 16-bit PCM 을 durationMs 길이만큼 모아 돌려준다. 실패 시 null */
        fun capture(durationMs: Int): ShortArray?
    }

    /** 단위 테스트·E2E 용: PCM 배열을 바로 지문으로 바꿔 Shazam 에 묻는다. */
    fun recognizePcm(samples: ShortArray, client: ShazamClient = ShazamClient()): MusicRecognizeResult {
        val sig = ShazamSignatureGenerator().generate(samples)
        return client.recognize(sig)
    }

    private fun captureFromMic(durationMs: Int): ShortArray? {
        val total = SAMPLE_RATE * durationMs / 1000
        val frame = 320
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
                    maxOf(minBuf, frame * 2 * 16)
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
                val out = ShortArray(total)
                val buf = ShortArray(frame)
                var got = 0
                var errors = 0
                while (got < total) {
                    val want = minOf(frame, total - got)
                    val n = try { rec.read(buf, 0, want) } catch (_: Throwable) { -1 }
                    if (n <= 0) {
                        errors += 1
                        if (errors >= 5) break
                        continue
                    }
                    errors = 0
                    System.arraycopy(buf, 0, out, got, n)
                    got += n
                }
                try { rec.stop() } catch (_: Throwable) {}
                try { rec.release() } catch (_: Throwable) {}
                rec = null
                if (got < SAMPLE_RATE * 3) {
                    lastError = "마이크에서 소리를 충분히 녹음하지 못했어요 ($got/$total)"
                    continue
                }
                if (got < total) {
                    // 짧게 받았으면 0으로 채워 12초 창을 맞춘다 (Shazam 은 12초 창을 기대)
                    return out.copyOf(total)
                }
                return out
            } catch (t: Throwable) {
                lastError = "마이크 녹음 실패: ${t.message}"
                try { rec?.release() } catch (_: Throwable) {}
            }
        }
        return null
    }

    /**
     * 12초 녹음 → 지문 → Shazam 조회. 결과는 백그라운드 스레드에서 callback 으로 전달된다.
     * @return 이미 다른 인식이 돌고 있으면 false
     */
    fun recognize(
        context: Context,
        durationMs: Int = DEFAULT_DURATION_MS,
        source: AudioSource? = null,
        client: ShazamClient = ShazamClient(),
        onProgress: ((String) -> Unit)? = null,
        callback: (MusicRecognizeResult) -> Unit
    ): Boolean {
        if (!busy.compareAndSet(false, true)) {
            callback(MusicRecognizeResult(found = false, message = "이미 노래를 듣고 있어요. 잠시만 기다려 주세요."))
            return false
        }
        val dur = durationMs.coerceIn(5000, 14000)
        lastDurationMs = dur
        lastError = ""
        val yieldedByUs = !MonoWakeService.micYielded
        if (yieldedByUs) MonoWakeService.micYielded = true
        Thread({
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                // 웨이크워드 AudioRecord 가 마이크를 놓을 시간
                try { Thread.sleep(220) } catch (_: InterruptedException) {}
                onProgress?.invoke("듣는 중")
                val pcm = (source ?: object : AudioSource {
                    override fun capture(durationMs: Int): ShortArray? = captureFromMic(durationMs)
                }).capture(dur)
                if (pcm == null) {
                    val msg = lastError.ifEmpty { "마이크로 소리를 듣지 못했어요. 마이크 권한을 확인해 주세요." }
                    callback(MusicRecognizeResult(found = false, message = msg))
                    return@Thread
                }
                onProgress?.invoke("노래를 알아보는 중")
                val sig = ShazamSignatureGenerator().generate(pcm)
                Log.i(TAG, "signature peaks=${sig.peakCount} samples=${sig.numberSamples}")
                val res = client.recognize(sig)
                callback(res)
            } catch (t: Throwable) {
                lastError = "${t.javaClass.simpleName}: ${t.message}"
                Log.e(TAG, "recognize failed: $lastError", t)
                callback(MusicRecognizeResult(found = false, message = "노래 인식 중 문제가 생겼어요: ${t.message ?: t.javaClass.simpleName}"))
            } finally {
                if (yieldedByUs) MonoWakeService.micYielded = false
                busy.set(false)
            }
        }, "mono-music-recognize").apply { isDaemon = true; start() }
        return true
    }
}
