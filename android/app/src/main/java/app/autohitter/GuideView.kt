package app.autohitter

import android.annotation.SuppressLint
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.os.Build
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlin.math.max
import kotlin.math.min

/**
 * 화면 전체를 덮는 투명 오버레이.
 * 평소에는 터치를 통과시키며 감지 영역·타격 지점·인식된 공을 그리고,
 * 설정 중에는 터치를 받아 영역/지점/색을 지정한다.
 */
@SuppressLint("ViewConstructor")
class GuideView(private val svc: CaptureService) : View(svc) {
    companion object {
        const val NONE = 0
        const val REGION = 1
        const val HIT = 2
        const val COLOR = 3
        const val LEARN = 4   // 공 자동 인식 중 (터치는 게임으로 통과)
    }

    var mode = NONE
        private set

    private val dp = resources.displayMetrics.density
    private val regionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = 0xFF4DD2FF.toInt()
        pathEffect = DashPathEffect(floatArrayOf(10 * dp, 6 * dp), 0f)
    }
    private val hitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = 0xFFFF4D6D.toInt()
        pathEffect = DashPathEffect(floatArrayOf(6 * dp, 6 * dp), 0f)
    }
    private val crossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = 0xFFFF4D6D.toInt()
    }
    private val ballPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 1.5f * dp; color = 0xFF4DFF88.toInt()
    }
    private val flashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 3 * dp; color = 0xFF4DD2FF.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 14 * dp; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0141B22.toInt() }
    private val warnBoxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0B3261E.toInt() }

    private var drag: RectF? = null
    private var downX = 0f
    private var downY = 0f

    fun params(touch: Boolean): WindowManager.LayoutParams {
        var flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
        if (!touch) flags = flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = android.view.Gravity.TOP or android.view.Gravity.START
            // 0.8 이하여야 Android 12+에서 아래 앱으로 터치가 통과된다.
            alpha = if (touch) 1f else 0.8f
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    fun setMode(m: Int, wm: WindowManager) {
        mode = m
        drag = null
        try { wm.updateViewLayout(this, params(m == REGION || m == HIT || m == COLOR)) } catch (_: Exception) {}
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cfg = svc.cfg
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat()) // 이후로는 화면 좌표로 그린다
        if (mode == REGION || mode == HIT) c.drawColor(0x55000000)
        if (cfg.guide || mode != NONE) {
            val d = drag
            if (d != null) {
                c.drawRect(d, regionPaint)
            } else if (!svc.scanningZone()) {
                // 흰 네모를 찾는 동안에는 그리지 않는다(영역 선이 네모 선을 덮으면 캡처에서 네모를 못 찾는다).
                svc.region()?.let { r -> c.drawRect(r[0].toFloat(), r[1].toFloat(), r[2].toFloat(), r[3].toFloat(), regionPaint) }
            }
            run {
                val (x, y) = svc.hitPoint()
                if (!cfg.sizeMode) c.drawCircle(x, y, cfg.radius.toFloat(), hitPaint)
                val k = 12 * dp
                c.drawLine(x - k, y, x - 3 * dp, y, crossPaint)
                c.drawLine(x + 3 * dp, y, x + k, y, crossPaint)
                c.drawLine(x, y - k, x, y - 3 * dp, crossPaint)
                c.drawLine(x, y + 3 * dp, x, y + k, crossPaint)
            }
            // 작동 중에는 공 표시를 그리지 않는다(캡처에 섞여 인식을 방해하지 않도록).
            if (!svc.active && mode == NONE) {
                svc.lastBall?.let { c.drawCircle(it.x, it.y, it.r + 6 * dp, ballPaint) }
            }
        }
        // 탭한 순간 타격 지점이 잠깐 번쩍인다.
        val since = (System.nanoTime() - svc.lastTapNs) / 1e6
        if (since < 250) {
            val fx = svc.lastTapX
            val fy = svc.lastTapY
            flashPaint.alpha = (255 * (1 - since / 250)).toInt()
            c.drawCircle(fx, fy, (14 + since / 8).toFloat() * dp, flashPaint)
            postInvalidateOnAnimation()
        }
        val msg = when (mode) {
            REGION -> "공이 날아오는 부분을 끌어서 그리세요 (흰 네모 자동은 꺼져요)"
            HIT -> "공을 칠 곳(탭할 곳)을 누르세요"
            COLOR -> "화면에 보이는 공을 누르세요"
            LEARN -> "공이 한 번 날아오게 해 주세요 (찾는 중…)"
            else -> when {
                System.nanoTime() < svc.noticeUntilNs -> svc.notice
                // 자동 탭이 꺼져 있으면 칠 수 없으니 계속 띄워 둔다(설정 창을 접고 게임을 해도 보이게).
                TapService.instance == null -> CaptureService.A11Y_OFF_MSG
                else -> null
            }
        }
        if (msg != null) drawNotice(c, msg, if (msg == CaptureService.A11Y_OFF_MSG) warnBoxPaint else boxPaint)
        c.restore()
    }

    /** 화면 위쪽 가운데에 안내 글을 그린다. 폭이 좁은 화면(커버 화면)에서도 잘리지 않게 줄을 나눈다. */
    private fun drawNotice(c: Canvas, msg: String, box: Paint) {
        val cx = svc.screenW / 2f
        val maxW = svc.screenW - 40 * dp
        val lines = ArrayList<String>()
        for (para in msg.split('\n')) {
            var s = para
            while (s.isNotEmpty() && lines.size < 6) {
                var n = textPaint.breakText(s, true, maxW, null).coerceAtLeast(1)
                // 낱말 중간에서 끊지 않도록 가능하면 띄어쓰기에서 나눈다
                if (n < s.length) s.lastIndexOf(' ', n).let { if (it > n / 2) n = it + 1 }
                lines.add(s.substring(0, n).trim())
                s = s.substring(n).trimStart()
            }
        }
        val lh = textPaint.textSize * 1.3f
        val tw = min((lines.maxOfOrNull { textPaint.measureText(it) } ?: 0f) + 32 * dp, svc.screenW - 16 * dp)
        val top = 84 * dp
        c.drawRoundRect(cx - tw / 2, top, cx + tw / 2, top + lines.size * lh + 16 * dp, 12 * dp, 12 * dp, box)
        lines.forEachIndexed { i, s -> c.drawText(s, cx, top + 8 * dp + (i + 1) * lh - textPaint.textSize * 0.3f, textPaint) }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mode == NONE || mode == LEARN) return false
        val cfg = svc.cfg
        val x = e.rawX
        val y = e.rawY
        when (mode) {
            REGION -> when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = x; downY = y; drag = RectF(x, y, x, y)
                }
                MotionEvent.ACTION_MOVE -> drag = RectF(min(downX, x), min(downY, y), max(downX, x), max(downY, y))
                MotionEvent.ACTION_UP -> {
                    val r = drag
                    if (r != null && r.width() > 40 && r.height() > 40) {
                        cfg.regL = r.left.toInt(); cfg.regT = r.top.toInt()
                        cfg.regR = r.right.toInt(); cfg.regB = r.bottom.toInt()
                        cfg.autoZone = false // 직접 그리면 그 영역을 쓴다(흰 네모 자동은 끔)
                        cfg.save()
                        svc.onRegionChanged()
                    }
                    svc.setEdit(NONE)
                }
            }
            HIT -> {
                cfg.hitX = x; cfg.hitY = y
                if (e.actionMasked == MotionEvent.ACTION_UP) {
                    cfg.save()
                    svc.setEdit(NONE)
                }
            }
            COLOR -> if (e.actionMasked == MotionEvent.ACTION_UP) {
                svc.pickAt = floatArrayOf(x, y)
                svc.setEdit(NONE)
            }
        }
        invalidate()
        return true
    }
}
