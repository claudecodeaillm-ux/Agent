package com.depiy.agent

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
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 다른 앱 위에 떠 있는 모노드피 작업 상태 알약.
 * 화면 조작 세션이 백그라운드(다른 앱 화면)에서 진행되는 동안
 * "모노드피 · 3/30단계 · 판단 중…" 같은 진행 상태를 항상 보이게 해 준다.
 */
object MonoStatusOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var root: LinearLayout? = null
    private var textView: TextView? = null
    private var wm: WindowManager? = null
    private var lastText = ""

    fun canDraw(c: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(c)

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun show(context: Context, text: String) {
        val ctx = context.applicationContext
        main.post { showOnMain(ctx, text) }
    }

    fun update(context: Context, text: String) {
        val ctx = context.applicationContext
        main.post { updateOnMain(ctx, text) }
    }

    fun hide() {
        main.post { hideOnMain() }
    }

    private fun showOnMain(ctx: Context, text: String) {
        try {
            if (!canDraw(ctx)) return
            if (root == null) {
                val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                wm = manager
                val pill = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(ctx, 12), dp(ctx, 7), dp(ctx, 14), dp(ctx, 7))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(ctx, 22).toFloat()
                        setColor(0xF20E0F12.toInt())
                        setStroke(dp(ctx, 1), 0x66F8935F)
                    }
                    elevation = dp(ctx, 8).toFloat()
                }
                val dotView = View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(0xFFF8935F.toInt())
                    }
                }
                pill.addView(dotView, LinearLayout.LayoutParams(dp(ctx, 8), dp(ctx, 8)).apply { rightMargin = dp(ctx, 8) })
                val tv = TextView(ctx).apply {
                    setTextColor(Color.WHITE)
                    textSize = 12.5f
                    maxLines = 2
                }
                pill.addView(tv)
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                val p = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = dp(ctx, 42)
                }
                try {
                    manager.addView(pill, p)
                } catch (e: Exception) {
                    root = null; textView = null; wm = null
                    return
                }
                root = pill
                textView = tv
            }
            updateOnMain(ctx, text)
        } catch (e: Exception) {
            root = null; textView = null; wm = null
        }
    }

    private fun updateOnMain(ctx: Context, text: String) {
        val tv = textView ?: return
        val t = ("모노드피 · " + text).take(120)
        if (t == lastText) return
        lastText = t
        try { tv.text = t } catch (e: Exception) {}
    }

    private fun hideOnMain() {
        val v = root
        root = null; textView = null; lastText = ""
        if (v != null) {
            try { wm?.removeView(v) } catch (e: Exception) {}
        }
    }
}
