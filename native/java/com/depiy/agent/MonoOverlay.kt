package com.depiy.agent

import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.sin

/**
 * 웨이크워드 감지 시 다른 앱 위에 뜨는 오버레이 UI.
 * - 상단 Dynamic Island 알약 (검은 배경, 부엉이 아이콘, 파형, 상태 텍스트)
 * - 화면 가장자리 주황색 Apple Intelligence 스타일 글로우 테두리
 * - 화면 가운데 부엉이 아이콘 플로팅
 * 표시 후 SpeechRecognizer로 명령을 듣고 onCommand로 전달한 뒤 사라진다.
 */
object MonoOverlay {

    var onCommand: ((String) -> Unit)? = null
    var onDismissed: (() -> Unit)? = null
    /** 명령을 듣지 못하고 오버레이가 닫힐 때 (hey mono 는 감지됐으니 JS 가 이어서 연속 청취로 넘어감) */
    var onIdle: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var commandDelivered = false
    private var attempts = 0
    private val timeoutRunnable = Runnable {
        if (showing && !commandDelivered) {
            try { onIdle?.invoke() } catch (e: Exception) {}
            dismiss()
        }
    }
    private var wm: WindowManager? = null
    private var glowView: GlowView? = null
    private var islandView: LinearLayout? = null
    private var islandText: TextView? = null
    private var waveView: WaveView? = null
    private var owlView: ImageView? = null
    private var recognizer: SpeechRecognizer? = null
    private var offlineCapture: OfflineSpeechCapture? = null
    private var animators = mutableListOf<ValueAnimator>()
    @Volatile var showing = false
        private set

    private const val ORANGE = 0xFFF8935F.toInt()

    fun canDraw(context: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(context)

    /** 오버레이 권한 설정 화면 열기 */
    fun requestPermission(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(context)) {
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:" + context.packageName)
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            try { context.startActivity(intent) } catch (e: Exception) {}
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun dp(context: Context, v: Int): Int =
        (v * context.resources.displayMetrics.density).toInt()

    /** 오버레이 표시 + 명령 청취 시작. 권한 없으면 false. */
    fun show(context: Context) {
        // 권한이 없으면 showing을 켜지 않고 바로 끝낸다. (호출한 쪽이 앱을 앞으로 가져오는
        // 폴백을 탈 수 있도록 동기적으로 판단한다)
        if (!canDraw(context)) { showing = false; return }
        showing = true
        commandDelivered = false
        attempts = 0
        main.post { showOnMain(context.applicationContext) }
    }

    private fun showOnMain(context: Context) {
        if (islandView != null) return
        if (!canDraw(context)) { showing = false; return }
        val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        showing = true

        // 1) 가장자리 글로우 (전체 화면, 터치 통과)
        val glow = GlowView(context)
        glowView = glow
        try {
            manager.addView(glow, WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ))
        } catch (e: Exception) {
            showing = false; glowView = null; wm = null; return
        }
        glow.alpha = 0f
        glow.animate().alpha(1f).setDuration(450).start()
        startPulse(glow)

        // 2) Dynamic Island 알약 (상단 중앙)
        val island = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(context, 14), dp(context, 8), dp(context, 16), dp(context, 8))
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                cornerRadius = dp(context, 28).toFloat()
                setColor(Color.BLACK)
                setStroke(dp(context, 1), 0x33F8935F)
            }
            elevation = dp(context, 8).toFloat()
            setOnClickListener { dismiss() }
        }
        val owlSmall = ImageView(context).apply {
            try { setImageDrawable(context.packageManager.getApplicationIcon(context.packageName)) } catch (e: Exception) {}
            layoutParams = LinearLayout.LayoutParams(dp(context, 30), dp(context, 30))
        }
        island.addView(owlSmall)
        val wave = WaveView(context).apply {
            layoutParams = LinearLayout.LayoutParams(dp(context, 44), dp(context, 24)).apply {
                leftMargin = dp(context, 10)
            }
        }
        waveView = wave
        island.addView(wave)
        val text = TextView(context).apply {
            setText("듣고 있어요")
            setTextColor(Color.WHITE)
            textSize = 15f
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { leftMargin = dp(context, 10) }
        }
        islandText = text
        island.addView(text)
        islandView = island
        val islandParams = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(context, 12)
        }
        try {
            manager.addView(island, islandParams)
        } catch (e: Exception) {
            try { manager.removeView(glow) } catch (e2: Exception) {}
            showing = false; glowView = null; islandView = null; islandText = null; waveView = null; wm = null; return
        }
        // 위에서 떨어지며 등장
        island.translationY = -dp(context, 70).toFloat()
        island.alpha = 0f
        island.animate().translationY(0f).alpha(1f)
            .setDuration(500).setInterpolator(DecelerateInterpolator()).start()
        wave.start()

        // 3) 화면 가운데 부엉이 플로팅
        val owl = ImageView(context).apply {
            try { setImageDrawable(context.packageManager.getApplicationIcon(context.packageName)) } catch (e: Exception) {}
            layoutParams = WindowManager.LayoutParams(dp(context, 120), dp(context, 120))
        }
        owlView = owl
        val owlParams = WindowManager.LayoutParams(
            dp(context, 120), dp(context, 120),
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
            PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER }
        try {
            manager.addView(owl, owlParams)
        } catch (e: Exception) {
            try { manager.removeView(island) } catch (e2: Exception) {}
            try { manager.removeView(glow) } catch (e2: Exception) {}
            showing = false; glowView = null; islandView = null; owlView = null; islandText = null; waveView = null; wm = null; return
        }
        owl.alpha = 0f
        owl.scaleX = 0.6f; owl.scaleY = 0.6f
        owl.animate().alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(550).setInterpolator(DecelerateInterpolator()).start()
        // 둥실둥실
        val bob = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { a ->
                val t = a.animatedValue as Float
                owl.translationY = (sin(t * Math.PI) * dp(context, 10)).toFloat()
                owl.rotation = (sin(t * Math.PI * 2) * 4).toFloat()
            }
            start()
        }
        animators.add(bob)

        // 웨이크워드 AudioRecord 가 마이크를 놓을 시간을 조금 준 뒤 명령 청취 시작
        main.postDelayed({ if (showing && islandView != null) startCommandListening(context.applicationContext) }, 220)
        // 안전장치: 9초 안에 명령을 듣지 못하면 닫고 onIdle 로 알린다
        main.removeCallbacks(timeoutRunnable)
        main.postDelayed(timeoutRunnable, 9000)
    }

    private fun startPulse(glow: GlowView) {
        val pulse = ValueAnimator.ofFloat(0.55f, 1f).apply {
            duration = 1100
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            addUpdateListener { a -> glow.intensity = a.animatedValue as Float; glow.invalidate() }
            start()
        }
        animators.add(pulse)
    }

    private fun setIslandText(t: String) {
        main.post { islandText?.text = t }
    }

    /**
     * 웨이크 오버레이의 명령 듣기 진입점.
     * 기본은 오프라인 Sherpa-ONNX(AudioRecord 직접 → 오디오 포커스 없음 → 유튜브·음악이 계속 재생).
     * 모델이 없거나 설정이 system 이면 기존 Android SpeechRecognizer 로 폴백한다.
     */
    private fun startCommandListening(context: Context) {
        if (SherpaSpeech.enginePref(context) == SherpaSpeech.ENGINE_SHERPA && SherpaSpeech.available(context)) {
            startOfflineCommandListening(context)
            return
        }
        attempts += 1
        startSystemCommandListening(context)
    }

    private fun startOfflineCommandListening(context: Context) {
        if (!showing || commandDelivered) return
        attempts += 1
        val gen = attempts
        val cap = OfflineSpeechCapture(
            context.applicationContext,
            continuous = false,
            totalTimeoutMs = 8000,
            partialEnabled = true,
            enableAec = true,
            onState = { st, _ ->
                if (st == "processing") setIslandText("생각 중…")
            },
            onPartial = { text ->
                if (showing && !commandDelivered && text.isNotBlank()) setIslandText(text)
            },
            onLevel = { level ->
                main.post { waveView?.level = (0.15f + 0.85f * level).coerceIn(0.1f, 1f) }
            },
            onResult = { text ->
                main.post {
                    if (!showing || commandDelivered || gen != attempts) return@post
                    val cmd = text.trim()
                    if (cmd.isNotEmpty()) {
                        commandDelivered = true
                        main.removeCallbacks(timeoutRunnable)
                        setIslandText(cmd)
                        try { onCommand?.invoke(cmd) } catch (e: Exception) {}
                        main.postDelayed({ dismiss() }, 1400)
                    } else {
                        // 빈 결과: 시스템 인식기가 있으면 한 번 폴백, 없으면 닫고 onIdle
                        offlineCapture = null
                        if (SpeechRecognizer.isRecognitionAvailable(context) && attempts < 4) {
                            setIslandText("다시 들어볼게요")
                            main.postDelayed({ if (showing && !commandDelivered) { attempts += 1; startSystemCommandListening(context.applicationContext) } }, 250)
                        } else {
                            idleClose("못 들었어요")
                        }
                    }
                }
            },
            onTimeout = {
                main.post { if (showing && !commandDelivered && gen == attempts) idleClose("못 들었어요") }
            },
            onError = { msg ->
                main.post {
                    if (!showing || commandDelivered || gen != attempts) return@post
                    offlineCapture = null
                    if (SpeechRecognizer.isRecognitionAvailable(context) && attempts < 4) {
                        setIslandText("다시 들어볼게요")
                        main.postDelayed({ if (showing && !commandDelivered) { attempts += 1; startSystemCommandListening(context.applicationContext) } }, 250)
                    } else {
                        idleClose("음성 인식 오류")
                    }
                }
            }
        )
        offlineCapture = cap
        cap.start()
    }

    private fun idleClose(text: String) {
        setIslandText(text)
        main.postDelayed({
            if (showing && !commandDelivered) {
                try { onIdle?.invoke() } catch (e: Exception) {}
                dismiss()
            }
        }, 650)
    }

    private fun startSystemCommandListening(context: Context) {
        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            setIslandText("음성 인식을 쓸 수 없어요")
            main.postDelayed({
                if (showing && !commandDelivered) {
                    try { onIdle?.invoke() } catch (e: Exception) {}
                    dismiss()
                }
            }, 900)
            return
        }
        try {
            recognizer?.destroy()
            recognizer = SpeechRecognizer.createSpeechRecognizer(context.applicationContext).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {
                        waveView?.level = ((rmsdB + 2f) / 12f).coerceIn(0.1f, 1f)
                    }
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() { setIslandText("생각 중…") }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                    override fun onError(error: Int) {
                        if (!showing || commandDelivered) return
                        val retryable = attempts < 4 && (error == SpeechRecognizer.ERROR_NO_MATCH ||
                            error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT ||
                            error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                            error == SpeechRecognizer.ERROR_AUDIO ||
                            error == SpeechRecognizer.ERROR_CLIENT)
                        if (retryable) {
                            setIslandText("다시 들어볼게요")
                            main.postDelayed({
                                if (showing && !commandDelivered) startCommandListening(context.applicationContext)
                            }, 320)
                            return
                        }
                        setIslandText("못 들었어요")
                        main.postDelayed({
                            if (showing && !commandDelivered) {
                                try { onIdle?.invoke() } catch (e: Exception) {}
                                dismiss()
                            }
                        }, 650)
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val texts = partialResults
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        texts?.firstOrNull()?.let { if (it.isNotBlank()) setIslandText(it) }
                    }
                    override fun onResults(results: Bundle?) {
                        if (!showing || commandDelivered) return
                        val texts = results
                            ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val cmd = texts?.firstOrNull()?.trim().orEmpty()
                        if (cmd.isNotEmpty()) {
                            commandDelivered = true
                            main.removeCallbacks(timeoutRunnable)
                            setIslandText(cmd)
                            try { onCommand?.invoke(cmd) } catch (e: Exception) {}
                            main.postDelayed({ dismiss() }, 1400)
                        } else if (attempts < 4) {
                            main.postDelayed({
                                if (showing && !commandDelivered) startCommandListening(context.applicationContext)
                            }, 280)
                        } else {
                            setIslandText("못 들었어요")
                            main.postDelayed({
                                if (showing && !commandDelivered) {
                                    try { onIdle?.invoke() } catch (e: Exception) {}
                                    dismiss()
                                }
                            }, 650)
                        }
                    }
                })
            }
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "ko-KR")
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 800L)
            }
            recognizer?.startListening(intent)
        } catch (e: Exception) {
            setIslandText("음성 인식 오류")
            main.postDelayed({
                if (showing && !commandDelivered) {
                    try { onIdle?.invoke() } catch (e2: Exception) {}
                    dismiss()
                }
            }, 900)
        }
    }

    fun dismiss() {
        main.removeCallbacks(timeoutRunnable)
        main.post {
            if (!showing) return@post
            showing = false
            animators.forEach { try { it.cancel() } catch (e: Exception) {} }
            animators.clear()
            waveView?.stop()
            try { offlineCapture?.cancel() } catch (e: Exception) {}
            offlineCapture = null
            try { recognizer?.cancel(); recognizer?.destroy() } catch (e: Exception) {}
            recognizer = null
            val manager = wm
            listOf<View?>(glowView, islandView, owlView).forEach { v ->
                if (v != null) {
                    v.animate().alpha(0f).setDuration(300).withEndAction {
                        try { manager?.removeView(v) } catch (e: Exception) {}
                    }.start()
                }
            }
            glowView = null; islandView = null; owlView = null
            islandText = null; waveView = null
            onDismissed?.invoke()
        }
    }

    /** 화면 가장자리 주황 글로우 테두리 */
    class GlowView(context: Context) : View(context) {
        var intensity = 1f
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat(); val h = height.toFloat()
            if (w == 0f || h == 0f) return
            // 여러 겹 그려서 글로우처럼
            for (i in 6 downTo 1) {
                val inset = i * 3f
                paint.strokeWidth = 7f
                paint.shader = LinearGradient(
                    0f, 0f, w, h,
                    intArrayOf(ORANGE, 0xFFFFC46B.toInt(), ORANGE, 0xFFFF7A45.toInt()),
                    null, Shader.TileMode.CLAMP
                )
                paint.alpha = ((0.10f + 0.09f * (7 - i)) * intensity * 255).toInt().coerceIn(0, 255)
                val rect = RectF(inset, inset, w - inset, h - inset)
                canvas.drawRoundRect(rect, 64f, 64f, paint)
            }
        }
    }

    /** 파형 바 애니메이션 */
    class WaveView(context: Context) : View(context) {
        var level = 0.35f
        private var phase = 0f
        private var animator: ValueAnimator? = null
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = ORANGE
            strokeCap = Paint.Cap.ROUND
        }
        fun start() {
            animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { a -> phase = a.animatedValue as Float; invalidate() }
                start()
            }
        }
        fun stop() { animator?.cancel(); animator = null }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val bars = 5
            val bw = width / (bars * 2f)
            paint.strokeWidth = bw * 0.9f
            for (i in 0 until bars) {
                val amp = (0.35f + 0.65f * kotlin.math.abs(sin(phase + i * 0.9f))) * level
                val half = height / 2f * amp
                val x = bw + i * bw * 2f
                canvas.drawLine(x, height / 2f - half, x, height / 2f + half, paint)
            }
        }
    }
}
