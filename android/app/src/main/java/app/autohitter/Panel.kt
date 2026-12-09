package app.autohitter

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.min

/** 화면 옆에 떠 있는 설정 창. 접으면 작은 동그란 버튼이 된다. */
class Panel(private val svc: CaptureService, private val wm: WindowManager) {
    private val ctx = android.view.ContextThemeWrapper(svc, android.R.style.Theme_Material)
    private val cfg = svc.cfg
    private val dp = svc.resources.displayMetrics.density
    private fun p(v: Int) = (v * dp).toInt()

    private val green = 0xFF2FA35F.toInt()
    private val red = 0xFFE3392B.toInt()
    private val ink = 0xFFECF2EE.toInt()
    private val mut = 0xFF9DB0A3.toInt()
    private val line = 0xFF34463B.toInt()

    private var panelView: View? = null
    private var bubble: TextView? = null
    private var bubbleY = p(120)
    private val refreshers = mutableListOf<() -> Unit>()

    private lateinit var statusTv: TextView
    private lateinit var warnTv: TextView
    private lateinit var startBtn: TextView
    private lateinit var regionBtn: TextView
    private lateinit var hitBtn: TextView
    private lateinit var colorBtn: TextView
    private lateinit var swatch: View
    private lateinit var colorTv: TextView

    fun show() = expand()

    fun hide() {
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView = null
        bubble = null
    }

    private fun lp(w: Int, h: Int, y: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.TOP or Gravity.END
        x = 0
        this.y = y
    }

    private fun expand() {
        hide()
        val v = build()
        v.measure(
            View.MeasureSpec.makeMeasureSpec(p(292), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        val maxH = (svc.screenH * 0.82).toInt()
        val h = min(v.measuredHeight, maxH)
        val top = ((svc.screenH - h) / 2).coerceAtLeast(p(24))
        wm.addView(v, lp(p(292), h, top))
        panelView = v
        refresh()
        status()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun collapse() {
        hide()
        val b = TextView(ctx).apply {
            text = "⚙"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            background = round(if (svc.active) green else 0xEE141B22.toInt(), p(28), line)
        }
        var downY = 0f
        var startY = 0
        var moved = false
        b.setOnTouchListener { view, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downY = e.rawY; startY = bubbleY; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dy = e.rawY - downY
                    if (abs(dy) > p(8)) moved = true
                    if (moved) {
                        bubbleY = (startY + dy).toInt().coerceIn(0, svc.screenH - p(64))
                        wm.updateViewLayout(view, lp(p(56), p(56), bubbleY))
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) expand()
            }
            true
        }
        wm.addView(b, lp(p(56), p(56), bubbleY))
        bubble = b
    }

    private fun round(fill: Int, r: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = r.toFloat()
        if (stroke != null) setStroke(p(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int = ink, bold: Boolean = false) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun btn(s: String, onClick: () -> Unit) = TextView(ctx).apply {
        text = s
        textSize = 14f
        gravity = Gravity.CENTER
        setTextColor(ink)
        minHeight = p(42)
        setPadding(p(6), p(4), p(6), p(4))
        background = round(Color.TRANSPARENT, p(10), line)
        setOnClickListener { onClick() }
    }

    private fun rowOf(vararg views: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) marginStart = p(6)
            })
        }
    }

    private fun LinearLayout.gap(h: Int) = addView(View(ctx), LinearLayout.LayoutParams(1, p(h)))

    private fun LinearLayout.section(s: String) {
        gap(14)
        addView(text(s, 13f, mut, true))
        gap(4)
    }

    /** 두 가지 이상 중 하나를 고르는 버튼 줄 */
    private fun LinearLayout.seg(options: List<String>, get: () -> Int, set: (Int) -> Unit) {
        val btns = options.mapIndexed { i, s -> btn(s) { set(i); cfg.save(); refresh() } }
        addView(rowOf(*btns.toTypedArray()))
        refreshers += {
            btns.forEachIndexed { i, b ->
                val on = get() == i
                b.background = round(if (on) green else Color.TRANSPARENT, p(10), if (on) green else line)
                b.setTextColor(if (on) Color.WHITE else ink)
            }
        }
        gap(4)
    }

    /** 이름, 값, −/+ 버튼, 슬라이더 */
    private fun LinearLayout.seek(
        label: String, lo: Int, hi: Int, step: Int, fmt: (Int) -> String,
        get: () -> Int, set: (Int) -> Unit,
    ) {
        val value = text("", 14f, green, true)
        val sb = SeekBar(ctx).apply { max = hi - lo }
        fun apply(v: Int, fromBar: Boolean) {
            val c = v.coerceIn(lo, hi)
            set(c)
            value.text = fmt(c)
            if (!fromBar) sb.progress = c - lo
            cfg.save()
        }
        val minus = btn("−") { apply(get() - step, false) }
        val plus = btn("+") { apply(get() + step, false) }
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(label, 14f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { marginEnd = p(6) })
            addView(minus, LinearLayout.LayoutParams(p(40), p(36)))
            addView(plus, LinearLayout.LayoutParams(p(40), p(36)).apply { marginStart = p(4) })
        }
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, pr: Int, fromUser: Boolean) {
                if (fromUser) apply(pr + lo, true)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        addView(top)
        addView(sb)
        refreshers += { value.text = fmt(get()); sb.progress = get() - lo }
        gap(2)
    }

    private fun LinearLayout.toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
        val sw = android.widget.Switch(ctx).apply {
            text = label
            textSize = 14f
            setTextColor(ink)
            minHeight = p(44)
            setOnCheckedChangeListener { _, on -> set(on); cfg.save() }
        }
        addView(sw)
        refreshers += { if (sw.isChecked != get()) sw.isChecked = get() }
    }

    private fun build(): View {
        refreshers.clear()
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p(14), p(12), p(14), p(16))
        }
        val title = text("공 자동 타격기", 18f, ink, true)
        val fold = btn("접기") { collapse() }
        col.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(fold, LinearLayout.LayoutParams(p(64), p(38)))
        })
        statusTv = text("", 13f, mut)
        col.addView(statusTv)
        warnTv = text("", 13f, 0xFFFFB4A8.toInt())
        col.addView(warnTv)
        col.gap(8)
        startBtn = btn("▶ 시작") { toggleStart() }.apply { textSize = 18f; minHeight = p(52) }
        col.addView(startBtn)

        col.section("1. 위치 정하기")
        regionBtn = btn("감지 영역") { edit(GuideView.REGION) }
        hitBtn = btn("타격 지점") { edit(GuideView.HIT) }
        col.addView(rowOf(regionBtn, hitBtn))
        col.gap(6)
        col.addView(btn("감지 영역 지우기 (화면 전체)") {
            cfg.regL = -1; cfg.regT = -1; cfg.regR = -1; cfg.regB = -1; cfg.save(); refresh()
        })

        col.section("2. 공 찾는 방법")
        col.seg(listOf("공 색으로", "움직임으로"), { if (cfg.motion) 1 else 0 }) { cfg.motion = it == 1 }
        swatch = View(ctx)
        colorTv = text("", 13f, mut)
        colorBtn = btn("공 색 찍기") { edit(GuideView.COLOR) }
        col.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(swatch, LinearLayout.LayoutParams(p(28), p(28)).apply { marginEnd = p(8) })
            addView(colorTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(colorBtn, LinearLayout.LayoutParams(p(104), p(40)))
        })
        col.gap(4)
        col.seek("색 허용 범위", 0, 150, 5, { "$it" }, { cfg.tol }) { cfg.tol = it }
        col.seek("움직임 기준 (낮을수록 민감)", 5, 120, 5, { "$it" }, { cfg.motionThresh }) { cfg.motionThresh = it }
        col.seek("공 최소 크기", 2, 400, 2, { "${it}px" }, { cfg.minD }) { cfg.minD = it }
        col.seek("공 최대 크기", 4, 800, 5, { "${it}px" }, { cfg.maxD }) { cfg.maxD = it }

        col.section("3. 언제 탭할까")
        col.seg(listOf("지점에 도착", "공이 커지면"), { if (cfg.sizeMode) 1 else 0 }) { cfg.sizeMode = it == 1 }
        col.seek("타격 지점 범위", 5, 800, 5, { "${it}px" }, { cfg.radius }) { cfg.radius = it }
        col.seek("목표 공 크기 (커지면 모드)", 5, 800, 5, { "${it}px" }, { cfg.target }) { cfg.target = it }
        col.seek("타이밍 보정 (+ 빨리, − 늦게)", -300, 300, 5, { if (it > 0) "+${it}ms" else "${it}ms" }, { cfg.offset }) { cfg.offset = it }
        col.toggle("휘는 공 궤적 예측", { cfg.curve }) { cfg.curve = it }

        col.section("4. 탭 방식")
        col.seek("탭 누르는 시간", 1, 200, 5, { "${it}ms" }, { cfg.hold }) { cfg.hold = it }
        col.seek("탭 후 쉬는 시간", 50, 2000, 50, { "${it}ms" }, { cfg.cooldown }) { cfg.cooldown = it }
        col.toggle("화면에 영역·지점 표시", { cfg.guide }) { cfg.guide = it }

        col.gap(14)
        col.addView(btn("앱 종료") { svc.stopSelf() }.apply { setTextColor(0xFFFFB4A8.toInt()) })

        return ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            background = round(0xF0141B22.toInt(), p(16), line)
            addView(col)
        }
    }

    private fun edit(mode: Int) {
        if (svc.active) svc.setActive(false)
        svc.setEdit(if (svc.editMode() == mode) GuideView.NONE else mode)
    }

    private fun toggleStart() {
        if (svc.active) {
            svc.setActive(false)
            refresh()
            return
        }
        if (!cfg.hasHit()) {
            warnTv.text = "먼저 '타격 지점'을 정하세요."
            return
        }
        if (TapService.instance == null) {
            warnTv.text = "접근성 서비스가 꺼져 있어요. 앱 첫 화면에서 켜 주세요."
            return
        }
        svc.setEdit(GuideView.NONE)
        svc.setActive(true)
        collapse() // 게임을 가리지 않도록 접는다
    }

    fun refresh() {
        if (panelView == null) {
            bubble?.background = round(if (svc.active) green else 0xEE141B22.toInt(), p(28), line)
            return
        }
        refreshers.forEach { it() }
        val mode = svc.editMode()
        regionBtn.text = if (mode == GuideView.REGION) "취소" else "감지 영역"
        hitBtn.text = if (mode == GuideView.HIT) "취소" else "타격 지점"
        colorBtn.text = if (mode == GuideView.COLOR) "취소" else "공 색 찍기"
        startBtn.text = if (svc.active) "■ 정지" else "▶ 시작"
        startBtn.background = round(if (svc.active) 0xFF3A4A40.toInt() else red, p(12))
        startBtn.setTextColor(Color.WHITE)
        swatch.background = round(0xFF000000.toInt() or cfg.color, p(14), Color.WHITE)
        colorTv.text = String.format("#%06X", cfg.color)
    }

    fun status() {
        val b = bubble
        if (b != null) {
            b.background = round(if (svc.active) green else 0xEE141B22.toInt(), p(28), line)
            return
        }
        if (panelView == null) return
        val st = if (svc.active) "작동 중" else "대기"
        statusTv.text = "$st · ${svc.fps.toInt()} FPS · 공 ${if (svc.seen) "보임" else "없음"} · 탭 ${svc.taps}회"
        val w = when {
            TapService.instance == null -> "접근성 서비스가 꺼져 있어요."
            !cfg.hasHit() -> "'타격 지점'을 정해 주세요."
            svc.tapFailed -> "탭을 보내지 못했어요. 접근성 서비스를 확인하세요."
            else -> ""
        }
        if (warnTv.text.toString() != w) warnTv.text = w
    }
}
