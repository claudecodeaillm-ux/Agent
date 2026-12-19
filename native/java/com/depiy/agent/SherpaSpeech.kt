package com.depiy.agent

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream

/**
 * 오프라인 음성 인식(Sherpa-ONNX Whisper-tiny) 모델을 앱 저장소로 풀어 싱글턴으로 들고 있는다.
 *
 * APK assets/sherpa/whisper-tiny 에 들어 있는 모델 3개(≈103MB)를 첫 사용 때 filesDir 로 복사한 뒤
 * SherpaWhisper(JVM 에서도 도는 순수 래퍼)를 만든다. 모델이 없는 APK(구버전)이거나 로드에
 * 실패하면 [available] 이 false 가 되어 호출부가 기존 시스템 SpeechRecognizer 로 폴백한다.
 */
object SherpaSpeech {
    private const val TAG = "SherpaSpeech"
    private const val PREFS = "mono_wake"
    private const val PREF_ENGINE = "speech_engine"
    const val ENGINE_SHERPA = "sherpa"
    const val ENGINE_SYSTEM = "system"
    private const val MARKER = ".ready_v1"

    @Volatile private var instance: SherpaWhisper? = null
    @Volatile private var loading = false
    @Volatile var lastError: String = ""
        private set
    @Volatile var loadedAt = 0L
        private set

    /** 설정값: "sherpa"(기본, 오프라인) | "system"(기존 Android SpeechRecognizer) */
    fun enginePref(context: Context): String {
        val v = try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(PREF_ENGINE, ENGINE_SHERPA)
        } catch (_: Throwable) { ENGINE_SHERPA }
        return if (v == ENGINE_SYSTEM) ENGINE_SYSTEM else ENGINE_SHERPA
    }

    fun setEnginePref(context: Context, engine: String) {
        val v = if (engine == ENGINE_SYSTEM) ENGINE_SYSTEM else ENGINE_SHERPA
        try {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(PREF_ENGINE, v).apply()
        } catch (_: Throwable) {}
    }

    /** APK assets 에 모델 파일이 실제로 들어 있는지 */
    fun assetModelPresent(context: Context): Boolean {
        return try {
            val list = context.assets.list(SherpaWhisper.ASSET_DIR)?.toSet() ?: emptySet()
            SherpaWhisper.REQUIRED_FILES.all { list.contains(it) }
        } catch (_: Throwable) { false }
    }

    /** 이 기기에서 오프라인 Sherpa 인식을 쓸 수 있는지(모델 포함 여부) */
    fun available(context: Context): Boolean {
        if (instance != null) return true
        return assetModelPresent(context) || SherpaWhisper.filesPresent(modelDir(context))
    }

    fun isLoaded(): Boolean = instance != null

    private fun modelDir(context: Context): File = File(context.filesDir, SherpaWhisper.ASSET_DIR)

    /** assets → filesDir 복사 (이미 풀려 있으면 건너뜀). 실패 시 예외. */
    private fun copyAssetsIfNeeded(context: Context): File {
        val dir = modelDir(context)
        val marker = File(dir, MARKER)
        if (marker.isFile && SherpaWhisper.filesPresent(dir)) return dir
        if (!assetModelPresent(context)) {
            throw IllegalStateException("오프라인 음성 모델이 APK에 포함돼 있지 않아요")
        }
        dir.mkdirs()
        for (name in SherpaWhisper.REQUIRED_FILES) {
            val dest = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            context.assets.open("${SherpaWhisper.ASSET_DIR}/$name").use { input ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(256 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                    }
                }
            }
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
        }
        if (!SherpaWhisper.filesPresent(dir)) throw IllegalStateException("모델 복사가 끝나지 않았어요")
        marker.writeText("ok:" + SherpaWhisper.REQUIRED_FILES.joinToString(",") { File(dir, it).length().toString() })
        return dir
    }

    /**
     * 인식기 로드(없으면 생성). 모델 복사(≈103MB) + ONNX 초기화에 몇 초 걸릴 수 있으므로
     * 반드시 백그라운드 스레드에서 호출한다.
     */
    @Synchronized
    fun ensureLoaded(context: Context): SherpaWhisper? {
        instance?.let { return it }
        if (loading) {
            // 다른 스레드가 로딩 중이면 끝날 때까지 잠깐 기다린다 (recognize 가 바로 뒤에 부름)
            val t0 = System.currentTimeMillis()
            while (loading && System.currentTimeMillis() - t0 < 30000) {
                try { Thread.sleep(50) } catch (_: InterruptedException) { break }
            }
            return instance
        }
        loading = true
        try {
            val dir = copyAssetsIfNeeded(context)
            val threads = Runtime.getRuntime().availableProcessors().coerceIn(1, 4).let { if (it > 2) 2 else it }
            val r = SherpaWhisper(dir, numThreads = threads, language = "")
            instance = r
            loadedAt = System.currentTimeMillis()
            lastError = ""
            Log.i(TAG, "Sherpa-ONNX Whisper-tiny loaded: ${dir.absolutePath}")
            return r
        } catch (t: Throwable) {
            lastError = "${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "Sherpa load failed: $lastError", t)
            instance = null
            return null
        } finally {
            loading = false
        }
    }

    /** 미리 백그라운드에서 모델을 데워 둔다 (실패해도 조용히 넘어감) */
    fun warmup(context: Context) {
        if (instance != null || loading) return
        if (!available(context)) return
        Thread({
            try { ensureLoaded(context.applicationContext) } catch (_: Throwable) {}
        }, "mono-sherpa-warmup").apply { isDaemon = true; start() }
    }

    /**
     * 16kHz mono float(-1..1) 샘플을 오프라인 인식한다. 모델이 없으면 예외.
     * (호출 전에 ensureLoaded 가 끝나 있어야 빠르고, 아니면 여기서 로드한다)
     */
    fun recognize(context: Context, samples: FloatArray, sampleRate: Int = SherpaWhisper.SAMPLE_RATE): String {
        val r = ensureLoaded(context) ?: throw IllegalStateException(lastError.ifEmpty { "오프라인 음성 인식기를 불러오지 못했어요" })
        return r.recognize(samples, sampleRate)
    }

    fun status(context: Context): Map<String, Any> = mapOf(
        "pref" to enginePref(context),
        "assetModel" to assetModelPresent(context),
        "available" to available(context),
        "loaded" to (instance != null),
        "lastError" to lastError
    )
}
