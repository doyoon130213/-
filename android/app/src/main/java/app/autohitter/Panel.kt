package app.autohitter

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.abs

/**
 * 화면 옆에 떠 있는 작은 설정 창.
 * 늘 보이는 것은 시작/정지·타이밍·기록 저장뿐이고, 나머지는 '설정'에(더 드문 것은 그 안의 '고급 설정'에) 접어 둔다.
 * 줄이면 시작/정지 버튼 하나만 남는다: 누르면 시작/정지, 길게 누르면 메뉴, 끌면 옮기기.
 */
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
    private val warn = 0xFFFFB4A8.toInt()
    private val bg = 0xF2141B22.toInt()
    private val panelW get() = p(236)
    private val miniW get() = p(104)
    private val miniH get() = p(46)
    private val amber = 0xFFC9831B.toInt()

    private var panelView: View? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var mini: TextView? = null
    private var settingsOpen = false
    private var advancedOpen = false
    private var miniHinted = false
    private var miniKey = ""        // 작은 버튼에 지금 그려 둔 글·색(바뀔 때만 다시 칠하려고)
    private val refreshers = mutableListOf<() -> Unit>()

    private lateinit var statusTv: TextView
    private lateinit var hintTv: TextView
    private lateinit var startBtn: TextView
    private lateinit var hitBtn: TextView
    private lateinit var learnBtn: TextView
    private lateinit var regionBtn: TextView
    private lateinit var zoneBtn: TextView
    private lateinit var pickBtn: TextView
    private lateinit var timingTv: TextView
    private lateinit var swatch: View
    private lateinit var setBox: LinearLayout
    private lateinit var setBtn: TextView
    private lateinit var detailTv: TextView
    private lateinit var advBox: LinearLayout
    private lateinit var advBtn: TextView
    private lateinit var learnedTv: TextView

    /** 설정 창 열기 */
    fun show() {
        hide()
        // 열 때마다 간단한 창으로. 처음 설정이 남아 있을 때만 '설정'을 펼쳐 둔다.
        settingsOpen = !ready()
        advancedOpen = false
        val v = build()
        val lp = lp(panelW, WindowManager.LayoutParams.WRAP_CONTENT)
        lp.x = if (cfg.panelX >= 0) cfg.panelX else svc.screenW - panelW - p(8)
        lp.y = if (cfg.panelY >= 0) cfg.panelY else (svc.screenH * 0.12f).toInt()
        clamp(lp, panelW, p(200))
        wm.addView(v, lp)
        panelView = v
        panelLp = lp
        refresh()
        status()
    }

    fun hide() {
        panelView?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        mini?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView = null
        panelLp = null
        mini = null
    }

    private fun lp(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun clamp(lp: WindowManager.LayoutParams, w: Int, h: Int) {
        lp.x = lp.x.coerceIn(0, (svc.screenW - w).coerceAtLeast(0))
        lp.y = lp.y.coerceIn(0, (svc.screenH - h).coerceAtLeast(0))
    }

    /** 끌어서 옮기기. 살짝 누르면 onTap, 움직이지 않고 오래 누르면 onLong(있을 때). */
    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(
        handle: View, target: () -> View?, lpOf: () -> WindowManager.LayoutParams?, w: () -> Int, h: () -> Int,
        onTap: () -> Unit, onDrop: (WindowManager.LayoutParams) -> Unit, onLong: (() -> Unit)? = null,
    ) {
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false; var longDone = false
        val long = Runnable {
            if (moved) return@Runnable
            longDone = true
            handle.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            onLong?.invoke()
        }
        handle.setOnTouchListener { _, e ->
            val lp = lpOf() ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false; longDone = false
                    if (onLong != null) handle.postDelayed(long, ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    if (!longDone && (abs(e.rawX - dx) > p(8) || abs(e.rawY - dy) > p(8))) {
                        moved = true
                        handle.removeCallbacks(long)
                    }
                    if (moved) {
                        lp.x = (sx + e.rawX - dx).toInt(); lp.y = (sy + e.rawY - dy).toInt()
                        clamp(lp, w(), h())
                        target()?.let { try { wm.updateViewLayout(it, lp) } catch (_: Exception) {} }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    handle.removeCallbacks(long)
                    if (!longDone) { if (moved) onDrop(lp) else onTap() }
                }
                MotionEvent.ACTION_CANCEL -> {
                    handle.removeCallbacks(long)
                    if (moved) onDrop(lp)
                }
            }
            true
        }
    }

    /**
     * 줄이기: 시작/정지 버튼 하나만 남긴다.
     * 누르면 시작/정지, 길게 누르면 메뉴(작동 중이면 멈추고 연다), 끌면 옮긴다(놓으면 가까운 옆 가장자리에 붙는다).
     */
    private fun collapse() {
        hide()
        // 그리던 중이면(감지 영역 등) 그만둔다. 그대로 두면 화면 전체가 터치를 막는다.
        val m = svc.editMode()
        if (m != GuideView.NONE && m != GuideView.LEARN) svc.setEdit(GuideView.NONE)
        val b = TextView(ctx).apply {
            gravity = Gravity.CENTER
            textSize = 15f
            maxLines = 2
            includeFontPadding = false
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(Color.WHITE)
        }
        miniKey = ""
        val lp = lp(miniW, miniH)
        lp.x = if (cfg.bubX >= 0) cfg.bubX else svc.screenW
        lp.y = if (cfg.bubY >= 0) cfg.bubY else (svc.screenH * 0.3f).toInt()
        clamp(lp, miniW, miniH)
        toEdge(lp)
        draggable(b, { mini }, { lp }, { miniW }, { miniH },
            onTap = { miniTap() },
            onLong = { openMenu() },
            onDrop = { l ->
                toEdge(l)
                try { wm.updateViewLayout(b, l) } catch (_: Exception) {}
                cfg.bubX = l.x; cfg.bubY = l.y; cfg.save()
            })
        wm.addView(b, lp)
        mini = b
        status()
        if (!miniHinted && !learnBusy()) {
            miniHinted = true
            svc.say("누르면 시작·정지, 길게 누르면 메뉴", 4000)
        }
    }

    /** 가까운 옆 가장자리에 붙인다 */
    private fun toEdge(l: WindowManager.LayoutParams) {
        l.x = if (l.x + miniW / 2 < svc.screenW / 2) p(6) else (svc.screenW - miniW - p(6)).coerceAtLeast(0)
    }

    private fun learnBusy() = svc.learning || svc.regionLearning || svc.editMode() == GuideView.LEARN

    /** 작은 버튼을 눌렀을 때: 시작/정지(공 자동 인식 중이면 그만두고 메뉴로) */
    private fun miniTap() {
        when {
            learnBusy() -> { svc.cancelLearn(); show(); return }
            svc.active -> svc.setActive(false)
            else -> start()
        }
        status()
    }

    /** 메뉴 열기. 메뉴가 게임 화면을 가리면 인식을 방해할 수 있어 작동 중이면 멈춘다. */
    private fun openMenu() {
        if (svc.active) svc.setActive(false)
        if (learnBusy()) svc.cancelLearn()
        show()
    }

    // ---------- 작은 부품들 ----------

    private fun round(fill: Int, r: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = r.toFloat()
        if (stroke != null) setStroke(p(1), stroke)
    }

    private fun text(s: String, size: Float, color: Int = ink, bold: Boolean = false) = TextView(ctx).apply {
        text = s
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun btn(s: String, size: Float = 13f, onClick: () -> Unit) = TextView(ctx).apply {
        text = s
        textSize = size
        gravity = Gravity.CENTER
        setTextColor(ink)
        minHeight = p(38)
        setPadding(p(4), p(2), p(4), p(2))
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

    private fun LinearLayout.label(s: String) {
        gap(10)
        addView(text(s, 12f, mut, true))
        gap(3)
    }

    private fun LinearLayout.seg(options: List<String>, get: () -> Int, set: (Int) -> Unit) {
        val btns = options.mapIndexed { i, s -> btn(s, 12f) { set(i); cfg.save(); refresh() } }
        addView(rowOf(*btns.toTypedArray()))
        refreshers += {
            btns.forEachIndexed { i, b ->
                val on = get() == i
                b.background = round(if (on) green else Color.TRANSPARENT, p(10), if (on) green else line)
                b.setTextColor(if (on) Color.WHITE else ink)
            }
        }
        gap(2)
    }

    private fun LinearLayout.seek(label: String, lo: Int, hi: Int, fmt: (Int) -> String, get: () -> Int, set: (Int) -> Unit) {
        val value = text("", 12f, green, true)
        addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(text(label, 12f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(value)
        })
        val sb = SeekBar(ctx).apply {
            max = hi - lo
            setPadding(p(6), p(6), p(6), p(6))
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, pr: Int, fromUser: Boolean) {
                    if (fromUser) { set(pr + lo); value.text = fmt(pr + lo); cfg.save() }
                }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        }
        addView(sb)
        refreshers += { value.text = fmt(get()); sb.progress = get() - lo }
    }

    private fun LinearLayout.toggle(label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
        val sw = android.widget.Switch(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(ink)
            minHeight = p(38)
            setOnCheckedChangeListener { _, on -> if (on != get()) { set(on); cfg.save() } }
        }
        addView(sw)
        refreshers += { if (sw.isChecked != get()) sw.isChecked = get() }
    }

    /** 높이가 화면의 일정 비율을 넘으면 스크롤된다. */
    private class MaxScroll(c: Context, val maxH: () -> Int) : ScrollView(c) {
        override fun onMeasure(w: Int, h: Int) =
            super.onMeasure(w, MeasureSpec.makeMeasureSpec(maxH(), MeasureSpec.AT_MOST))
    }

    // ---------- 화면 구성 ----------

    private fun build(): View {
        refreshers.clear()
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p(12), p(8), p(12), p(12))
        }

        // 머리줄: 끌어서 창 옮기기 + 줄이기(시작/정지 버튼만 남긴다)
        val title = text("⠿ 공 타격기", 15f, ink, true).apply {
            minHeight = p(36); gravity = Gravity.CENTER_VERTICAL
        }
        val fold = btn("줄이기", 12f) { collapse() }
        col.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(fold, LinearLayout.LayoutParams(p(60), p(32)))
        })
        draggable(title, { panelView }, { panelLp }, { panelW }, { panelView?.height ?: p(200) },
            onTap = {}, onDrop = { l -> cfg.panelX = l.x; cfg.panelY = l.y; cfg.save() })

        statusTv = text("", 12f, mut)
        col.addView(statusTv)
        hintTv = text("", 12f, warn, true)
        col.addView(hintTv)
        col.gap(6)

        startBtn = btn("▶ 시작", 17f) { toggleStart() }.apply { minHeight = p(46) }
        col.addView(startBtn)

        // 타이밍: 가장 자주 만지는 값이라 밖에 둔다.
        col.label("타이밍  (늦게 치면 +, 빨리 치면 −)")
        timingTv = text("", 15f, green, true).apply { gravity = Gravity.CENTER }
        col.addView(rowOf(
            btn("−10", 13f) { nudge(-10) }, btn("−1", 13f) { nudge(-1) },
            timingTv,
            btn("+1", 13f) { nudge(1) }, btn("+10", 13f) { nudge(10) },
        ))
        col.gap(8)
        setBtn = btn("설정 ▾", 12f) {
            settingsOpen = !settingsOpen
            refresh()
        }
        col.addView(rowOf(btn("📷 기록 저장", 12f) { svc.saveRecord() }, setBtn))

        // 나머지는 전부 '설정' 안에 접어 둔다.
        setBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        buildSettings(setBox)
        col.addView(setBox)

        return MaxScroll(ctx) { (svc.screenH * 0.8f).toInt() }.apply {
            background = round(bg, p(16), line)
            addView(col)
        }
    }

    private fun buildSettings(s: LinearLayout) {
        s.label("처음 설정  (자동 인식이 공과 감지 영역을 한꺼번에 찾아요)")
        regionBtn = btn("감지 영역", 12f) { edit(GuideView.REGION) }
        learnBtn = btn("자동 인식", 12f) {
            if (learnBusy()) {
                svc.cancelLearn(); refresh()
            } else {
                svc.startLearn()
                collapse() // 게임을 할 수 있게 줄인다
            }
        }
        s.addView(rowOf(regionBtn, learnBtn))
        s.gap(6)
        hitBtn = btn("타격 지점", 12f) { edit(GuideView.HIT) }
        s.addView(hitBtn)

        // 볼 거르기: 공이 들어올 자리를 알려 주는 원이 초록이면 볼, 노랑이면 스트라이크.
        // 원 색을 못 봤을 때나 '낮은 볼'만 거를 때는 스트라이크 존(흰 네모)과 비교한다.
        s.label("볼 거르기")
        s.toggle("원 색으로 볼 알기 (노랑=스트라이크, 초록=볼)", { cfg.colorCall }) { cfg.colorCall = it; refresh() }
        s.toggle("볼은 안 치기", { cfg.skipBall }) { cfg.skipBall = it; refresh() }
        s.toggle("낮은 볼은 안 치기 (존 아래)", { cfg.skipLow }) { cfg.skipLow = it; refresh() }
        s.toggle("원이 안 보이면 볼로 보기", { cfg.unseenBall }) { cfg.unseenBall = it }
        s.gap(4)
        zoneBtn = btn("스트라이크 존", 12f) { edit(GuideView.ZONE) }
        s.addView(zoneBtn)

        s.label("연습")
        s.toggle("연습 모드 (탭은 안 하고 판정만 보기)", { cfg.practice }) { cfg.practice = it; refresh() }

        s.label("자세한 상태")
        detailTv = text("", 12f, mut)
        s.addView(detailTv)

        s.gap(8)
        advBtn = btn("고급 설정 ▾", 12f) {
            advancedOpen = !advancedOpen
            refresh()
        }
        s.addView(advBtn)
        advBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        buildAdvanced(advBox)
        s.addView(advBox)
    }

    private fun buildAdvanced(a: LinearLayout) {
        a.label("공 찾기")
        a.seg(listOf("공 색으로", "움직임으로"), { if (cfg.motion) 1 else 0 }) { cfg.motion = it == 1 }
        swatch = View(ctx)
        pickBtn = btn("공 직접 누르기", 12f) { edit(GuideView.COLOR) }
        a.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(swatch, LinearLayout.LayoutParams(p(26), p(26)).apply { marginEnd = p(8) })
            addView(pickBtn, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        })
        a.gap(4)
        a.toggle("움직이는 것만 공으로 보기", { cfg.moveOnly }) { cfg.moveOnly = it }
        a.seek("색 허용 범위", 0, 150, { "$it" }, { cfg.tol }) { cfg.tol = it }
        a.seek("움직임 기준 (낮을수록 민감)", 5, 120, { "$it" }, { cfg.motionThresh }) { cfg.motionThresh = it }
        a.seek("공 최소 크기", 2, 400, { "${it}px" }, { cfg.minD }) { cfg.minD = it }
        a.seek("공 최대 크기 (0=자동)", 0, 800, { if (it == 0) "자동" else "${it}px" }, { cfg.maxD }) { cfg.maxD = it }

        a.label("노란 원 (공이 들어올 자리 표시)")
        a.toggle("노란 원에 공이 올 때 탭", { cfg.useMarker }) { cfg.useMarker = it }
        a.toggle("노란 원 자리를 탭", { cfg.tapMarker }) { cfg.tapMarker = it }
        learnedTv = text("", 12f, mut)
        a.addView(learnedTv)
        a.addView(btn("배운 도착 크기 지우기", 12f) { svc.clearLearned(); refresh() })

        a.label("언제 탭할까")
        a.seg(listOf("공이 커지면", "지점에 도착"), { if (cfg.sizeMode) 0 else 1 }) { cfg.sizeMode = it == 0 }
        a.seek("도착할 때 공 지름 (0=자동)", 0, 800, {
            if (it == 0) "자동(${(minOf(svc.screenW, svc.screenH) * Cfg.AUTO_TARGET).toInt()}px)" else "${it}px"
        }, { cfg.target }) { cfg.target = it }
        a.seek("타격 지점 범위 (지점에 도착)", 5, 800, { "${it}px" }, { cfg.radius }) { cfg.radius = it }
        a.toggle("휘는 공 계산 (곡선 궤적)", { cfg.curve }) { cfg.curve = it }

        a.label("볼 거르기")
        a.seek("존 여유 (+면 넓게, −면 좁게)", -60, 60, { if (it > 0) "+${it}px" else "${it}px" }, { cfg.zoneMargin }) { cfg.zoneMargin = it }
        a.addView(btn("스트라이크 존 지우기", 12f) {
            cfg.zoneL = -1; cfg.zoneT = -1; cfg.zoneR = -1; cfg.zoneB = -1; cfg.save(); refresh()
        })

        a.label("탭")
        a.seek("누르는 시간", 1, 200, { "${it}ms" }, { cfg.hold }) { cfg.hold = it }
        a.seek("탭 후 쉬는 시간", 50, 2000, { "${it}ms" }, { cfg.cooldown }) { cfg.cooldown = it }
        a.toggle("화면에 영역·지점 표시", { cfg.guide }) { cfg.guide = it }

        a.gap(8)
        a.addView(rowOf(
            btn("영역 지우기", 12f) {
                cfg.regL = -1; cfg.regT = -1; cfg.regR = -1; cfg.regB = -1; cfg.save(); svc.onRegionChanged(); refresh()
            },
            btn("지점 가운데로", 12f) {
                cfg.hitX = -1f; cfg.hitY = -1f; cfg.save(); refresh()
            },
            btn("값 초기화", 12f) { cfg.resetTuning(); refresh() },
        ))
        a.gap(6)
        a.addView(btn("앱 종료", 12f) { svc.stopSelf() }.apply { setTextColor(warn) })
    }

    // ---------- 동작 ----------

    private fun nudge(d: Int) {
        cfg.offset = (cfg.offset + d).coerceIn(-300, 300)
        cfg.save()
        refresh()
    }

    private fun edit(mode: Int) {
        if (svc.active) svc.setActive(false)
        if (svc.learning) svc.cancelLearn()
        svc.setEdit(if (svc.editMode() == mode) GuideView.NONE else mode)
    }

    /** 작동 시작. 접근성 서비스가 꺼져 있으면 탭을 못 보내니 시작하지 않는다. */
    private fun start(): Boolean {
        if (TapService.instance == null) { svc.say("접근성 서비스를 켜야 탭할 수 있어요"); return false }
        if (learnBusy()) svc.cancelLearn()
        svc.setEdit(GuideView.NONE)
        svc.setActive(true)
        return true
    }

    private fun toggleStart() {
        if (svc.active) {
            svc.setActive(false)
            refresh()
            return
        }
        if (start()) collapse() // 게임을 가리지 않도록 줄인다
    }

    /** 처음 설정(감지 영역·공·볼 거르기용 존)이 끝났는지 */
    private fun ready() = cfg.hasRegion() && (cfg.ballSet || cfg.motion) && !cfg.needsZone()

    /** 지금 해야 할 일 한 줄 (글, 색) */
    private fun nextStep(): Pair<String, Int> = when {
        learnBusy() -> "공을 찾는 중… 공을 날아오게 하세요" to green
        TapService.instance == null -> "접근성 서비스가 꺼져 있어요 (앱 첫 화면 2번)" to warn
        !cfg.hasRegion() -> "① 설정의 '자동 인식'을 누르고 공이 두세 번 날아오게 하세요 (영역을 직접 그려도 돼요)" to warn
        !cfg.ballSet && !cfg.motion -> "② 설정의 '자동 인식'으로 공을 알려 주세요" to warn
        cfg.needsZone() -> "낮은 볼을 거르려면 설정의 '스트라이크 존'으로 흰 네모를 그려 주세요" to warn
        svc.tapFailed -> "탭을 못 보냈어요. 접근성 서비스를 확인하세요" to warn
        svc.fps in 1.0..14.0 -> "인식이 느려요(${svc.fps.toInt()}fps). 감지 영역을 작게 그려 보세요" to warn
        svc.active && svc.unseenStreak >= 3 -> "노랑·초록 원이 안 보여서 공을 계속 거르고 있어요 · 원이 감지 영역 안에 뜨는지 설정 › 자세한 상태에서 보세요" to warn
        svc.active && cfg.practice -> "연습 중 · 탭은 안 해요. 설정 › 자세한 상태에서 판정을 보세요" to green
        svc.active -> "작동 중 · ■ 정지를 누르면 멈춰요" to green
        !cfg.skipBall && !cfg.skipLow -> "볼 거르기가 꺼져 있어요 (설정 › '볼은 안 치기'를 켜세요) · ▶ 시작" to warn
        else -> "준비 완료! ▶ 시작을 누르세요" to green
    }

    fun refresh() {
        if (panelView == null) { status(); return }
        refreshers.forEach { it() }
        val mode = svc.editMode()
        regionBtn.text = if (mode == GuideView.REGION) "취소" else if (cfg.hasRegion()) "감지 영역 ✓" else "감지 영역"
        learnBtn.text = if (learnBusy()) "인식 취소" else "자동 인식"
        learnBtn.background = round(Color.TRANSPARENT, p(10), if (cfg.ballSet) green else line)
        hitBtn.text = if (mode == GuideView.HIT) "취소" else if (cfg.hasHit()) "타격 지점 ✓" else "타격 지점 (지금: 가운데)"
        zoneBtn.text = if (mode == GuideView.ZONE) "취소" else if (cfg.hasZone()) "스트라이크 존 ✓" else "스트라이크 존 (낮은 볼 구분용 · 흰 네모 그리기)"
        pickBtn.text = if (mode == GuideView.COLOR) "취소" else "공 직접 누르기"
        startBtn.text = if (svc.active) "■ 정지" else "▶ 시작"
        startBtn.background = round(if (svc.active) 0xFF3A4A40.toInt() else red, p(12))
        startBtn.setTextColor(Color.WHITE)
        timingTv.text = if (cfg.offset > 0) "+${cfg.offset}" else "${cfg.offset}"
        swatch.background = round(0xFF000000.toInt() or cfg.color, p(13), Color.WHITE)
        // 처음 설정이 남았으면 '설정' 버튼을 눈에 띄게
        val todo = !ready()
        setBtn.text = if (settingsOpen) "설정 ▴" else "설정 ▾"
        setBtn.background = round(Color.TRANSPARENT, p(10), if (todo) warn else line)
        setBtn.setTextColor(if (todo) warn else ink)
        setBox.visibility = if (settingsOpen) View.VISIBLE else View.GONE
        advBox.visibility = if (advancedOpen) View.VISIBLE else View.GONE
        advBtn.text = if (advancedOpen) "고급 설정 ▴" else "고급 설정 ▾"
        learnedTv.text = learnedText()
        status()
    }

    private fun learnedText(): String {
        val n = svc.learnedCount
        return if (n == 0) "배운 도착 크기: 아직 없음 (노란 원이 뜨는 공을 치면 배워요)"
        else "배운 도착 크기: 공 ${n}개 (코스마다 따로 기억)"
    }

    fun status() {
        mini?.let { b ->
            // 줄인 버튼: 시작/정지 + (작동 중이면) 방금 한 판정을 잠깐. 글이 바뀔 때만 다시 칠한다(100ms마다 불린다).
            val busy = learnBusy()
            val t = if (busy) "… 인식 중" else if (svc.active) (if (cfg.practice) "■ 연습중" else "■ 정지") else "▶ 시작"
            var sub = ""
            var amberBg = false
            if (svc.active && !busy) {
                val age = (System.nanoTime() - svc.callNs) / 1e9
                if (svc.callNs != 0L && age < 1.6 && svc.callWord.isNotEmpty()) {
                    sub = svc.callWord
                    amberBg = sub.endsWith("안 침")     // 거른 공은 주황, 친 공은 초록
                } else if (svc.unseenStreak >= 3) {
                    sub = "원 안 보임!"                  // 원이 계속 안 보여서 다 거르고 있다
                    amberBg = true
                }
            }
            val key = "$t|$sub|$amberBg|$busy|${svc.active}"
            if (key != miniKey) {
                miniKey = key
                if (sub.isEmpty()) b.text = t
                else b.text = SpannableString("$t\n$sub").apply {
                    setSpan(RelativeSizeSpan(0.8f), t.length + 1, length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                b.background = when {
                    busy -> round(bg, miniH / 2, line)
                    svc.active -> round(if (amberBg) amber else green, miniH / 2, Color.WHITE)
                    else -> round(red, miniH / 2)
                }
            }
            return
        }
        if (panelView == null) return
        val st = if (svc.active) (if (cfg.practice) "● 연습 중" else "● 작동 중") else "○ 대기"
        val skipping = (cfg.skipBall || cfg.skipLow) && (cfg.hasZone() || cfg.colorCall)
        val takes = if (skipping || svc.takes > 0) " · 거른 볼 ${svc.takes}" else ""
        statusTv.text = if (cfg.practice) "$st · 칠 공 ${svc.hits}$takes" else "$st · 탭 ${svc.taps}$takes"
        if (settingsOpen) {
            val mk = svc.markerNote.let { if (it.isEmpty()) "원: 안 보임" else "원: $it" }
            val info = svc.pitchInfo.let { if (it.isEmpty()) "" else "\n마지막 공: $it" }
            val call = if (skipping && svc.lastCall.isNotEmpty()) "\n판정: ${svc.lastCall}" else ""
            val hist = svc.history.let { if (it.isEmpty()) "" else "\n최근 판정\n$it" }
            detailTv.text = "공 ${if (svc.seen) "보임" else "없음"} · ${svc.fps.toInt()}fps\n$mk$info$call$hist"
            if (advancedOpen) learnedText().let { if (learnedTv.text.toString() != it) learnedTv.text = it }
        }
        val (msg, color) = nextStep()
        if (hintTv.text.toString() != msg) {
            hintTv.text = msg
            hintTv.setTextColor(color)
        }
    }
}
