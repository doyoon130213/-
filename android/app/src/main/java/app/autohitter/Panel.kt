package app.autohitter

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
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

/**
 * 화면 옆에 떠 있는 작은 설정 창.
 * 자주 쓰는 것만 위에 두고 나머지는 '고급 설정'에 접어 둔다. 접으면 동그란 버튼이 된다.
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
    private val bubSize get() = p(50)

    private var panelView: View? = null
    private var panelLp: WindowManager.LayoutParams? = null
    private var bubble: TextView? = null
    private var advancedOpen = false
    private val refreshers = mutableListOf<() -> Unit>()

    private lateinit var statusTv: TextView
    private lateinit var hintTv: TextView
    private lateinit var startBtn: TextView
    private lateinit var hitBtn: TextView
    private lateinit var learnBtn: TextView
    private lateinit var regionBtn: TextView
    private lateinit var autoZoneBtn: TextView
    private lateinit var pickBtn: TextView
    private lateinit var timingTv: TextView
    private lateinit var swatch: View
    private lateinit var advBox: LinearLayout
    private lateinit var advBtn: TextView
    private lateinit var learnedTv: TextView

    /** 설정 창 열기 */
    fun show() {
        hide()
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
        bubble?.let { try { wm.removeView(it) } catch (_: Exception) {} }
        panelView = null
        panelLp = null
        bubble = null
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

    /** 끌어서 옮기기. 살짝 누르면 onTap. */
    @SuppressLint("ClickableViewAccessibility")
    private fun draggable(handle: View, target: () -> View?, lpOf: () -> WindowManager.LayoutParams?, w: () -> Int, h: () -> Int, onTap: () -> Unit, onDrop: (WindowManager.LayoutParams) -> Unit) {
        var dx = 0f; var dy = 0f; var sx = 0; var sy = 0; var moved = false
        handle.setOnTouchListener { _, e ->
            val lp = lpOf() ?: return@setOnTouchListener false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { dx = e.rawX; dy = e.rawY; sx = lp.x; sy = lp.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    if (abs(e.rawX - dx) > p(8) || abs(e.rawY - dy) > p(8)) moved = true
                    if (moved) {
                        lp.x = (sx + e.rawX - dx).toInt(); lp.y = (sy + e.rawY - dy).toInt()
                        clamp(lp, w(), h())
                        target()?.let { try { wm.updateViewLayout(it, lp) } catch (_: Exception) {} }
                    }
                }
                MotionEvent.ACTION_UP -> if (moved) onDrop(lp) else onTap()
            }
            true
        }
    }

    /** 동그란 버튼으로 접기 */
    private fun collapse() {
        hide()
        val b = TextView(ctx).apply {
            gravity = Gravity.CENTER
            textSize = 20f
            setTextColor(Color.WHITE)
        }
        val lp = lp(bubSize, bubSize)
        lp.x = if (cfg.bubX >= 0) cfg.bubX else svc.screenW - bubSize - p(6)
        lp.y = if (cfg.bubY >= 0) cfg.bubY else (svc.screenH * 0.3f).toInt()
        clamp(lp, bubSize, bubSize)
        draggable(b, { bubble }, { lp }, { bubSize }, { bubSize },
            onTap = {
                // 작동 중이면 멈추고 설정 창을 연다.
                if (svc.active) svc.setActive(false)
                if (svc.learning || svc.editMode() == GuideView.LEARN) svc.cancelLearn()
                show()
            },
            onDrop = { l ->
                // 가까운 옆 가장자리에 붙인다.
                l.x = if (l.x + bubSize / 2 < svc.screenW / 2) p(6) else svc.screenW - bubSize - p(6)
                try { wm.updateViewLayout(b, l) } catch (_: Exception) {}
                cfg.bubX = l.x; cfg.bubY = l.y; cfg.save()
            })
        wm.addView(b, lp)
        bubble = b
        status()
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

        // 머리줄: 끌어서 창 옮기기 + 접기
        val title = text("⠿ 공 타격기", 15f, ink, true).apply {
            minHeight = p(36); gravity = Gravity.CENTER_VERTICAL
        }
        val fold = btn("접기", 12f) { collapse() }
        col.addView(LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(fold, LinearLayout.LayoutParams(p(52), p(32)))
        })
        draggable(title, { panelView }, { panelLp }, { panelW }, { panelView?.height ?: p(200) },
            onTap = {}, onDrop = { l -> cfg.panelX = l.x; cfg.panelY = l.y; cfg.save() })

        statusTv = text("", 12f, mut)
        col.addView(statusTv)
        hintTv = text("", 12f, warn, true).apply {
            // 자동 탭이 꺼져 있다는 안내를 누르면 켜는 화면을 연다.
            setOnClickListener { if (TapService.instance == null) svc.openA11ySettings() }
        }
        col.addView(hintTv)
        col.gap(6)

        startBtn = btn("▶ 시작", 17f) { toggleStart() }.apply { minHeight = p(46) }
        col.addView(startBtn)
        col.gap(6)

        hitBtn = btn("타격 지점") { edit(GuideView.HIT) }
        learnBtn = btn("공 자동 인식") {
            if (svc.learning || svc.editMode() == GuideView.LEARN) {
                svc.cancelLearn(); refresh()
            } else {
                svc.startLearn()
                collapse() // 게임을 할 수 있게 접는다
            }
        }
        col.addView(rowOf(hitBtn, learnBtn))
        col.gap(6)
        regionBtn = btn("감지 영역", 12f) { edit(GuideView.REGION) }
        col.addView(regionBtn)
        // 직접 그린 영역을 쓰는 중이면 흰 네모 자동으로 돌아가는 버튼
        autoZoneBtn = btn("흰 네모(스트라이크 존)로 자동", 12f) { svc.rescanZone(); refresh() }
        col.addView(autoZoneBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = p(6) })

        // 타이밍: 가장 자주 만지는 값이라 밖에 둔다.
        col.label("타이밍  (늦게 치면 +, 빨리 치면 −)")
        timingTv = text("", 15f, green, true).apply { gravity = Gravity.CENTER }
        col.addView(rowOf(
            btn("−10", 13f) { nudge(-10) }, btn("−1", 13f) { nudge(-1) },
            timingTv,
            btn("+1", 13f) { nudge(1) }, btn("+10", 13f) { nudge(10) },
        ))
        col.gap(4)
        // 볼 거르기: 게임이 볼일 때 공 올 자리를 초록 원으로 띄운다. 그 공은 치지 않고 보낸다.
        col.toggle("볼 거르기 (초록 원·네모 밖이면 안 침)", { cfg.takeBalls }) { cfg.takeBalls = it }
        col.gap(4)
        col.addView(btn("📷 최근 공 3개 기록 저장", 12f) { svc.saveRecord() })
        col.toggle("못 친 공 자동 기록 (켤 때마다 ${CaptureService.AUTO_SAVE_MAX}장까지)", { cfg.autoRecord }) { cfg.autoRecord = it }

        col.gap(8)
        advBtn = btn("고급 설정 ▾", 12f) {
            advancedOpen = !advancedOpen
            refresh()
        }
        col.addView(advBtn)
        advBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        buildAdvanced(advBox)
        col.addView(advBox)

        return MaxScroll(ctx) { (svc.screenH * 0.8f).toInt() }.apply {
            background = round(bg, p(16), line)
            addView(col)
        }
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
        a.addView(btn("배운 것 지우기 (도착 크기·구속별 보정)", 12f) { svc.clearLearned(); refresh() })
        // 1.11~1.13의 새 기준. 시뮬레이션에서는 투수 다리를 공으로 보고 일찍 치는 것을 막았지만, 실제 게임에서 공을 아예 못 치게 해서 기본은 끔.
        a.toggle("투수 다리 거르기 (시험용 · 켜고 안 치면 끄세요)", { svc.newRulesOn }) { svc.setNewRules(it) }

        a.label("언제 탭할까")
        a.seg(listOf("공이 커지면", "지점에 도착"), { if (cfg.sizeMode) 0 else 1 }) { cfg.sizeMode = it == 0 }
        a.seek("도착할 때 공 지름 (0=자동)", 0, 800, {
            if (it == 0) "자동(${(minOf(svc.screenW, svc.screenH) * Cfg.AUTO_TARGET).toInt()}px)" else "${it}px"
        }, { cfg.target }) { cfg.target = it }
        a.seek("타격 지점 범위 (지점에 도착)", 5, 800, { "${it}px" }, { cfg.radius }) { cfg.radius = it }
        a.toggle("휘는 공 궤적 예측", { cfg.curve }) { cfg.curve = it }

        a.label("탭")
        a.seek("누르는 시간", 1, 200, { "${it}ms" }, { cfg.hold }) { cfg.hold = it }
        a.seek("탭 후 쉬는 시간", 50, 2000, { "${it}ms" }, { cfg.cooldown }) { cfg.cooldown = it }
        a.toggle("화면에 영역·지점 표시", { cfg.guide }) { cfg.guide = it }

        a.gap(8)
        a.addView(rowOf(
            btn("영역 지우기", 12f) {
                // 직접 그린 영역을 지우고 흰 네모를 다시 찾는다
                cfg.regL = -1; cfg.regT = -1; cfg.regR = -1; cfg.regB = -1; svc.rescanZone(); refresh()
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

    private fun toggleStart() {
        if (svc.active) {
            svc.setActive(false)
            refresh()
            return
        }
        when {
            TapService.instance == null -> {
                // 앱을 지우고 다시 깔면 접근성 서비스가 꺼진다. 켜는 화면을 바로 열어 준다.
                svc.say(CaptureService.A11Y_OFF_MSG, 6000)
                svc.openA11ySettings()
                return
            }
        }
        if (svc.learning) svc.cancelLearn()
        svc.setEdit(GuideView.NONE)
        svc.setActive(true)
        collapse() // 게임을 가리지 않도록 접는다
    }

    /** 지금 해야 할 일 한 줄 (글, 색) */
    private fun nextStep(): Pair<String, Int> = when {
        svc.learning || svc.editMode() == GuideView.LEARN -> "공을 찾는 중… 공을 날아오게 하세요" to green
        TapService.instance == null -> "⚠ 자동 탭(접근성 서비스)이 꺼져 있어요 · 여기를 눌러 켜세요 (앱을 다시 깔면 꺼져요)" to warn
        svc.scanningZone() && !cfg.hasRegion() -> "① 타격 화면을 띄워 주세요 · 흰 네모(스트라이크 존)를 찾아 감지 영역으로 정해요" to warn
        !cfg.autoZone && !cfg.hasRegion() -> "① '감지 영역'으로 투수 손부터 공이 도착하는 곳까지 그려요" to warn
        !cfg.ballSet && !cfg.motion -> "② '공 자동 인식'으로 공을 알려 주세요" to warn
        svc.tapFailed -> "탭을 못 보냈어요. 접근성 서비스를 확인하세요" to warn
        svc.fps in 1.0..14.0 -> "인식이 느려요(${svc.fps.toInt()}fps). 감지 영역을 작게 그려 보세요" to warn
        svc.active -> "작동 중 · 동그란 버튼을 누르면 멈춰요" to green
        svc.scanningZone() -> "준비 완료! ▶ 시작 (흰 네모 찾는 중 · 그동안 그려 둔 영역을 써요)" to green
        else -> "준비 완료! ▶ 시작을 누르세요" to green
    }

    fun refresh() {
        if (panelView == null) { status(); return }
        refreshers.forEach { it() }
        val mode = svc.editMode()
        hitBtn.text = if (mode == GuideView.HIT) "취소" else if (cfg.hasHit()) "타격 지점 ✓" else "타격 지점\n(지금: 가운데)"
        learnBtn.text = if (svc.learning || mode == GuideView.LEARN) "인식 취소" else "공 자동 인식"
        regionBtn.text = when {
            mode == GuideView.REGION -> "취소"
            svc.zone() != null -> "감지 영역: 흰 네모 자동 ✓\n(누르면 직접 그리기)"
            cfg.autoZone -> "감지 영역: 흰 네모 찾는 중…\n(누르면 직접 그리기)"
            cfg.hasRegion() -> "감지 영역 ✓ (다시 그리기)"
            else -> "감지 영역"
        }
        autoZoneBtn.visibility = if (cfg.autoZone) View.GONE else View.VISIBLE
        pickBtn.text = if (mode == GuideView.COLOR) "취소" else "공 직접 누르기"
        learnBtn.background = round(Color.TRANSPARENT, p(10), if (cfg.ballSet) green else line)
        startBtn.text = if (svc.active) "■ 정지" else "▶ 시작"
        startBtn.background = round(if (svc.active) 0xFF3A4A40.toInt() else red, p(12))
        startBtn.setTextColor(Color.WHITE)
        timingTv.text = if (cfg.offset > 0) "+${cfg.offset}" else "${cfg.offset}"
        swatch.background = round(0xFF000000.toInt() or cfg.color, p(13), Color.WHITE)
        advBox.visibility = if (advancedOpen) View.VISIBLE else View.GONE
        advBtn.text = if (advancedOpen) "고급 설정 ▴" else "고급 설정 ▾"
        learnedTv.text = learnedText()
        status()
    }

    private fun learnedText(): String {
        val n = svc.learnedCount
        val size = if (n == 0) "배운 도착 크기: 아직 없음 (노란 원이 뜨는 공을 치면 배워요)"
        else "배운 도착 크기: 공 ${n}개 (코스마다 따로 기억)"
        return "$size\n구속별 보정: ${svc.speedLearned}" + (if (svc.newRulesOn) "\n투수 다리 거르기: ${svc.rulesInfo}" else "")
    }

    fun status() {
        bubble?.let { b ->
            val busy = svc.learning || svc.editMode() == GuideView.LEARN
            val a11yOff = TapService.instance == null
            // 작동 중에는 지금까지 보낸 탭 수를 같이 보여 준다(접어 둔 채로도 탭을 하는지 알 수 있게).
            // 자동 탭(접근성 서비스)이 꺼져 있으면 빨간 '!'로 바꾼다.
            val t = when {
                a11yOff -> "!"
                svc.active -> "■\n${svc.taps}"
                busy -> "…"
                else -> "⚙"
            }
            if (b.text.toString() != t) {
                b.text = t
                b.textSize = if (svc.active && !a11yOff) 13f else 20f
            }
            b.background = when {
                a11yOff -> round(red, p(25), Color.WHITE)
                svc.active -> round(green, p(25), Color.WHITE)
                else -> round(bg, p(25), line)
            }
            return
        }
        if (panelView == null) return
        val st = if (svc.active) "● 작동 중" else "○ 대기"
        val mk = if (cfg.useMarker && svc.markerSeen) (if (svc.markerGreen) " · 초록원(볼)" else " · 노란원 ✓") else ""
        val zn = if (!cfg.autoZone) "" else if (svc.zone() != null) " · 네모 ✓" else " · 네모 찾는 중"
        val info = svc.pitchInfo.let { if (it.isEmpty()) "" else "\n마지막 공: $it" } +
            svc.speedInfo.let { if (it.isEmpty()) "" else "\n$it" }
        val cancelled = if (svc.tapsCancelled > 0) "(취소 ${svc.tapsCancelled})" else ""
        statusTv.text = "$st · 공 ${if (svc.seen) "보임" else "없음"}$mk$zn · 탭 ${svc.taps}$cancelled · ${svc.fps.toInt()}fps$info"
        if (advancedOpen) learnedText().let { if (learnedTv.text.toString() != it) learnedTv.text = it }
        val (msg, color) = nextStep()
        if (hintTv.text.toString() != msg) {
            hintTv.text = msg
            hintTv.setTextColor(color)
        }
    }
}
