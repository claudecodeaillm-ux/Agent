package com.depiy.agent

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Method
import java.net.URLClassLoader

/**
 * Sherpa-ONNX Whisper-tiny 모델을 실제로 불러 한국어/영어 WAV 를 인식하는 JVM 단위 테스트.
 *
 * sherpa-onnx 안드로이드 AAR 의 Kotlin API 와 JVM jar 의 Java API(builder)는 모양이 달라서,
 * 여기서는 JVM jar(sherpa-onnx-jvm + linux-x64 native-lib)를 격리된 클래스로더로 불러
 * builder API 를 리플렉션으로 조립한다. 모델 파일은 APK assets 와 같은 int8 Whisper-tiny 이다.
 * (안드로이드 쪽 SherpaWhisper.kt 는 AAR 의 Kotlin 데이터 클래스 API 로 컴파일·패키징된다)
 */
class SherpaWhisperTest {

    private fun resourceBytes(name: String): ByteArray =
        javaClass.classLoader!!.getResourceAsStream(name)?.use { it.readBytes() }
            ?: error("missing test resource: $name")

    /** 16-bit PCM mono WAV → -1..1 float 샘플 */
    private fun readWavFloat(bytes: ByteArray): Pair<FloatArray, Int> {
        require(bytes.size > 44 && String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a wav" }
        var pos = 12
        var sampleRate = 0
        var channels = 0
        var bits = 0
        var dataOff = -1
        var dataLen = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val len = (bytes[pos + 4].toInt() and 0xFF) or ((bytes[pos + 5].toInt() and 0xFF) shl 8) or
                ((bytes[pos + 6].toInt() and 0xFF) shl 16) or ((bytes[pos + 7].toInt() and 0xFF) shl 24)
            if (id == "fmt ") {
                channels = (bytes[pos + 10].toInt() and 0xFF) or ((bytes[pos + 11].toInt() and 0xFF) shl 8)
                sampleRate = (bytes[pos + 12].toInt() and 0xFF) or ((bytes[pos + 13].toInt() and 0xFF) shl 8) or
                    ((bytes[pos + 14].toInt() and 0xFF) shl 16) or ((bytes[pos + 15].toInt() and 0xFF) shl 24)
                bits = (bytes[pos + 22].toInt() and 0xFF) or ((bytes[pos + 23].toInt() and 0xFF) shl 8)
            } else if (id == "data") {
                dataOff = pos + 8
                dataLen = minOf(len, bytes.size - dataOff)
                break
            }
            pos += 8 + len + (len and 1)
        }
        require(channels == 1 && bits == 16 && dataOff > 0) { "expected mono 16-bit wav, got ch=$channels bits=$bits" }
        val n = dataLen / 2
        val out = FloatArray(n) { i ->
            val lo = bytes[dataOff + i * 2].toInt() and 0xFF
            val hi = bytes[dataOff + i * 2 + 1].toInt()
            ((lo or (hi shl 8)).toShort()) / 32768f
        }
        return out to sampleRate
    }

    private fun modelDir(): File? {
        val env = System.getenv("SHERPA_MODEL_DIR")
        val candidates = listOfNotNull(
            env?.let { File(it) },
            File("src/main/assets/sherpa/whisper-tiny"),
            File("app/src/main/assets/sherpa/whisper-tiny"),
            File("../app/src/main/assets/sherpa/whisper-tiny"),
            File("/workspace/work/tmp/sherpa/sherpa-onnx-whisper-tiny")
        )
        return candidates.firstOrNull { SherpaWhisper.filesPresent(it) }
    }

    private fun testLibs(): List<File>? {
        val env = System.getenv("SHERPA_TEST_LIBS")
        val candidates = listOfNotNull(
            env?.let { File(it) },
            File("testLibs"),
            File("app/testLibs"),
            File("../app/testLibs"),
            File("/workspace/work/tmp/sherpa")
        )
        val jvmNames = listOf("sherpa-onnx-jvm-2.0.4.jar")
        val nativeNames = listOf("sherpa-onnx-native-lib-linux-x64-2.0.4.jar")
        for (dir in candidates) {
            if (!dir.isDirectory) continue
            val jvm = jvmNames.map { File(dir, it) }.firstOrNull { it.isFile }
            val nat = nativeNames.map { File(dir, it) }.firstOrNull { it.isFile }
            // 공식 릴리스 파일명이 버전에 따라 달라도 찾을 수 있게
            val jvmAny = jvm ?: dir.listFiles()?.firstOrNull { it.name.startsWith("sherpa-onnx-jvm") && it.name.endsWith(".jar") }
            val natAny = nat ?: dir.listFiles()?.firstOrNull { it.name.startsWith("sherpa-onnx-native-lib-linux-x64") && it.name.endsWith(".jar") }
            if (jvmAny != null && natAny != null) return listOf(jvmAny, natAny)
        }
        return null
    }

    private fun call(obj: Any?, name: String, vararg args: Any?): Any? {
        val types = args.map { if (it is Int) Int::class.javaPrimitiveType!! else if (it is Float) Float::class.javaPrimitiveType!! else if (it is Boolean) Boolean::class.javaPrimitiveType!! else it?.javaClass ?: Any::class.java }
        val m: Method = obj!!.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == args.size && it.parameterTypes.toList().zip(types).all { (a, b) -> a == b || a.isAssignableFrom(b) || b.isAssignableFrom(a) } }
            ?: obj.javaClass.methods.firstOrNull { it.name == name && it.parameterCount == args.size }
            ?: error("method $name(${types.joinToString { it.simpleName }}) not found on ${obj.javaClass}")
        m.isAccessible = true
        return m.invoke(obj, *args)
    }

    private class JvmWhisper(private val cl: ClassLoader, private val recognizer: Any, private val streamClass: Class<*>) {
        fun recognize(samples: FloatArray, sampleRate: Int): String {
            val createStream = recognizer.javaClass.getMethod("createStream")
            val stream = createStream.invoke(recognizer)
            return try {
                val accept = streamClass.getMethod("acceptWaveform", FloatArray::class.java, Int::class.javaPrimitiveType)
                accept.invoke(stream, samples, sampleRate)
                val decode = recognizer.javaClass.getMethod("decode", streamClass)
                decode.invoke(recognizer, stream)
                val getResult = recognizer.javaClass.getMethod("getResult", streamClass)
                val result = getResult.invoke(recognizer, stream)
                val text = result.javaClass.getMethod("getText").invoke(result) as String
                text.trim()
            } finally {
                try { stream.javaClass.getMethod("release").invoke(stream) } catch (_: Throwable) {}
            }
        }
        fun close() {
            try { recognizer.javaClass.getMethod("release").invoke(recognizer) } catch (_: Throwable) {}
        }
    }

    private fun buildWhisper(): JvmWhisper? {
        val dir = modelDir() ?: return null
        val jars = testLibs() ?: return null
        val cl = URLClassLoader(jars.map { it.toURI().toURL() }.toTypedArray(), ClassLoader.getSystemClassLoader().parent)

        val feat = cl.loadClass("com.k2fsa.sherpa.onnx.FeatureConfig").getMethod("builder").invoke(null)
        call(feat, "setSampleRate", 16000)
        call(feat, "setFeatureDim", 80)
        val featBuilt = call(feat, "build")

        val whisper = cl.loadClass("com.k2fsa.sherpa.onnx.OfflineWhisperModelConfig").getMethod("builder").invoke(null)
        call(whisper, "setEncoder", File(dir, SherpaWhisper.ENCODER_FILE).absolutePath)
        call(whisper, "setDecoder", File(dir, SherpaWhisper.DECODER_FILE).absolutePath)
        call(whisper, "setLanguage", "")
        call(whisper, "setTask", "transcribe")
        val whisperBuilt = call(whisper, "build")

        val model = cl.loadClass("com.k2fsa.sherpa.onnx.OfflineModelConfig").getMethod("builder").invoke(null)
        call(model, "setWhisper", whisperBuilt)
        call(model, "setTokens", File(dir, SherpaWhisper.TOKENS_FILE).absolutePath)
        call(model, "setNumThreads", 2)
        call(model, "setDebug", false)
        val modelBuilt = call(model, "build")

        val cfg = cl.loadClass("com.k2fsa.sherpa.onnx.OfflineRecognizerConfig").getMethod("builder").invoke(null)
        call(cfg, "setFeatureConfig", featBuilt)
        call(cfg, "setOfflineModelConfig", modelBuilt)
        val cfgBuilt = call(cfg, "build")!!

        val recognizerClass = cl.loadClass("com.k2fsa.sherpa.onnx.OfflineRecognizer")
        val recognizer = recognizerClass.getConstructor(cl.loadClass("com.k2fsa.sherpa.onnx.OfflineRecognizerConfig")).newInstance(cfgBuilt)
        val streamClass = cl.loadClass("com.k2fsa.sherpa.onnx.OfflineStream")
        return JvmWhisper(cl, recognizer, streamClass)
    }

    @Test
    fun whisperTinyRecognizesKoreanAndEnglishWavs() {
        val dir = modelDir()
        val jars = testLibs()
        assertTrue("Sherpa model/jars not found — run scripts/patch_android.py first (modelDir=$dir, jars=$jars)", dir != null && jars != null)
        assertTrue("model files present", SherpaWhisper.filesPresent(dir!!))

        val w = buildWhisper()!!
        try {
            val (ko1, sr1) = readWavFloat(resourceBytes("wavs/ko_now_playing.wav"))
            val textKo1 = w.recognize(ko1, sr1)
            println("[sherpa] ko_now_playing → $textKo1")
            assertTrue("Korean expected to contain '노래': $textKo1", textKo1.contains("노래"))
            assertTrue("Korean expected to mention 알려줘/뭐야: $textKo1", textKo1.contains("알려") || textKo1.contains("뭐"))

            val (ko2, sr2) = readWavFloat(resourceBytes("wavs/ko_what_song.wav"))
            val textKo2 = w.recognize(ko2, sr2)
            println("[sherpa] ko_what_song → $textKo2")
            assertTrue("Korean expected to contain '노래': $textKo2", textKo2.contains("노래"))
            assertTrue("Korean expected '뭐': $textKo2", textKo2.contains("뭐"))

            val (en1, sr3) = readWavFloat(resourceBytes("wavs/en_what_song.wav"))
            val textEn1 = w.recognize(en1, sr3).lowercase()
            println("[sherpa] en_what_song → $textEn1")
            assertTrue("English expected to contain 'song': $textEn1", textEn1.contains("song"))
            assertTrue("English expected to contain 'playing': $textEn1", textEn1.contains("playing"))

            val (en2, sr4) = readWavFloat(resourceBytes("wavs/en_play_music.wav"))
            val textEn2 = w.recognize(en2, sr4).lowercase()
            println("[sherpa] en_play_music → $textEn2")
            assertTrue("English expected to contain 'music': $textEn2", textEn2.contains("music"))
            assertTrue("English expected to contain 'play': $textEn2", textEn2.contains("play"))
        } finally {
            w.close()
        }
    }

    @Test
    fun modelFilePresenceHelperWorks() {
        val dir = modelDir() ?: return
        assertTrue(SherpaWhisper.filesPresent(dir))
        val empty = File(System.getProperty("java.io.tmpdir"), "sherpa-empty-" + System.nanoTime())
        assertTrue(!SherpaWhisper.filesPresent(empty))
    }
}
