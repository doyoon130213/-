package app.autohitter

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max

/** 탭 예약: at = 탭할 시각(초, nanoTime 기준), x/y = 캡처 프레임 좌표 */
data class TapPlan(val at: Double, val x: Float, val y: Float)

/** 엔진 설정 한 묶음. 길이는 모두 캡처 프레임 픽셀. 시간은 초. */
data class EngineCfg(
    val find: FindParams,
    val sizeMode: Boolean,    // 공이 targetD만큼 커지는 순간 = 도착(다가오는 공)
    val targetD: Float,
    val hitX: Float, val hitY: Float, val radius: Float,
    val useMarker: Boolean, val tapMarker: Boolean, val curve: Boolean,
    val offset: Double, val cooldown: Double,
    val unit: Float,          // 화면 짧은 변 길이(프레임 px). 거리 기준값을 이것에 비례해 잡는다.
)

/**
 * 캡처한 프레임을 받아 공을 따라가고, 칠 때가 되면 탭 예약을 돌려준다.
 * 안드로이드와 상관없는 순수 계산이라 컴퓨터에서 실제 게임 화면으로 시험할 수 있다.
 *
 * 움직이는 하얀 덩어리(공 후보)를 여러 개 동시에 따라간다. 투수 유니폼처럼 하얀 것이 같이 움직여도
 * '곧게 다가오며 일정하게 커지는' 것만 공으로 인정한다.
 */
class Engine {
    val det = Detector()
    private val tracks = ArrayList<Tracker>()
    private var marker: Ball? = null
    private var markerTs = -10.0
    var frameDt = 1 / 30.0; private set
    private var lastTs = 0.0
    private var coolUntil = 0.0

    // 화면 표시용 상태
    @Volatile var seen = false; private set
    @Volatile var lastBall: Ball? = null; private set          // 프레임 좌표
    @Volatile var markerSeen = false; private set
    @Volatile var pitchInfo: String = ""; private set           // 마지막 공을 얼마나 봤는지
    private var best: Tracker? = null
    var lastTapTrack = ""; private set   // 마지막으로 탭한 공의 궤적(문제 찾기용)

    fun reset() {
        det.reset()
        tracks.clear()
        best = null
        lastTs = 0.0
        coolUntil = 0.0
        markerTs = -10.0
    }

    fun frame(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, now: Double, c: EngineCfg, active: Boolean): TapPlan? {
        if (lastTs > 0) {
            val d = ts - lastTs
            if (d > 0 && d < 0.5) frameDt = frameDt * 0.9 + d * 0.1
        }
        lastTs = ts

        // 노란 원: 공이 들어올 자리. 보이면 위치를 기억해 둔다(공이 날아오는 동안 사라져도 쓴다).
        if (c.useMarker) {
            val mk = det.findMarker(px, stride, rx, ry, rw, rh, c.unit * 0.012f, max(rw, rh).toFloat())
            if (mk != null) { marker = mk; markerTs = ts }
        }
        val mk = if (c.useMarker && ts - markerTs < 4.0) marker else null
        markerSeen = mk != null

        val cands = det.findBalls(px, stride, rx, ry, rw, rh, c.find)
        associate(cands, ts, c)

        // 공으로 볼 만한 궤적 고르기(못 고르면 방금까지 공으로 보던 궤적을 이어 쓴다)
        if (best != null && best !in tracks) best = null
        pick(c)?.let { best = it }
        val cur = best
        val fresh = cur != null && cur.lastT() == ts
        seen = fresh
        lastBall = if (fresh) cur!!.last() else null
        if (cur != null) pitchInfo = "공 ${cur.size}번 봄 · 지름 ${(cur.maxR() * 2).toInt()}px"

        if (!active || cur == null) return null
        if (now < coolUntil) return null
        val (hx, hy) = if (mk != null && c.tapMarker) mk.x to mk.y else c.hitX to c.hitY
        val t = when {
            c.sizeMode -> if (approaching(cur, c)) cur.predictSize(c.targetD.toDouble()) else null
            mk != null -> cur.predictHitPersp(mk.x.toDouble(), mk.y.toDouble(), max(mk.r * 1.5f, c.unit * 0.04f).toDouble(), c.curve)
            else -> cur.predictHitPersp(hx.toDouble(), hy.toDouble(), c.radius.toDouble(), c.curve)
        } ?: return null
        val at = t - c.offset
        // 다음 프레임을 기다리면 늦을 때 예약한다. 이미 80ms 넘게 지났으면 포기.
        if (at - now > frameDt * 1.5 || now - at > 0.08) return null
        coolUntil = max(at, now) + c.cooldown
        lastTapTrack = cur.toString()
        markerTs = -10.0 // 이 공은 끝. 다음 공은 새 노란 원을 기다린다.
        tracks.clear()
        best = null
        return TapPlan(max(at, now), hx, hy)
    }

    /** 후보를 기존 궤적에 이어 붙이고, 남은 후보로 새 궤적을 만든다. */
    private fun associate(cands: List<Cand>, ts: Double, c: EngineCfg) {
        tracks.removeAll { it.size == 0 || ts - it.lastT() > 0.2 }
        val used = BooleanArray(cands.size)
        data class Pair3(val tr: Tracker, val ci: Int, val cost: Double)
        val pairs = ArrayList<Pair3>()
        for (tr in tracks) {
            val e = tr.expect(ts) ?: continue
            val gate = max(3.0 * e.r + 12, c.unit * 0.05)
            for ((i, cd) in cands.withIndex()) {
                val d = hypot((cd.ball.x - e.x).toDouble(), (cd.ball.y - e.y).toDouble())
                if (d > gate) continue
                val ratio = cd.ball.r / max(e.r, 0.5f)
                if (ratio < 0.55f || ratio > 1.8f) continue
                pairs.add(Pair3(tr, i, d / gate + abs(ln(ratio.toDouble()))))
            }
        }
        pairs.sortBy { it.cost }
        val done = HashSet<Tracker>()
        for (p in pairs) {
            if (used[p.ci] || p.tr in done) continue
            used[p.ci] = true
            done.add(p.tr)
            p.tr.add(ts, cands[p.ci].ball)
        }
        for ((i, cd) in cands.withIndex()) {
            if (used[i]) continue
            if (tracks.size >= 10) {
                // 가장 오래 못 본 궤적을 버린다(지금 공으로 보는 궤적은 남긴다)
                val old = tracks.filter { it !== best }.minByOrNull { it.lastT() } ?: break
                tracks.remove(old)
            }
            val tr = Tracker(keep = 10, maxGap = 0.2)
            tr.add(ts, cd.ball)
            tracks.add(tr)
        }
    }

    /**
     * 곧게 다가오는 공인지. 투수 몸이나 배경이 바뀌며 생기는 잔상은 크기가 들쭉날쭉하거나 천천히 변하므로 걸러진다.
     *  - 충분히 커졌다(도착 크기의 30% 이상): 아주 작은 점은 크기 오차가 커서 믿지 않는다
     *  - 빠르게 커진다(1/r 직선 기울기): 날아오는 공은 1초에 몇 배씩 커진다
     *  - 넓이도 함께 커진다
     *  - 1/r 직선에 잘 맞는다
     */
    private fun approaching(t: Tracker, c: EngineCfg): Boolean {
        if (t.size < 4) return false
        if (t.maxR() * 2 < c.targetD * 0.3) return false
        if (t.approach() < 2.0) return false
        val g = t.growth()
        if (g < 1.3) return false
        // 공은 가로세로가 함께 커져 넓이가 지름의 제곱 이상으로 는다(한쪽으로만 넓어지는 몸통 등은 제외)
        val ag = t.areaGrowth()
        if (ag > 0 && ag < Math.pow(g, 1.6)) return false
        return t.sizeFitErr() < 0.12
    }

    private fun pick(c: EngineCfg): Tracker? {
        var bestT: Tracker? = null
        var bestS = Double.NEGATIVE_INFINITY
        for (t in tracks) {
            if (t.size < 3) continue
            val s = if (c.sizeMode) {
                if (!approaching(t, c)) continue
                t.size - t.sizeFitErr() * 20
            } else {
                if (t.speed() < c.unit * 0.25) continue
                t.size.toDouble()
            }
            if (s > bestS) { bestS = s; bestT = t }
        }
        return bestT
    }
}
