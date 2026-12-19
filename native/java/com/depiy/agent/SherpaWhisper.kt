package com.depiy.agent

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig
import java.io.File

/**
 * k2-fsa/sherpa-onnx Android AAR(2.0.4) Kotlin API 로 Whisper-tiny 다국어 모델을 감싼다.
 * (한국어+영어+기타 언어, 네트워크·API 한도 없이 기기에서만 동작)
 *
 * - OfflineRecognizer(config = ...) 는 assetManager 를 넘기지 않으면(newFromFile)
 *   절대경로 파일에서 모델을 읽는다. SherpaSpeech 가 APK assets → filesDir 로 복사한 경로를 쓴다.
 * - VAD 로 끊어 모은 한 문장(≤12초) 샘플을 통째로 넣어 텍스트를 뽑는다.
 * - AudioRecord / 오디오 포커스는 이 클래스가 건드리지 않는다(OfflineSpeechCapture 담당).
 *
 * 참고: sherpa-onnx-jvm-2.0.4.jar 의 Java API(builder)와 AAR 의 Kotlin API(데이터 클래스)는
 * 생성자 모양이 달라, JVM 단위 테스트(SherpaWhisperTest)는 같은 모델 파일을 JVM jar 의
 * builder API 로 불러 한국어/영어 WAV 인식을 검증한다.
 */
class SherpaWhisper(
    modelDir: File,
    numThreads: Int = 2,
    language: String = ""   // "" = 자동 감지 (한국어·영어 모두), "ko" = 한국어 고정
) {
    private val recognizer: OfflineRecognizer

    init {
        val enc = File(modelDir, ENCODER_FILE)
        val dec = File(modelDir, DECODER_FILE)
        val tok = File(modelDir, TOKENS_FILE)
        require(enc.isFile && enc.length() > 0) { "encoder model missing: ${enc.absolutePath}" }
        require(dec.isFile && dec.length() > 0) { "decoder model missing: ${dec.absolutePath}" }
        require(tok.isFile && tok.length() > 0) { "tokens missing: ${tok.absolutePath}" }

        val config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80),
            modelConfig = OfflineModelConfig(
                whisper = OfflineWhisperModelConfig(
                    encoder = enc.absolutePath,
                    decoder = dec.absolutePath,
                    language = language,
                    task = "transcribe"
                ),
                tokens = tok.absolutePath,
                numThreads = numThreads,
                debug = false,
                provider = "cpu"
            ),
            decodingMethod = "greedy_search"
        )
        recognizer = OfflineRecognizer(config = config)
    }

    /**
     * 16kHz mono float 샘플(-1..1)을 인식해 텍스트를 돌려준다.
     * 같은 인식기를 여러 스레드가 동시에 decode 하면 안 되므로 synchronized 로 직렬화한다.
     */
    @Synchronized
    fun recognize(samples: FloatArray, sampleRate: Int = SAMPLE_RATE): String {
        if (samples.isEmpty()) return ""
        val stream = recognizer.createStream()
        return try {
            stream.acceptWaveform(samples, sampleRate)
            recognizer.decode(stream)
            recognizer.getResult(stream).text.trim()
        } finally {
            try { stream.release() } catch (_: Throwable) {}
        }
    }

    /** ShortArray(-32768..32767) PCM 을 그대로 받아 인식하는 편의 함수 */
    fun recognizePcm16(samples: ShortArray, sampleRate: Int = SAMPLE_RATE): String {
        val f = FloatArray(samples.size) { samples[it] / 32768f }
        return recognize(f, sampleRate)
    }

    fun close() {
        try { recognizer.release() } catch (_: Throwable) {}
    }

    companion object {
        const val SAMPLE_RATE = 16000
        const val ENCODER_FILE = "tiny-encoder.int8.onnx"
        const val DECODER_FILE = "tiny-decoder.int8.onnx"
        const val TOKENS_FILE = "tiny-tokens.txt"
        val REQUIRED_FILES = listOf(ENCODER_FILE, DECODER_FILE, TOKENS_FILE)
        const val ASSET_DIR = "sherpa/whisper-tiny"

        fun filesPresent(dir: File): Boolean =
            REQUIRED_FILES.all { File(dir, it).let { f -> f.isFile && f.length() > 0L } }
    }
}
