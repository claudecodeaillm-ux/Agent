package com.depiy.agent

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import kotlin.math.hypot

/**
 * 화면 조작 중 다른 앱 위에 떠다니는 부엉이 커서 (자체 구현).
 * moveTo로 클릭 지점까지 날아가고, 도착하면 주황 링이 퍼지는 클릭 표시를 한다.
 */
object MonoCursorOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var owl: ImageView? = null
    private var label: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var animator: ValueAnimator? = null
    private var curX = 0f
    private var curY = 0f

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun canDraw(c: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(c)

    private fun ensure(context: Context): Boolean {
        if (root != null) return true
        if (!canDraw(context)) return false
        val ctx = context.applicationContext
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        val size = dp(ctx, 76)
        val frame = FrameLayout(ctx)
        val owlView = ImageView(ctx).apply {
            try { setImageDrawable(ctx.packageManager.getApplicationIcon(ctx.packageName)) } catch (e: Exception) {}
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 56), dp(ctx, 56), Gravity.CENTER_HORIZONTAL or Gravity.TOP)
        }
        owl = owlView
        frame.addView(owlView)
        val labelView = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.WHITE)
            maxLines = 1
            setPadding(dp(ctx, 10), dp(ctx, 4), dp(ctx, 10), dp(ctx, 4))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 14).toFloat()
                setColor(0xE61A120B.toInt())
                setStroke(dp(ctx, 1), 0xFFF8935F.toInt())
            }
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM
            )
            visibility = View.GONE
        }
        label = labelView
        frame.addView(labelView)
        root = frame
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = ctx.resources.displayMetrics.widthPixels / 2 - size / 2
            y = ctx.resources.displayMetrics.heightPixels / 3
        }
        params = p
        curX = p.x.toFloat(); curY = p.y.toFloat()
        try {
            manager.addView(frame, p)
        } catch (e: Exception) {
            // 권한이 막 풀렸거나 배지/토큰 문제로 addView가 실패해도 앱이 죽지 않게
            root = null; owl = null; label = null; params = null; wm = null
            return false
        }
        frame.alpha = 0f
        frame.animate().alpha(1f).setDuration(250).start()
        return true
    }

    /** (x,y) 화면 좌표로 부엉이 이동. label이 있으면 말풍선 표시. 도착 시 클릭 링. */
    fun moveTo(context: Context, x: Float, y: Float, labelText: String?, onArrive: ((Boolean) -> Unit)? = null) {
        main.post {
            if (!ensure(context)) { onArrive?.invoke(false); return@post }
            val ctx = context.applicationContext
            val size = dp(ctx, 76)
            val targetX = x - size / 2f
            val targetY = y - dp(ctx, 28) // 부엉이 중심이 지점에 오도록
            label?.apply {
                if (labelText.isNullOrBlank()) visibility = View.GONE
                else { text = labelText; visibility = View.VISIBLE }
            }
            animator?.cancel()
            val startX = curX; val startY = curY
            val dist = hypot(targetX - startX, targetY - startY)
            val duration = (dist / 2.2f).toLong().coerceIn(280, 900)
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = duration
                interpolator = DecelerateInterpolator()
                addUpdateListener { a ->
                    val t = a.animatedValue as Float
                    curX = startX + (targetX - startX) * t
                    curY = startY + (targetY - startY) * t
                    // 살짝 곡선으로 날기
                    val lift = kotlin.math.sin(t * Math.PI).toFloat() * dp(ctx, 26)
                    params?.let { p ->
                        p.x = curX.toInt(); p.y = (curY - lift).toInt()
                        try { wm?.updateViewLayout(root, p) } catch (e: Exception) {}
                    }
                    owl?.rotation = (targetX - startX).coerceIn(-300f, 300f) / 300f * 14f * (1 - t)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        clickRing(context)
                        onArrive?.invoke(true)
                    }
                })
                start()
            }
        }
    }

    private fun clickRing(context: Context) {
        val ctx = context.applicationContext
        val manager = wm ?: return
        val size = dp(ctx, 44)
        val ring = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(ctx, 3), 0xFFF8935F.toInt())
            }
        }
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
        val p = WindowManager.LayoutParams(
            size, size, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (curX + dp(ctx, 76) / 2 - size / 2).toInt()
            y = (curY + dp(ctx, 28) - size / 2).toInt()
        }
        try { manager.addView(ring, p) } catch (e: Exception) { return }
        ring.scaleX = 0.4f; ring.scaleY = 0.4f; ring.alpha = 1f
        ring.animate().scaleX(1.8f).scaleY(1.8f).alpha(0f).setDuration(480)
            .withEndAction { try { manager.removeView(ring) } catch (e: Exception) {} }
            .start()
        owl?.animate()?.scaleX(0.82f)?.scaleY(0.82f)?.setDuration(110)
            ?.withEndAction { owl?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(160)?.start() }
            ?.start()
    }

    fun hide() {
        main.post {
            animator?.cancel(); animator = null
            val view = root
            root = null; owl = null; label = null; params = null
            if (view != null) {
                view.animate().alpha(0f).setDuration(250)
                    .withEndAction { try { wm?.removeView(view) } catch (e: Exception) {} }
                    .start()
            }
        }
    }
}
