package com.depiy.agent

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import java.nio.FloatBuffer
import java.util.ArrayDeque

/**
 * openWakeWord 파이프라인 (melspectrogram -> embedding -> 분류기).
 * 16kHz, 1280샘플(80ms) 프레임 단위. 분류 모델은 현재 hey_jarvis 사전학습
 * 모델이며, hey mono 커스텀 모델이 준비되면 assets/wake/hey_mono.onnx로 교체한다.
 */
class WakeWordEngine(context: Context) {
    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val melSession: OrtSession
    private val embSession: OrtSession
    private val clsSession: OrtSession

    private val melBuffer = ArrayDeque<FloatArray>()   // 각 32 bins
    private val embBuffer = ArrayDeque<FloatArray>()   // 각 96 dims
    private var prevTail = FloatArray(480)              // mel lookback

    init {
        fun load(name: String): OrtSession {
            val bytes = context.assets.open("wake/$name").readBytes()
            return env.createSession(bytes, OrtSession.SessionOptions())
        }
        melSession = load("melspectrogram.onnx")
        embSession = load("embedding_model.onnx")
        clsSession = try { load("hey_mono.onnx") } catch (e: Exception) { load("hey_jarvis_v0.1.onnx") }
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

    /** 1280 샘플(16kHz mono float -1..1) 입력, 웨이크워드 점수 반환(없으면 -1) */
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
