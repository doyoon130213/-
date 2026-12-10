package app.autohitter

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 탭 예약: at = 탭할 시각(초, nanoTime 기준), x/y = 캡처 프레임 좌표, how = 무엇을 기준으로 잡았는지 */
data class TapPlan(val at: Double, val x: Float, val y: Float, val how: String)

/** 스트라이크 존(게임 화면의 흰 네모). 캡처 프레임 좌표. */
data class Zone(val l: Float, val t: Float, val r: Float, val b: Float)

/** 공이 존을 지나는지 판정. 볼이면 어느 쪽으로 빠졌는지. */
enum class Call(val label: String) {
    STRIKE("스트라이크"), LOW("낮은 볼"), HIGH("높은 볼"), LEFT("왼쪽 볼"), RIGHT("오른쪽 볼"),
    /** 초록 원이 볼이라고 알려 줬지만 어느 쪽으로 빠지는지는 모를 때 */
    BALL("볼");

    companion object {
        /**
         * 도착할 때 공(중심 x, y, 반지름 r)이 존(여유 m만큼 넓힌 네모)에 조금이라도 걸치면 스트라이크.
         * 여러 쪽으로 빠지면 아래 → 위 → 옆 순서로 이름 붙인다(낮은 볼을 따로 거를 수 있게).
         */
        fun judge(x: Double, y: Double, r: Double, z: Zone, m: Double): Call = when {
            y - r > z.b + m -> LOW
            y + r < z.t - m -> HIGH
            x + r < z.l - m -> LEFT
            x - r > z.r + m -> RIGHT
            else -> STRIKE
        }
    }
}

/** 엔진 설정 한 묶음. 길이는 모두 캡처 프레임 픽셀. 시간은 초. */
data class EngineCfg(
    val find: FindParams,
    val sizeMode: Boolean,    // 다가오는 공(크기·노란 원 기준). false면 화면에서 지점에 도착할 때.
    val targetD: Float,       // 노란 원도 못 보고 배운 것도 없을 때 쓰는 '도착할 때 공 지름'
    val hitX: Float, val hitY: Float, val radius: Float,
    val useMarker: Boolean, val tapMarker: Boolean, val curve: Boolean,
    val offset: Double, val cooldown: Double,
    val unit: Float,          // 화면 짧은 변 길이(프레임 px). 거리 기준값을 이것에 비례해 잡는다.
    val zone: Zone? = null,   // 스트라이크 존. 없으면 볼 판정을 하지 않는다.
    val skipBall: Boolean = false,  // 존을 벗어나는 공(볼)은 안 친다
    val skipLow: Boolean = false,   // 존 아래로 빠지는 공(낮은 볼)은 안 친다
    val zoneMargin: Float = 0f,     // 존 여유(px). +면 존을 넓게, −면 좁게 본다.
    val colorCall: Boolean = true,  // 원 색으로 판정한다: 노란 원 = 스트라이크, 초록 원 = 볼
    val unseenBall: Boolean = true, // 원도 존도 못 봤으면 볼로 본다
)

/**
 * 코스(위치)별 '도착할 때 공 크기' 기록.
 * 공이 노란 원 자리를 지나는 순간의 공 크기를 재서 그 자리와 함께 적어 두고(노란 원 크기도 같이),
 * 노란 원 자리를 지나는 순간을 잘 못 잡는 공은 근처 기록으로 도착 크기를 짐작한다.
 * 위치·크기는 화면 짧은 변에 대한 비율이라 해상도가 바뀌어도 그대로 쓴다.
 */
class SizeMap(private val maxN: Int = 40) {
    private val xs = ArrayList<Double>()
    private val ys = ArrayList<Double>()
    private val rs = ArrayList<Double>()   // 도착할 때 공 반지름
    private val gs = ArrayList<Double>()   // 그때 노란 원 반지름(없으면 0)
    @Volatile var dirty = false
    val size @Synchronized get() = rs.size

    @Synchronized fun clear() { xs.clear(); ys.clear(); rs.clear(); gs.clear(); dirty = true }

    @Synchronized fun add(x: Double, y: Double, r: Double, g: Double) {
        xs.add(x); ys.add(y); rs.add(r); gs.add(g)
        while (rs.size > maxN) { xs.removeAt(0); ys.removeAt(0); rs.removeAt(0); gs.removeAt(0) }
        dirty = true
    }

    /** (x, y) 근처 기록의 가중 평균(가까운 기록이 없으면 전체 평균 쪽으로). 기록이 없으면 null. */
    @Synchronized fun at(x: Double, y: Double): Double? {
        if (rs.isEmpty()) return null
        val mean = rs.average()
        var sw = 0.3
        var sr = 0.3 * mean
        for (i in rs.indices) {
            val d2 = (x - xs[i]) * (x - xs[i]) + (y - ys[i]) * (y - ys[i])
            val wt = exp(-d2 / (2 * BW * BW))
            sw += wt
            sr += wt * rs[i]
        }
        return sr / sw
    }

    /** (x, y) 근처에 기록이 얼마나 있는지(0이면 없음) */
    @Synchronized fun near(x: Double, y: Double): Double {
        var sw = 0.0
        for (i in rs.indices) {
            val d2 = (x - xs[i]) * (x - xs[i]) + (y - ys[i]) * (y - ys[i])
            sw += exp(-d2 / (2 * BW * BW))
        }
        return sw
    }

    /** 도착할 때 공 크기 ÷ 노란 원 크기(가운데값). 기록이 없으면 null. */
    @Synchronized fun ratio(): Double? {
        val q = rs.indices.filter { gs[it] > 0 }.map { rs[it] / gs[it] }.sorted()
        if (q.isEmpty()) return null
        return if (q.size % 2 == 1) q[q.size / 2] else (q[q.size / 2 - 1] + q[q.size / 2]) / 2
    }

    @Synchronized fun encode(): String = rs.indices.joinToString(";") {
        String.format(Locale.US, "%.4f,%.4f,%.5f,%.5f", xs[it], ys[it], rs[it], gs[it])
    }

    @Synchronized fun decode(s: String) {
        xs.clear(); ys.clear(); rs.clear(); gs.clear()
        for (p in s.split(';')) {
            val f = p.split(',')
            if (f.size != 4) continue
            val x = f[0].toDoubleOrNull() ?: continue
            val y = f[1].toDoubleOrNull() ?: continue
            val r = f[2].toDoubleOrNull() ?: continue
            val g = f[3].toDoubleOrNull() ?: continue
            if (r <= 0 || r > 0.3) continue
            xs.add(x); ys.add(y); rs.add(r); gs.add(g)
        }
        while (rs.size > maxN) { xs.removeAt(0); ys.removeAt(0); rs.removeAt(0); gs.removeAt(0) }
        dirty = false
    }

    companion object { const val BW = 0.06 }
}

/**
 * 캡처한 프레임을 받아 공을 따라가고, 칠 때가 되면 탭 예약을 돌려준다.
 * 안드로이드와 상관없는 순수 계산이라 컴퓨터에서 실제 게임 화면으로 시험할 수 있다.
 *
 * 공 찾기: 움직이는 하얀 덩어리(공 후보)를 여러 개 동시에 따라가다가 '곧게 다가오며 커지는' 것만 공으로 인정한다.
 * 칠 때: 게임이 투구 전에 보여 주는 노란 원(공이 도착할 자리에 공 크기로 그린 유령 공)을 목표로,
 *   공이 그 자리에 오는 순간(위치)과 그 크기가 되는 순간(크기)을 원근 궤적으로 미리 계산해 합친다.
 *   코스마다 도착 크기가 다르므로 크기를 하나로 정해 두지 않는다.
 */
class Engine {
    val det = Detector()
    val sizes = SizeMap()
    private val tracks = ArrayList<Tracker>()
    private var best: Tracker? = null
    var frameDt = 1 / 30.0; private set
    private var lastTs = 0.0
    private var coolUntil = 0.0

    /**
     * 화면에서 지켜보는 원 하나. 위치·색이 같은 원을 프레임마다 이어 붙인다.
     * 0.2초 넘게 같은 자리·같은 크기로 있어야 인정한다(날아오는 금색 공을 원으로 착각하지 않게).
     * 처음부터 화면에 있던 것(점수판 불빛 같은 붙박이)과 오래(6초 넘게) 안 사라지는 것은 투구 전에 잠깐 뜨는 원이 아니라서 무시한다.
     */
    private class MkTrack(var m: Marker, var first: Double) {
        val born = first            // 이 자리에서 처음 보인 때(모양이 바뀌어 다시 지켜봐도 그대로)
        var x0 = m.x; var y0 = m.y; var r0 = m.r
        var last = first
        var counted = false         // 유효해진 뒤 증거로 센 적이 있다
        fun restart(b: Marker, ts: Double) { m = b; first = ts; x0 = b.x; y0 = b.y; r0 = b.r; last = ts; counted = false }
    }
    private val mkTracks = ArrayList<MkTrack>()
    private var baseTs = -1.0               // 지켜보기 시작한 때. 이때부터 있던 원은 투구 전 원이 아니다.
    private var ghost: Marker? = null       // 진한 원 = 유령 공(자리 + 크기)
    private var ghostTs = -10.0
    private var hint: Marker? = null        // 큰 원 = 자리만
    private var hintTs = -10.0
    // 이번 투구에서 본 원의 색(증거): 유효한 초록·노랑 원을 마지막으로 본 때. 초록이 한 번이라도 보이면 볼이다.
    private var greenTs = -10.0
    private var yellowTs = -10.0

    // 화면 표시·기록용 상태
    @Volatile var seen = false; private set
    @Volatile var lastBall: Ball? = null; private set          // 프레임 좌표
    @Volatile var markerSeen = false; private set
    @Volatile var pitchInfo: String = ""; private set
    @Volatile var lastHow: String = ""; private set
    var rawMarker: Marker? = null; private set                  // 이번 프레임에 찾은 노란 원
    var cands: List<Cand> = emptyList(); private set            // 이번 프레임의 공 후보
    var target: Marker? = null; private set                     // 지금 목표로 삼는 노란 원
    var lastTapTrack = ""; private set                          // 마지막으로 탭한 공의 궤적(문제 찾기용)
    var zone: Zone? = null; private set                         // 지금 쓰는 스트라이크 존(기록용)
    @Volatile var lastCall: String = ""; private set            // 마지막 공 판정('낮은 볼 · 안 침' 등)
    @Volatile var takes = 0; private set                        // 볼이라서 안 친 공 수
    @Volatile var hits = 0; private set                         // 친(연습이면 칠) 공 수
    @Volatile var unseenStreak = 0; private set                 // 원이 안 보여서 연달아 거른 공 수
    @Volatile var callWord: String = ""; private set            // 방금 판정('볼 · 안 침' 등, 화면에 잠깐 보여 준다)
    @Volatile var callNs = 0L; private set                      // 그 판정을 내린 시각(System.nanoTime)
    @Volatile var markerNote: String = ""; private set          // 지금 보이는 원의 색·크기(문제 찾기용)
    @Volatile var history: String = ""; private set             // 최근 판정 기록(최근 것이 위)
    private val hist = ArrayList<String>()
    private var pitchNo = 0
    private fun note(s: String) {
        pitchNo++
        hist.add(0, "$pitchNo. $s")
        while (hist.size > 5) hist.removeAt(hist.size - 1)
        history = hist.joinToString("\n")
    }
    /** 방금 한 판정을 화면에 잠깐 보여 주려고 남긴다('초록 · 안 침'). 원이 안 보여서 거른 공이 연달아 몇 개인지도 센다. */
    private fun decided(tag: String, skipped: Boolean) {
        val act = if (skipped) "안 침" else "침"
        callWord = if (tag.isEmpty()) act else "$tag · $act"
        callNs = System.nanoTime()
        unseenStreak = if (skipped && unseenCall) unseenStreak + 1 else 0
    }
    /** 판정을 무엇으로 했는지 짧게(작은 버튼에 잠깐 보여 줄 말) */
    private fun brief(call: Call?): String = when {
        callBy == "초록 원" -> "초록"
        callBy == "노란 원" -> "노랑"
        unseenCall -> "못 봄"
        call != null -> call.label
        else -> "판정 불가"
    }
    @Volatile var planNote: String = ""; private set            // 아직 칠 때를 못 정한 이유(문제 찾기용)
    var pathNow: FloatArray? = null; private set                // 이번 프레임에 예측한 궤적(x, y 쌍, 기록용)
    var planDbg: String = ""; private set                       // 이번 프레임의 계산 값(문제 찾기용)
    @Volatile var lastDbg: String = ""; private set             // 마지막으로 치거나 거른 공의 계산 값(기록용)

    // 감지 영역 자동 인식: 다가오며 커진 공이 지나간 자리를 공마다 한 줄로 모은다(프레임 좌표).
    // [왼, 위, 오른, 아래, 처음 x, 처음 y, 끝 x, 끝 y]
    val flights = ArrayList<DoubleArray>()
    @Volatile var flightCount = 0; private set
    @Volatile var logFlights = false; private set
    private var fl: DoubleArray? = null     // 지금 날아오는 공
    private var flTs = 0.0
    private var flN = 0
    private var flGrow = 1.0

    fun startFlights() { flights.clear(); flightCount = 0; fl = null; logFlights = true }
    fun stopFlights() { logFlights = false; fl = null }

    fun reset() {
        det.reset()
        fl = null
        tracks.clear()
        best = null
        lastTs = 0.0
        coolUntil = 0.0
        ghostTs = -10.0
        hintTs = -10.0
        greenTs = -10.0
        yellowTs = -10.0
        mkTracks.clear()
        baseTs = -1.0
        unseenStreak = 0
    }

    fun frame(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, now: Double, c: EngineCfg, active: Boolean): TapPlan? {
        if (lastTs > 0) {
            val d = ts - lastTs
            if (d > 0 && d < 0.5) frameDt = frameDt * 0.9 + d * 0.1
        }
        lastTs = ts
        zone = c.zone

        if (c.useMarker) watchMarker(px, stride, rx, ry, rw, rh, ts, c) else { rawMarker = null; markerNote = "" }
        // 진한 원은 공을 던질 때 사라지고 공은 1초 안에 도착하므로 1.5초까지만, 큰 원은 3초까지 쓴다.
        val g = if (c.useMarker && ts - ghostTs < 1.5) ghost else null
        val h = if (c.useMarker && ts - hintTs < 3.0) hint else null
        target = g ?: h
        markerSeen = target != null

        pathNow = null
        planDbg = ""
        planNote = ""
        cands = det.findBalls(px, stride, rx, ry, rw, rh, c.find)
        associate(cands, ts, c)

        // 공으로 볼 만한 궤적 고르기(못 고르면 방금까지 공으로 보던 궤적을 이어 쓴다)
        val refR = g?.r?.toDouble() ?: (c.targetD / 2.0)
        if (best != null && best !in tracks) best = null
        pick(c, refR)?.let { best = it }
        val cur = best
        val fresh = cur != null && cur.lastT() == ts
        seen = fresh
        lastBall = if (fresh) cur!!.last() else null
        if (logFlights) logFlight(if (fresh) cur else null, ts, target, c.unit.toDouble())

        if (cur == null) return null
        val plan = if (c.sizeMode) planApproach(cur, g, h, c) else plan2D(cur, target, c)
        pitchInfo = "공 ${cur.size}번 봄 · 지름 ${(cur.maxR() * 2).toInt()}px" +
            (if (plan != null) " · ${plan.why}" else "") +
            (if (plan != null && plan.bend >= c.unit * 0.02) " · 휨 ${plan.bend.toInt()}px" else "")
        if (!active || plan == null) return null
        if (now < coolUntil) return null
        val at = plan.t - c.offset
        // 다음 프레임을 기다리면 늦을 때 예약한다.
        if (at - now > frameDt * 1.5) return null
        // 칠 때가 지났어도 공이 아직 도착 전이면 바로 친다(안 치는 것보다 낫다).
        if (now > plan.t + 0.03) {
            pitchInfo += " · 너무 늦게 알아채 못 침"
            return null
        }
        if (now > at + 0.005) pitchInfo += " · ${((now - at) * 1000).toInt()}ms 늦게 알아챔"

        // 볼 판정: 칠 때가 된 지금(도착 직전) 공이 어디로 들어올지 보고, 볼이면 치지 않고 흘려보낸다.
        val call = callOf(plan, c)
        if (call != null && ((c.skipBall && call != Call.STRIKE) || (c.skipLow && call == Call.LOW))) {
            takes++
            lastCall = "${call.label} · 안 침 ($callBy)"
            note("${call.label} → 안 침 ($callBy)")
            decided(brief(call), true)
            pitchInfo += " · ${call.label} → 안 침"
            lastHow = plan.why + "·" + call.label
            lastDbg = planDbg
            coolUntil = plan.t + 0.3
            plan.learn?.let { sizes.add(it[0] / c.unit, it[1] / c.unit, it[2] / c.unit, it[3] / c.unit) }
            ghostTs = -10.0
            hintTs = -10.0
            greenTs = -10.0
            yellowTs = -10.0
            tracks.clear()
            best = null
            return null
        }
        if (call != null) {
            lastCall = "${call.label} · 침 ($callBy)"
            pitchInfo += " · ${call.label}"
            note("${call.label} → 침 ($callBy)")
            decided(brief(call), false)
        } else if ((c.zone != null || c.colorCall) && (c.skipBall || c.skipLow)) {
            lastCall = "원도 도착 자리도 몰라 그냥 침"
            note("판정 못 함 → 침")
            decided(brief(null), false)
        } else {
            note(if (c.skipBall || c.skipLow) "원 색도 존도 못 써서 → 침" else "거르기 꺼짐 → 침")
            decided("", false)
        }
        hits++

        val tm = target
        val (hx, hy) = if (tm != null && c.tapMarker) tm.x to tm.y else c.hitX to c.hitY
        // 이 공이 지나갈 때까지는(도착 + 0.3초) 다시 치지 않는다(쉬는 시간을 짧게 해도 같은 공을 두 번 치지 않게).
        coolUntil = max(max(at, now) + c.cooldown, plan.t + 0.3)
        lastTapTrack = cur.toString()
        lastHow = plan.why
        lastDbg = planDbg
        // 공이 노란 원 자리에 오는 순간의 크기를 그 자리의 '도착 크기'로 배운다.
        plan.learn?.let { sizes.add(it[0] / c.unit, it[1] / c.unit, it[2] / c.unit, it[3] / c.unit) }
        // 이 공은 끝. 다음 공은 새 노란 원을 기다린다.
        ghostTs = -10.0
        hintTs = -10.0
        greenTs = -10.0
        yellowTs = -10.0
        tracks.clear()
        best = null
        return TapPlan(max(at, now), hx, hy, plan.why)
    }

    /**
     * 감지 영역 자동 인식용: 다가오며 커지는(공으로 믿는) 궤적이 지나간 자리를 공마다 모은다.
     * 공이 사라지고 0.5초가 지나면 한 개로 끝맺는다. 짧거나 거의 안 움직였거나 별로 안 커진 것은 버린다.
     * 공이 날아오는 동안 보인 노랑·초록 원 자리도 함께 넣는다.
     */
    private fun logFlight(cur: Tracker?, ts: Double, mk: Marker?, unit: Double) {
        val f = fl
        if (cur != null && cur.growth() >= MIN_PLAN_GROWTH) {
            val b = cur.last() ?: return
            val e: DoubleArray
            if (f == null) {
                e = cur.extent() ?: return
                fl = e; flN = cur.size; flGrow = cur.growth()
            } else {
                e = f
                e[0] = min(e[0], (b.x - b.r).toDouble()); e[1] = min(e[1], (b.y - b.r).toDouble())
                e[2] = max(e[2], (b.x + b.r).toDouble()); e[3] = max(e[3], (b.y + b.r).toDouble())
                e[6] = b.x.toDouble(); e[7] = b.y.toDouble()
                flN++; flGrow = max(flGrow, cur.growth())
            }
            flTs = ts
            if (mk != null) {
                e[0] = min(e[0], (mk.x - mk.r).toDouble()); e[1] = min(e[1], (mk.y - mk.r).toDouble())
                e[2] = max(e[2], (mk.x + mk.r).toDouble()); e[3] = max(e[3], (mk.y + mk.r).toDouble())
            }
            return
        }
        if (f != null && ts - flTs > 0.5) {
            if (flN >= 8 && hypot(f[6] - f[4], f[7] - f[5]) > unit * 0.12 && flGrow >= 2.0) {
                flights.add(f)
                flightCount = flights.size
            }
            fl = null
        }
    }

    /**
     * 노랑·초록 원을 모두 찾아 하나씩 따라가며, 투구 전에 잠깐 뜨는 원만 인정한다.
     *  - 0.2초 넘게 같은 자리·같은 크기로 있을 것(움직이는 공은 아니다)
     *  - 지켜보기 시작한 뒤에 새로 떴을 것(처음부터 있던 불빛·표시는 아니다), 6초 넘게 안 사라지지 않을 것
     *  - 진한 원은 공 크기쯤일 것(도착 크기의 0.5~2.5배)
     * 인정한 원은 목표(ghost·hint)로 기억하고, 색은 이번 투구의 증거(greenTs·yellowTs)로 남긴다.
     * 가장 큰 원 하나만 보면 더 큰 엉뚱한 노란 표시에 진짜 원이 가려지므로 모든 원을 각자 따진다.
     */
    private fun watchMarker(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, c: EngineCfg) {
        val blobs = det.findMarkerBlobs(
            px, stride, rx, ry, rw, rh, c.unit * 0.012f, max(rw, rh).toFloat(),
            maxGreen = c.unit * 0.3f, greenToo = c.colorCall, minGreenHint = c.unit * 0.03f,
        )
        rawMarker = blobs.firstOrNull()
        if (baseTs < 0) baseTs = ts

        // 이어 붙이기: 같은 색이고 가까우며 크기가 비슷한 것끼리
        val used = BooleanArray(blobs.size)
        val matched = HashSet<MkTrack>()
        for (t in mkTracks) {
            var bi = -1
            var bd = Double.MAX_VALUE
            for ((i, b) in blobs.withIndex()) {
                if (used[i] || b.green != t.m.green) continue
                val d = hypot((b.x - t.m.x).toDouble(), (b.y - t.m.y).toDouble())
                if (d > max(4f, 0.35f * max(t.m.r, b.r))) continue
                if (b.r < t.m.r * 0.7f || b.r > t.m.r * 1.4f) continue
                if (d < bd) { bd = d; bi = i }
            }
            if (bi < 0) continue
            used[bi] = true
            matched.add(t)
            val b = blobs[bi]
            // 처음 모습에서 조금이라도 움직이거나 커지면(날아오는 공) 원이 아니다: 처음부터 다시 지켜본다
            val steady = hypot((b.x - t.x0).toDouble(), (b.y - t.y0).toDouble()) < max(2f, b.r * 0.06f) &&
                abs(b.r - t.r0) < t.r0 * 0.08f && b.solid == t.m.solid
            if (!steady) { t.restart(b, ts); continue }
            t.m = b
            t.last = ts
        }
        mkTracks.removeAll { it !in matched && ts - it.last > 0.25 }
        for ((i, b) in blobs.withIndex()) if (!used[i] && mkTracks.size < 16) mkTracks.add(MkTrack(b, ts))

        // 인정할 원 고르기
        var bestG: Marker? = null
        var bestH: Marker? = null
        var shown: MkTrack? = null
        var shownOk = false
        for (t in mkTracks) {
            if (t.last != ts) continue
            val b = t.m
            val expect = sizes.at(b.x / c.unit.toDouble(), b.y / c.unit.toDouble())?.times(c.unit) ?: (c.targetD / 2.0)
            val stuck = ts - t.born > STATIC_MARK_S                       // 6초 넘게 안 사라진다: 붙박이
            val fromStart = t.born - baseTs <= 0.12                        // 지켜보기 전부터 있었다
            val ok = !stuck && !fromStart && ts - t.first >= 0.2 &&
                (!b.solid || (b.r >= expect * 0.5 && b.r <= expect * 2.5))
            if (shown == null || (ok && !shownOk) || (ok == shownOk && b.r > shown.m.r)) { shown = t; shownOk = ok }
            if (!ok) continue
            if (!t.counted) {
                t.counted = true
                // 새 원이 떴다: 앞서 보이던 원이 사라진 지 한참(MK_GAP) 지났으면 다른 투구라서 그 색 증거는 버린다.
                // (공을 못 쳐다본 투구의 증거가 남아 다음 공을 잘못 판정하지 않게)
                if (ts - max(greenTs, yellowTs) > MK_GAP) { greenTs = -10.0; yellowTs = -10.0 }
            }
            if (b.green) greenTs = ts else yellowTs = ts
            if (b.solid) { if (bestG == null || b.r > bestG.r) bestG = b }
            else if (bestH == null || b.r > bestH.r) bestH = b
        }
        bestG?.let { ghost = it; ghostTs = ts }
        bestH?.let { hint = it; hintTs = ts }

        markerNote = shown?.let { t ->
            val b = t.m
            val c0 = b.rgb
            "${if (b.green) "초록" else "노랑"}${if (b.solid) "" else "(흐린 큰 원)"} " +
                "(${c0 and 255},${(c0 shr 8) and 255},${(c0 shr 16) and 255}) 지름 ${(b.r * 2).toInt()}px" +
                when {
                    shownOk -> ""
                    ts - t.born > STATIC_MARK_S -> " · 계속 떠 있어서 무시"
                    t.born - baseTs <= 0.12 -> " · 처음부터 있어서 무시"
                    ts - t.first < 0.2 -> " · 확인 중"
                    else -> " · 크기가 안 맞아 무시"
                }
        } ?: ""
    }

    /**
     * t = 도착 시각(초), why = 무엇으로 잡았는지, learn = 배울 값(x, y, 도착할 때 공 반지름, 노란 원 반지름)
     * arr = 공이 도착할 자리와 그때 반지름(x, y, r), where = 그 자리를 무엇으로 알았는지(볼 판정용)
     * bend = 얼마나 휘는지(px)
     */
    private class Plan(
        val t: Double, val why: String, val learn: DoubleArray? = null,
        val arr: DoubleArray? = null, val where: String = "",
        val bend: Double = 0.0,
    )

    /**
     * 볼 판정. 거르지 않으면 null.
     *  - 원 색으로 판정(기본): 이번 투구에서 초록 원이 한 번이라도 보였으면 볼, 노란 원만 보였으면 스트라이크.
     *    (초록 원이 오면 존이 있을 때 어느 쪽으로 빠지는지도 본다: 낮은 볼만 거를 때 필요)
     *  - 원이 하나도 안 보였으면: '볼은 안 치기'를 켠 경우 볼로 본다(노란 원은 잘 보이니 안 보이는 공은 초록일 가능성이 크다).
     *  - 색 판정을 껐거나 원을 안 쓰면: 존이 있고 공이 어디로 올지 알 때 존과 비교한다.
     * 무엇으로 판정했는지는 callBy에 남긴다.
     */
    private fun callOf(plan: Plan, c: EngineCfg): Call? {
        callBy = ""
        unseenCall = false
        if (!c.skipBall && !c.skipLow) return null
        val a = plan.arr
        val z = c.zone
        if (c.colorCall && c.useMarker) {
            val green = lastTs - greenTs <= MK_MEMORY
            val yellow = lastTs - yellowTs <= MK_MEMORY
            if (green) {
                callBy = "초록 원"
                if (z != null && a != null) {
                    val j = Call.judge(a[0], a[1], a[2], z, c.zoneMargin.toDouble())
                    if (j != Call.STRIKE) return j
                }
                return Call.BALL
            }
            if (yellow) { callBy = "노란 원"; return Call.STRIKE }
            if (c.unseenBall && c.skipBall) { callBy = "원을 못 봄"; unseenCall = true; return Call.BALL }
        }
        if (z != null && a != null) {
            callBy = plan.where
            return Call.judge(a[0], a[1], a[2], z, c.zoneMargin.toDouble())
        }
        return null
    }
    private var unseenCall = false
    private var callBy = ""

    /**
     * 다가오는 공이 '도착'하는 시각.
     *  - 위치: 원근 궤적이 노란 원 중심을 지나는 순간(크기와 상관없어서 코스마다 크기가 달라도 맞다)
     *  - 크기: 공이 도착 크기가 되는 순간. 도착 크기는 이 자리에서 배운 크기 → 노란 원 × 배운 비율 → 노란 원 × 1.25 → 기본값 순.
     *    (노란 원은 도착할 때 공보다 작게 그려진다: 사진에서 노란 원 45px, 도착 직전 공 54px)
     * 둘 다 있으면 각자 얼마나 믿을 만한지(화면 속 빠르기, 커지는 빠르기)로 가중 평균한다.
     *  - 휘는 공(1.9): 궤적을 곧게·일정하게 휨·점점 더 휨 곡선으로 계산한다(CurveFitter). 가장 그럴듯한 곡선이
     *    노란 원을 비껴가도 다른 곡선이 노란 원을 지나면 그 곡선으로 노란 원에 오는 순간을 잡는다.
     *  - 변화구: 어느 곡선으로 이어 봐도 노란 원과 어긋나면(아직 덜 꺾임) 위치는 버리고 크기(깊이)로만 잡는다.
     *    공이 옆·아래로 꺾여도 다가오는 깊이는 그대로라서 크기로는 제때 잡힌다.
     */
    private fun planApproach(cur: Tracker, g: Marker?, h: Marker?, c: EngineCfg): Plan? {
        if (!approaching(cur, g?.r?.toDouble() ?: (c.targetD / 2.0))) return no("다가오는 공 아님")
        // 처음 본 뒤로 1.6배 넘게 커진 것만 믿는다. 진짜 공은 투수 손(아주 작을 때)부터 보이므로
        // 도착 0.15초 전에도 이미 2배쯤 커져 있다. 제자리에서 조금 커지는 투수 몸 등은 여기서 걸러진다.
        if (cur.growth() < MIN_PLAN_GROWTH) return no("덜 커짐")
        // 지금도 계속 커지는 중이어야 한다(커지다 멈춘 것은 공이 아니다).
        if (cur.recentGrowthRatio() < 0.4) return no("커지다 멈춤")
        // 휘는 공 계산: 크기로 깊이(다가오는 빠르기)를 재고, 화면 위치를 곧게·일정하게 휨·점점 더 휨 곡선으로 맞춰 본다.
        val cf = cur.curveFit(if (c.curve) 3 else 1) ?: return cur.predictSize(c.targetD.toDouble())?.let { t ->
            val pos = g ?: h
            Plan(t, "크기(기본)", arr = pos?.let { doubleArrayOf(it.x.toDouble(), it.y.toDouble(), if (it.solid) it.r.toDouble() else c.targetD / 2.0) }, where = "노란 원")
        }
        val p = cf.p
        // 궤적이 매끄러워야 한다(이리저리 튀는 잡티 거르기). 휘는 공은 휜 궤적에 대고 잰다.
        if (cf.rms > max(2.5, 0.25 * cur.last()!!.r)) return no("궤적 들쭉날쭉")
        val end = p.sEnd(1.0)
        val pos = g ?: h
        val u = c.unit.toDouble()

        // 어디에 도착할지: 노란 원이 있으면 그 자리, 없으면 지금 궤적으로 짐작한 도착 자리
        val ax: Double
        val ay: Double
        if (pos != null) {
            ax = pos.x.toDouble(); ay = pos.y.toDouble()
        } else {
            val lx = cur.last()!!.x / u
            val ly = cur.last()!!.y / u
            val guessS = p.sAtRadius((sizes.at(lx, ly) ?: (c.targetD / 2.0 / u)) * u)?.takeIf { it in -0.25..end }
            ax = guessS?.let { p.x(it) } ?: cur.last()!!.x.toDouble()
            ay = guessS?.let { p.y(it) } ?: cur.last()!!.y.toDouble()
        }

        // 도착 크기
        val rRef: Double
        val relSig: Double
        val sizeWhy: String
        val learned = sizes.at(ax / u, ay / u)
        val k = sizes.ratio()
        when {
            learned != null && sizes.near(ax / u, ay / u) > 0.5 -> { rRef = learned * u; relSig = 0.06; sizeWhy = "배운크기" }
            g != null && k != null -> { rRef = g.r * k.coerceIn(0.7, 1.8); relSig = 0.08; sizeWhy = "노란원크기" }
            g != null -> { rRef = g.r * GHOST_TO_BALL; relSig = 0.15; sizeWhy = "노란원크기" }
            learned != null -> { rRef = learned * u; relSig = 0.12; sizeWhy = "배운크기" }
            else -> { rRef = c.targetD / 2.0; relSig = 0.2; sizeWhy = "기본크기" }
        }
        // 깊이로 잡은 도착 순간: 공이 도착 크기가 되는 때.
        val sSize = p.sAtRadius(rRef)?.takeIf { it > -0.25 && it < end }
        // 그 시각의 오차: 도착 크기를 잘못 알았을 때 + 크기 재기가 흔들릴 때
        fun sdSize(at: Double) = hypot(relSig / max(p.growth(at), 0.5), cf.sdDepth(at))

        // 노란 원 자리에 오는 순간(화면에서 실제로 그쪽으로 움직이는 공일 때만). 휘는 공은 휜 궤적으로 따라간다.
        // 고른 궤적이 노란 원을 비껴가면 다른 차수로 본 궤적 중 노란 원을 지나는 것을 쓴다.
        // 노란 원은 공이 도착할 자리라서 그 자리를 지나는 곡선이 맞는 곡선이다
        // (이제 막 꺾이기 시작한 공은 아직 덜 휘어 보여서 곧은 궤적이 더 그럴듯해 보이지만, 그 궤적은 노란 원을 비껴간다).
        var sPos: Double? = null
        var posD = Double.MAX_VALUE
        var pa = cf.all[0] // 믿는 궤적(노란 원을 지나는 궤적이 있으면 그것)
        // 궤적이 노란 원과 어긋나는지(아직 덜 꺾인 변화구일 때 그렇다)
        var bends = false
        if (pos != null) {
            val gate = max(if (pos.solid) pos.r * 1.5f else pos.r * 0.6f, c.unit * 0.04f).toDouble()
            for ((i, a) in cf.all.withIndex()) {
                // 다른 차수의 궤적도 본 위치에는 반듯하게 맞아야 한다
                if (i > 0 && a.rms > max(2.5, 0.25 * cur.last()!!.r)) continue
                val q = a.p
                val (s, d) = q.closest(pos.x.toDouble(), pos.y.toDouble(), -0.25, end)
                // 그 순간 공 크기도 도착 크기쯤이어야 한다(멀리 내다본 궤적이 엉뚱하게 지나가는 것 막기)
                val rAt = q.r(s)
                val sizeOk = rAt > rRef * 0.6 && rAt < rRef * 1.8
                val moving = q.speed(s) >= c.unit * 0.3
                if (d <= gate && s < end - 0.002 && moving && sizeOk) { sPos = s; posD = d; pa = a; break }
                if (i == 0 && moving) bends = true
            }
            if (sPos != null) bends = false
        }
        val q = pa.p
        val alt = pa !== cf.all[0]
        val posSig = if (pos?.solid == true) max(2.0, 0.08 * pos.r) else max(3.0, 0.25 * (pos?.r ?: 0f))
        // 늦게 꺾이는 공은 지금 궤적을 이어 봐도 노란 원을 지나지 않거나(아직 안 꺾임) 엉뚱한 때 지난다.
        // 위치로 잡은 때가 깊이로 잡은 때와 너무 다르면 위치는 버리고 깊이로만 잡는다.
        // (깊이는 공이 옆·아래로 꺾여도 그대로라서 꺾이는 공도 깊이로는 맞게 잡힌다)
        if (sPos != null && sSize != null) {
            val sdP = posSig / max(q.speed(sPos), 1.0)
            if (abs(sPos - sSize) > 3 * hypot(sdP, sdSize(sSize)) + 0.015) { sPos = null; bends = true }
        }
        // 깊이로 잡은 도착 순간에 (믿는 궤적을 이은) 공이 노란 원에서 한참 벗어나 있어도 꺾이는 공이다
        if (g != null && sSize != null && hypot(q.x(sSize) - g.x, q.y(sSize) - g.y) > max(g.r * 1.2, c.unit * 0.02)) bends = true

        val s = when {
            sPos != null && sSize != null -> {
                val vp = (posSig / max(q.speed(sPos), 1.0)).let { it * it }
                val vs = sdSize(sSize).let { it * it }
                (sPos / vp + sSize / vs) / (1 / vp + 1 / vs)
            }
            sPos != null -> sPos
            sSize != null -> sSize
            else -> return no("도착 순간 못 셈")
        }
        pathNow = path(cur, q, s)
        planDbg = String.format(
            Locale.US, "%d차%s 벗어남%.1fpx · 위치 %s · 크기 %s(±%.0fms) · 도착 %.0fms 뒤 · 반지름 %.1f/%.1f · 노란원과 %.0fpx",
            pa.deg, if (alt) "(노란원)" else "", pa.rms,
            sPos?.let { String.format(Locale.US, "%.0fms", it * 1000) } ?: "-",
            sSize?.let { String.format(Locale.US, "%.0fms", it * 1000) } ?: "-", sdSize(s) * 1000,
            s * 1000, cur.last()!!.r, rRef, if (g != null) hypot(q.x(s) - g.x, q.y(s) - g.y) else -1.0,
        )
        // 위치로는 못 잡고 깊이로만 잡을 때: 공이 아직 점처럼 작으면 크기 재기가 들쭉날쭉해 예측이 크게 빗나간다
        // (투수 몸 앞에서는 공이 흐려 작게 재진다). 조금 더 커질 때까지 기다린다.
        //  - 꺾이는 공(궤적이 노란 원과 어긋남): 직구보다 느리게 오므로 도착 크기의 30%까지 기다려도 늦지 않다.
        //  - 노란 원이 있는데 위치로 못 잡은 공(화면 정면으로 오는 공): 25%
        //  - 노란 원이 없을 때: 20%
        val minFrac = when {
            bends -> MIN_PLAN_FRAC_BEND
            g != null -> MIN_PLAN_FRAC_GHOST
            else -> MIN_PLAN_FRAC
        }
        if (sPos == null && cur.last()!!.r < rRef * minFrac) return no("공이 아직 작음")
        // 노란 원(진한 원)이 있으면 공이 대략 그쪽으로 와야 한다. 꺾이는 공은 마지막에 들어오므로 넉넉하게 본다.
        if (g != null && hypot(q.x(s) - g.x, q.y(s) - g.y) > max(g.r * 6.0, c.unit * 0.15)) return no("노란 원과 먼 쪽")
        val curveWhy = if (pa.deg >= 2) "·휨${pa.deg}차" else ""
        val why = when {
            sPos != null && sSize != null -> "위치+$sizeWhy$curveWhy"
            sPos != null -> "위치$curveWhy"
            bends -> "$sizeWhy·변화구$curveWhy"
            else -> "$sizeWhy$curveWhy"
        }
        // 노란 원 자리를 지나는 순간이 또렷하면(궤적이 노란 원 한가운데를 지나고, 화면에서 빨리 움직이고, 반듯하면)
        // 그때 공 크기를 배운다. 늦게 꺾이는 공(3차, 고른 궤적이 비껴가 다른 차수로 맞춘 공)이나 궤적이 비껴가는 공에서는 배우지 않는다.
        var learn: DoubleArray? = null
        if (g != null && sPos != null && !alt && pa.deg <= 2 && posD <= g.r * 0.5 && q.speed(sPos) >= c.unit * 0.4 && cur.sizeFitErr() < 0.08) {
            val rArr = q.r(sPos)
            if (rArr > g.r * 0.6 && rArr < g.r * 2.5) learn = doubleArrayOf(g.x.toDouble(), g.y.toDouble(), rArr, g.r.toDouble())
        }
        // 공이 들어올 자리(볼 판정용): 노란 원이 있으면 그 자리(꺾이는 공도 노란 원으로 들어온다),
        // 없으면 휜 궤적을 이어 본 도착 순간의 자리. 그럴듯한 다른 차수의 궤적과 도착 자리가 다르면 그만큼 공을 크게 봐서
        // (확실히 빠질 때만 볼) 애매한 공을 거르지 않는다. 확실히 휘는 공은 곧은 궤적이 그럴듯하지 않아 크게 보지 않는다.
        // 공 크기는 화면에 보이는 진한 노란 원 크기로 본다(노란 원이 흰 네모에 걸치면 스트라이크).
        val arr: DoubleArray
        val where: String
        if (pos != null) {
            arr = doubleArrayOf(pos.x.toDouble(), pos.y.toDouble(), if (pos.solid) pos.r.toDouble() else rRef)
            where = "노란 원"
        } else {
            arr = doubleArrayOf(p.x(s), p.y(s), max(p.r(s), 1.0) + cf.spread(s))
            where = if (cf.deg >= 2) "휜 궤적" else "궤적"
        }
        return Plan(p.t0 + s, why, learn, arr, where, bend(cur, q, s))
    }

    /** 처음 본 때부터 도착할 때까지 예측한 궤적(기록 사진에 그린다) */
    private fun path(cur: Tracker, p: Persp, s: Double): FloatArray {
        val a = cur.firstT() - p.t0
        val n = 16
        val out = FloatArray(n * 2)
        for (i in 0 until n) {
            val t = a + (s - a) * i / (n - 1)
            out[i * 2] = p.x(t).toFloat()
            out[i * 2 + 1] = p.y(t).toFloat()
        }
        return out
    }

    /** 얼마나 휘는지(px): 처음 본 자리와 도착 자리를 이은 직선에서 궤적이 가장 멀리 벗어난 거리 */
    private fun bend(cur: Tracker, p: Persp, s: Double): Double {
        val a = cur.firstT() - p.t0
        val x0 = p.x(a); val y0 = p.y(a)
        val x1 = p.x(s); val y1 = p.y(s)
        val len = hypot(x1 - x0, y1 - y0)
        if (len < 1) return 0.0
        var m = 0.0
        for (i in 1 until 15) {
            val t = a + (s - a) * i / 15
            val d = abs((p.x(t) - x0) * (y1 - y0) - (p.y(t) - y0) * (x1 - x0)) / len
            if (d > m) m = d
        }
        return m
    }

    private fun no(why: String): Plan? { planNote = why; return null }

    /** 화면에서 지점에 도착하는 공(다가오지 않는 게임용) */
    private fun plan2D(cur: Tracker, mk: Marker?, c: EngineCfg): Plan? {
        if (cur.speed() < c.unit * 0.25) return null
        val t = if (mk != null) {
            cur.predictHitPersp(mk.x.toDouble(), mk.y.toDouble(), max(mk.r * 1.5f, c.unit * 0.04f).toDouble(), c.curve)
        } else {
            cur.predictHitPersp(c.hitX.toDouble(), c.hitY.toDouble(), c.radius.toDouble(), c.curve)
        } ?: return null
        // 이 방식은 공이 지점(노란 원)에 오는 순간을 잡으므로 도착 자리는 그 지점이다(노란 원이 있을 때만 판정).
        val arr = mk?.let { doubleArrayOf(it.x.toDouble(), it.y.toDouble(), (if (it.solid) it.r else c.unit * 0.02f).toDouble()) }
        return Plan(t, "지점", arr = arr, where = "노란 원")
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
            // 공이 날아오는 동안 전부(0.4초 넘게) 기억한다: 길게 볼수록 일찍 쳐야 할 때도 예측이 정확하다.
            val tr = Tracker(keep = 24, maxGap = 0.2)
            tr.add(ts, cd.ball)
            tracks.add(tr)
        }
    }

    /**
     * 곧게 다가오는 공인지. 투수 몸이나 배경이 바뀌며 생기는 잔상은 크기가 들쭉날쭉하거나 천천히 변하므로 걸러진다.
     *  - 5번 이상 따라갔다
     *  - 충분히 커졌다(도착 크기의 20% 이상): 아주 작은 점은 크기 오차가 커서 믿지 않는다
     *  - 빠르게 커진다(1/r 직선 기울기): 날아오는 공은 1초에 몇 배씩 커진다
     *  - 넓이도 함께 커진다
     *  - 1/r 직선에 잘 맞는다
     */
    private fun approaching(t: Tracker, refR: Double): Boolean {
        if (t.size < 5) return false
        if (t.maxR() < refR * 0.2) return false
        if (t.approach() < 2.0) return false
        val g = t.growth()
        if (g < 1.3) return false
        // 공은 가로세로가 함께 커져 넓이가 지름의 제곱 이상으로 는다(한쪽으로만 넓어지는 몸통 등은 제외)
        val ag = t.areaGrowth()
        if (ag > 0 && ag < Math.pow(g, 1.6)) return false
        return t.sizeFitErr() < 0.12
    }

    private fun pick(c: EngineCfg, refR: Double): Tracker? {
        var bestT: Tracker? = null
        var bestS = Double.NEGATIVE_INFINITY
        for (t in tracks) {
            if (t.size < 3) continue
            val s = if (c.sizeMode) {
                if (!approaching(t, refR)) continue
                t.size - t.sizeFitErr() * 20
            } else {
                if (t.speed() < c.unit * 0.25) continue
                t.size.toDouble()
            }
            if (s > bestS) { bestS = s; bestT = t }
        }
        return bestT
    }

    companion object {
        /** 배운 것이 없을 때: 도착할 때 공 크기 ÷ 노란 원 크기 (사진에서 잰 값: 도착 직전 54px ÷ 노란 원 45px, 도착은 조금 더 커서) */
        const val GHOST_TO_BALL = 1.25
        /** 탭을 계획하려면 처음 본 뒤로 이만큼 커져 있어야 한다 */
        const val MIN_PLAN_GROWTH = 1.6
        /** 크기로만 탭을 계획하려면 공이 도착 크기의 이만큼은 되어야 한다(변화구는 BEND) */
        const val MIN_PLAN_FRAC = 0.2
        const val MIN_PLAN_FRAC_GHOST = 0.25
        const val MIN_PLAN_FRAC_BEND = 0.3
        /** 원이 이만큼(초) 넘게 안 사라지면 투구 전 표시가 아니라 화면에 붙박인 것이다 */
        const val STATIC_MARK_S = 6.0
        /** 원 색 증거를 기억하는 시간(초): 던지기 전에 본 원의 색으로 도착 직전에 판정한다 */
        const val MK_MEMORY = 3.0
        /** 원이 사라지고 이만큼(초) 지난 뒤에 새 원이 뜨면 다음 투구다(한 투구의 원들은 서로 겹치거나 이어서 뜬다) */
        const val MK_GAP = 0.8
    }
}
