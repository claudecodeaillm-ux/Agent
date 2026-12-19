package com.depiy.agent

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 에너지 기반 발화 구간 검출기(VAD).
 *
 * 순수 Kotlin(안드로이드 의존 없음)이라 JVM 단위 테스트에서도 그대로 검증한다.
 * AudioRecord 를 20ms(16kHz → 320 샘플) 프레임 단위로 먹이면
 * 발화 시작(SPEECH_START) · 진행(SPEECH_CONTINUE) · 끝(SPEECH_END) 이벤트를 돌려준다.
 *
 * - 배경 소음은 조용한 구간에서 지수이동평균으로 추적하고, 그 3.2배(최소 160 RMS)를
 *   발화 문턱으로 쓴다. 조용한 방에서도 작은 목소리를 잡고, 선풍기 소음이 조금 있어도
 *   말소리에 반응하도록 하기 위해서다.
 * - 2프레임(40ms) 연속으로 문턱을 넘어야 발화로 인정하고(짧은 탁·딸깍 소리 무시),
 *   문턱의 65% 아래로 silenceMs(기본 700ms) 동안 이어지면 발화가 끝난 것으로 본다.
 */
class VoiceVad(
    val sampleRate: Int = 16000,
    val frameMs: Int = 20,
    val minSpeechMs: Int = 240,
    val silenceMs: Int = 700,
    val maxUtteranceMs: Int = 12000,
    val minThresholdRms: Float = 160f,
    val noiseFactor: Float = 3.2f,
    val releaseFactor: Float = 0.65f
) {
    enum class Event { NONE, SPEECH_START, SPEECH_CONTINUE, SPEECH_END }

    val frameSize: Int = sampleRate * frameMs / 1000

    /** 배경 소음 RMS 추정값 (16-bit PCM 기준) */
    var noiseFloor: Float = 60f
        private set

    /** 현재 발화가 시작된 뒤 쌓인 길이(ms) */
    var speechMs: Int = 0
        private set
    var silenceRunMs: Int = 0
        private set
    var inSpeech: Boolean = false
        private set

    /** 마지막 프레임의 RMS */
    var lastRms: Float = 0f
        private set

    private var candidateMs: Int = 0
    private var startedAtMs: Int = 0

    /** 지금 프레임의 발화 문턱 */
    fun threshold(): Float = max(minThresholdRms, min(noiseFloor * noiseFactor, 12000f))

    fun reset() {
        candidateMs = 0
        speechMs = 0
        silenceRunMs = 0
        inSpeech = false
    }

    /** 새 발화를 처음부터 다시 받을 수 있게 배경 소음 추정값까지 초기화 */
    fun resetAll() {
        reset()
        noiseFloor = 60f
        lastRms = 0f
        startedAtMs = 0
    }

    fun rmsOf(frame: ShortArray, len: Int = frame.size): Float {
        if (len <= 0) return 0f
        var sum = 0.0
        for (i in 0 until len) {
            val v = frame[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / len).toFloat()
    }

    fun process(frame: ShortArray, len: Int = frame.size): Event {
        val rms = rmsOf(frame, len)
        lastRms = rms
        val thr = threshold()
        if (!inSpeech) {
            if (rms >= thr) {
                candidateMs += frameMs
                if (candidateMs >= frameMs * 2) {
                    inSpeech = true
                    speechMs = candidateMs
                    silenceRunMs = 0
                    startedAtMs = 1
                    return Event.SPEECH_START
                }
            } else {
                candidateMs = 0
                // 조용한 구간의 소음만 천천히 반영한다 (갑자기 큰 소리에 문턱이 끌려 올라가지 않게)
                val capped = min(rms, thr)
                noiseFloor = noiseFloor * 0.95f + capped * 0.05f
            }
            return Event.NONE
        }

        speechMs += frameMs
        if (rms < thr * releaseFactor) silenceRunMs += frameMs else silenceRunMs = 0
        if (speechMs >= maxUtteranceMs || silenceRunMs >= silenceMs) {
            inSpeech = false
            candidateMs = 0
            return Event.SPEECH_END
        }
        return Event.SPEECH_CONTINUE
    }

    /** minSpeechMs 이상 말했는지 (끝난 발화를 인식에 넘길지 결정) */
    fun longEnough(): Boolean = speechMs >= minSpeechMs
}
