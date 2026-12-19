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
 * 화면 조작 중 다른 앱 위에 떠다니는 핀(압정) 커서 (자체 구현).
 *
 * - res/drawable-nodpi/ic_pin_cursor.png (주황색 3D 핀, 투명 배경)을 커서로 쓴다.
 * - 핀의 가장 뾰족한 아래 끝(팁)이 정확히 목표 (x, y) 화면 좌표에 닿도록 창 위치를 계산한다:
 *     windowX = x - (pinLeftInRoot + TIP_FRAC_X * pinW)
 *     windowY = y - (labelH + TIP_FRAC_Y * pinH)
 *   (TIP_FRAC 은 ic_pin_cursor.png 의 알파 마스크에서 잰 값 — 260x512 에서 팁 ≈ (78.9, 508.8))
 * - moveTo 로 이동한 뒤 누르는 애니메이션(살짝 내려찍기 + 축소 + 주황 링 파동)을 보여준다.
 * - 오버레이는 FLAG_NOT_TOUCHABLE 이어서 접근성 터치(clickAt)와 겹쳐도 터치를 가로채지 않는다.
 */
object MonoCursorOverlay {
    private const val TIP_FRAC_X = 0.3033f
    private const val TIP_FRAC_Y = 0.9938f
    private const val PIN_W_DP = 66
    private const val PIN_H_DP = 130
    private const val LABEL_H_DP = 28
    private const val ROOT_W_DP = 160

    private val main = Handler(Looper.getMainLooper())
    private var wm: WindowManager? = null
    private var root: FrameLayout? = null
    private var pin: ImageView? = null
    private var label: TextView? = null
    private var params: WindowManager.LayoutParams? = null
    private var animator: ValueAnimator? = null
    private var curX = 0f
    private var curY = 0f
    private var curLabelX = 0f
    private var curLabelY = 0f
    private var labelParams: WindowManager.LayoutParams? = null
    private var labelView: TextView? = null

    /** 핀 팁이 루트 창 안에서 차지하는 위치(px) */
    private fun tipInRoot(c: Context): Pair<Float, Float> {
        val rootW = dp(c, ROOT_W_DP).toFloat()
        val pinW = dp(c, PIN_W_DP).toFloat()
        val pinH = dp(c, PIN_H_DP).toFloat()
        val labelH = dp(c, LABEL_H_DP).toFloat()
        val pinLeft = (rootW - pinW) / 2f
        return (pinLeft + TIP_FRAC_X * pinW) to (labelH + TIP_FRAC_Y * pinH)
    }

    private fun pinLeftInRoot(c: Context): Float =
        (dp(c, ROOT_W_DP) - dp(c, PIN_W_DP)) / 2f

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()

    fun canDraw(c: Context): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(c)

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    private fun baseFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun fullScreenCoords(p: WindowManager.LayoutParams) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try { p.fitInsetsTypes = 0 } catch (_: Throwable) {}
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try { p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES } catch (_: Throwable) {}
        }
    }

    private fun pinDrawable(c: Context): android.graphics.drawable.Drawable? {
        return try {
            val id = c.resources.getIdentifier("ic_pin_cursor", "drawable", c.packageName)
            if (id != 0) c.getDrawable(id) else null
        } catch (t: Throwable) { null }
            ?: try { c.packageManager.getApplicationIcon(c.packageName) } catch (t: Throwable) { null }
    }

    private fun ensure(context: Context): Boolean {
        if (root != null) return true
        if (!canDraw(context)) return false
        val ctx = context.applicationContext
        val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        wm = manager
        val rootW = dp(ctx, ROOT_W_DP)
        val rootH = dp(ctx, LABEL_H_DP) + dp(ctx, PIN_H_DP)
        val frame = FrameLayout(ctx).apply {
            clipChildren = false
            clipToPadding = false
        }
        val pinView = ImageView(ctx).apply {
            setImageDrawable(pinDrawable(ctx))
            scaleType = ImageView.ScaleType.FIT_XY
            layoutParams = FrameLayout.LayoutParams(
                dp(ctx, PIN_W_DP), dp(ctx, PIN_H_DP),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            ).apply { topMargin = dp(ctx, LABEL_H_DP) }
            pivotX = dp(ctx, PIN_W_DP) * TIP_FRAC_X
            pivotY = dp(ctx, PIN_H_DP) * TIP_FRAC_Y
        }
        pin = pinView
        frame.addView(pinView)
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
                FrameLayout.LayoutParams.WRAP_CONTENT, dp(ctx, LABEL_H_DP - 4),
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
            visibility = View.GONE
        }
        label = labelView
        frame.addView(labelView)
        root = frame
        val p = WindowManager.LayoutParams(
            rootW, rootH, overlayType(), baseFlags(), PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            fullScreenCoords(this)
            val (tx, ty) = tipInRoot(ctx)
            x = (ctx.resources.displayMetrics.widthPixels / 2 - tx).toInt()
            y = (ctx.resources.displayMetrics.heightPixels / 3 - ty).toInt()
        }
        params = p
        curX = p.x.toFloat(); curY = p.y.toFloat()
        try {
            manager.addView(frame, p)
        } catch (e: Exception) {
            // 권한이 막 풀렸거나 배지/토큰 문제로 addView가 실패해도 앱이 죽지 않게
            root = null; pin = null; label = null; params = null; wm = null
            return false
        }
        frame.alpha = 0f
        frame.animate().alpha(1f).setDuration(250).start()
        return true
    }

    /** (x,y) 화면 좌표에 핀 팁이 닿도록 이동. label이 있으면 말풍선 표시. 도착 시 누르기 연출 + 클릭 링. */
    fun moveTo(context: Context, x: Float, y: Float, labelText: String?, onArrive: ((Boolean) -> Unit)? = null) {
        main.post {
            if (!ensure(context)) { onArrive?.invoke(false); return@post }
            val ctx = context.applicationContext
            val (tipX, tipY) = tipInRoot(ctx)
            val targetX = x - tipX
            val targetY = y - tipY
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
                    // 살짝 곡선으로 날아가듯 위로 뜨는 연출
                    val lift = kotlin.math.sin(t * Math.PI).toFloat() * dp(ctx, 22)
                    params?.let { p ->
                        p.x = curX.toInt(); p.y = (curY - lift).toInt()
                        try { wm?.updateViewLayout(root, p) } catch (e: Exception) {}
                    }
                    // 이동 방향에 따라 핀을 살짝 기울인다(도착하면 0)
                    pin?.rotation = (targetX - startX).coerceIn(-400f, 400f) / 400f * 12f * (1 - t)
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        params?.let { p ->
                            p.x = targetX.toInt(); p.y = targetY.toInt()
                            try { wm?.updateViewLayout(root, p) } catch (e: Exception) {}
                        }
                        pressAnimation(ctx)
                        clickRing(context, x, y)
                        onArrive?.invoke(true)
                    }
                })
                start()
            }
        }
    }

    /** 핀을 목표 지점에 콕 내려찍는 애니메이션 (팁 기준 피벗으로 축소 → 복귀) */
    private fun pressAnimation(context: Context) {
        val ctx = context.applicationContext
        val pv = pin ?: return
        pv.rotation = 0f
        pv.translationY = -dp(ctx, 16).toFloat()
        pv.scaleX = 1.06f; pv.scaleY = 1.06f
        pv.animate().translationY(0f).scaleX(0.9f).scaleY(0.9f)
            .setDuration(130)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                pv.animate().scaleX(1f).scaleY(1f).setDuration(150)
                    .withEndAction {
                        pv.animate().translationY(-dp(ctx, 4).toFloat()).setDuration(90)
                            .withEndAction { pv.animate().translationY(0f).setDuration(80).start() }
                            .start()
                    }
                    .start()
            }
            .start()
    }

    /** 핀 팁 위치(정확히 (tipScreenX, tipScreenY))에서 주황 링이 퍼진다 */
    private fun clickRing(context: Context, tipScreenX: Float, tipScreenY: Float) {
        val ctx = context.applicationContext
        val manager = wm ?: return
        val size = dp(ctx, 46)
        val ring = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
                setStroke(dp(ctx, 3), 0xFFF8935F.toInt())
            }
        }
        val p = WindowManager.LayoutParams(
            size, size, overlayType(), baseFlags(), PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            fullScreenCoords(this)
            x = (tipScreenX - size / 2f).toInt()
            y = (tipScreenY - size / 2f).toInt()
        }
        try { manager.addView(ring, p) } catch (e: Exception) { return }
        ring.scaleX = 0.35f; ring.scaleY = 0.35f; ring.alpha = 1f
        ring.animate().scaleX(1.9f).scaleY(1.9f).alpha(0f).setDuration(480)
            .withEndAction { try { manager.removeView(ring) } catch (e: Exception) {} }
            .start()
    }

    fun hide() {
        main.post {
            animator?.cancel(); animator = null
            val view = root
            root = null; pin = null; label = null; params = null
            if (view != null) {
                view.animate().alpha(0f).setDuration(250)
                    .withEndAction { try { wm?.removeView(view) } catch (e: Exception) {} }
                    .start()
            }
        }
    }
}
