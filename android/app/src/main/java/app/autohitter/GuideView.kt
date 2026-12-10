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
        const val ZONE = 5    // 스트라이크 존(흰 네모) 그리기
    }

    var mode = NONE
        private set

    private val dp = resources.displayMetrics.density
    private val regionPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = 0xFF4DD2FF.toInt()
        pathEffect = DashPathEffect(floatArrayOf(10 * dp, 6 * dp), 0f)
    }
    // 스트라이크 존: 화면 캡처에 섞여도 흰 공·노란 원으로 보이지 않는 보라색
    private val zonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = 0xFFC04DFF.toInt()
        pathEffect = DashPathEffect(floatArrayOf(4 * dp, 4 * dp), 0f)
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
        try { wm.updateViewLayout(this, params(m == REGION || m == ZONE || m == HIT || m == COLOR)) } catch (_: Exception) {}
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val cfg = svc.cfg
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        c.save()
        c.translate(-loc[0].toFloat(), -loc[1].toFloat()) // 이후로는 화면 좌표로 그린다
        if (mode == REGION || mode == ZONE || mode == HIT) c.drawColor(0x55000000)
        if (cfg.guide || mode != NONE) {
            val d = drag
            if (d != null && mode == REGION) {
                c.drawRect(d, regionPaint)
            } else if (cfg.hasRegion()) {
                c.drawRect(cfg.regL.toFloat(), cfg.regT.toFloat(), cfg.regR.toFloat(), cfg.regB.toFloat(), regionPaint)
            }
            if (d != null && mode == ZONE) {
                c.drawRect(d, zonePaint)
            } else if (cfg.hasZone() && (cfg.skipBall || cfg.skipLow || mode == ZONE)) {
                c.drawRect(cfg.zoneL.toFloat(), cfg.zoneT.toFloat(), cfg.zoneR.toFloat(), cfg.zoneB.toFloat(), zonePaint)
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
            REGION -> "공이 날아오는 부분을 끌어서 그리세요"
            ZONE -> "스트라이크 존(흰 네모)을 그대로 따라 그리세요"
            HIT -> "공을 칠 곳(탭할 곳)을 누르세요"
            COLOR -> "화면에 보이는 공을 누르세요"
            LEARN -> if (svc.regionLearning) "공이 두세 번 날아오게 해 주세요 (감지 영역 찾는 중 ${minOf(svc.flightCount, RegionFit.NEED)}/${RegionFit.NEED})"
                else "공이 한 번 날아오게 해 주세요 (공 찾는 중…)"
            else -> if (System.nanoTime() < svc.noticeUntilNs) svc.notice else null
        }
        if (msg != null) {
            val cx = svc.screenW / 2f
            val y = 110 * dp
            val tw = min(textPaint.measureText(msg) + 32 * dp, svc.screenW - 16 * dp)
            c.drawRoundRect(cx - tw / 2, y - 26 * dp, cx + tw / 2, y + 14 * dp, 12 * dp, 12 * dp, boxPaint)
            c.drawText(msg, cx, y, textPaint)
        }
        c.restore()
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (mode == NONE || mode == LEARN) return false
        val cfg = svc.cfg
        val x = e.rawX
        val y = e.rawY
        when (mode) {
            REGION, ZONE -> when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = x; downY = y; drag = RectF(x, y, x, y)
                }
                MotionEvent.ACTION_MOVE -> drag = RectF(min(downX, x), min(downY, y), max(downX, x), max(downY, y))
                MotionEvent.ACTION_UP -> {
                    val r = drag
                    if (r != null && mode == REGION && r.width() > 40 && r.height() > 40) {
                        cfg.regL = r.left.toInt(); cfg.regT = r.top.toInt()
                        cfg.regR = r.right.toInt(); cfg.regB = r.bottom.toInt()
                        cfg.save()
                        svc.onRegionChanged()
                    } else if (r != null && mode == ZONE && r.width() > 20 && r.height() > 20) {
                        cfg.zoneL = r.left.toInt(); cfg.zoneT = r.top.toInt()
                        cfg.zoneR = r.right.toInt(); cfg.zoneB = r.bottom.toInt()
                        cfg.save()
                        svc.say("스트라이크 존을 정했어요")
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
