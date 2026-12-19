package com.depiy.agent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import java.util.ArrayDeque

/**
 * openWakeWord 파이프라인 (melspectrogram -> embedding -> 분류기).
 *
 * 규격 (openWakeWord v0.5.1 공식 파이프라인과 동일):
 *  - 입력: 16kHz mono, **16-bit PCM 범위(-32768..32767)의 float 샘플 1280개(80ms) 프레임**.
 *    melspectrogram.onnx 는 openWakeWord 공식 문서/코드(_get_melspectrogram)대로
 *    int16 스케일의 float 를 기대한다. (-1..1 로 나눠 넣으면 스펙트럼이 약 -90dB 이동한다.
 *    공식 hey_jarvis 같은 사전학습 모델은 이 상태에서 점수가 0에 붙어 절대 반응하지 않는다.)
 *  - mel: lookback 480 + 1280 = 1760 샘플 -> 8프레임 x 32bins, x/10 + 2 로 변환
 *  - embedding: 최근 76 mel 프레임 [1,76,32,1] -> 96 dims (80ms마다 1개)
 *  - 분류기: 최근 16 embedding [1,16,96] -> score 0..1 (hey_mono.onnx 우선, 없으면 hey_jarvis)
 *
 * 테스트를 위해 모델 바이트 로더를 주입할 수 있다(Android 에서는 assets/wake 에서 읽는다).
 */
class WakeWordEngine(private val modelLoader: (String) -> ByteArray) {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession
    private val clsSession: OrtSession

    /** 실제로 사용 중인 분류 모델 이름: "hey_mono" | "hey_jarvis" */
    val modelName: String

    private val melBuffer = ArrayDeque<FloatArray>()   // 각 32 bins
    private val embBuffer = ArrayDeque<FloatArray>()   // 각 96 dims
    private var prevTail = FloatArray(480)              // mel lookback

    constructor(context: Context) : this({ name ->
        context.applicationContext.assets.open("wake/$name").use { it.readBytes() }
    })

    init {
        fun load(name: String): OrtSession {
            val bytes = modelLoader(name)
            val opts = OrtSession.SessionOptions()
            try { opts.setIntraOpNumThreads(1); opts.setInterOpNumThreads(1) } catch (_: Throwable) {}
            return env.createSession(bytes, opts)
        }
        melSession = load("melspectrogram.onnx")
        embSession = load("embedding_model.onnx")
        var chosen = "hey_mono"
        clsSession = try {
            load("hey_mono.onnx")
        } catch (e: Throwable) {
            chosen = "hey_jarvis"
            load("hey_jarvis_v0.1.onnx")
        }
        modelName = chosen
    }

    private fun run(session: OrtSession, data: FloatArray, shape: LongArray): FloatArray {
        val tensor = OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)
        val inputName = session.inputNames.first()
        val result = session.run(mapOf(inputName to tensor))
        val out = result[0] as OnnxTensor
        val buf = out.floatBuffer
        val arr = FloatArray(buf.remaining())
        buf.get(arr)
        tensor.close(); result.close()
        return arr
    }

    /**
     * 1280 샘플(16kHz mono, 16-bit PCM 범위 float) 프레임 입력.
     * 웨이크워드 점수 반환(0..1). 워밍업 중(버퍼가 덜 참)이면 -1.
     */
    fun process(frame: FloatArray): Float {
        // mel: lookback 480 + 1280 = 1760 샘플 -> 8프레임 x 32bins
        val input = FloatArray(480 + frame.size)
        System.arraycopy(prevTail, 0, input, 0, 480)
        System.arraycopy(frame, 0, input, 480, frame.size)
        prevTail = frame.copyOfRange(frame.size - 480, frame.size)

        val mel = run(melSession, input, longArrayOf(1, input.size.toLong()))
        val frames = mel.size / 32
        for (i in 0 until frames) {
            val row = FloatArray(32)
            for (j in 0 until 32) row[j] = mel[i * 32 + j] / 10f + 2f
            melBuffer.addLast(row)
        }
        while (melBuffer.size > 76) melBuffer.removeFirst()
        if (melBuffer.size < 76) return -1f

        // embedding: [1,76,32,1] -> 96
        val melFlat = FloatArray(76 * 32)
        melBuffer.forEachIndexed { i, row -> System.arraycopy(row, 0, melFlat, i * 32, 32) }
        val emb = run(embSession, melFlat, longArrayOf(1, 76, 32, 1))
        embBuffer.addLast(emb.copyOf(96))
        while (embBuffer.size > 16) embBuffer.removeFirst()
        if (embBuffer.size < 16) return -1f

        // 분류기: [1,16,96] -> score
        val embFlat = FloatArray(16 * 96)
        embBuffer.forEachIndexed { i, row -> System.arraycopy(row, 0, embFlat, i * 96, 96) }
        val score = run(clsSession, embFlat, longArrayOf(1, 16, 96))
        return score.firstOrNull() ?: -1f
    }

    fun close() {
        try { melSession.close(); embSession.close(); clsSession.close() } catch (e: Exception) {}
    }
}
