package app.autohitter

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** 탭 예약: at = 탭할 시각(초, nanoTime 기준), x/y = 캡처 프레임 좌표, how = 무엇을 기준으로 잡았는지 */
data class TapPlan(val at: Double, val x: Float, val y: Float, val how: String)

/**
 * 1.11~1.12에서 넣은 '공이 아니라고 거르는 기준'(1.10까지는 없던 것). 시뮬레이션으로만 맞춘 기준이라 실제 게임에서
 * 진짜 공을 막을 수 있어서, 엔진의 안전장치가 그런 기준을 끈다([Engine.rulesOffMask]).
 * 1.12·1.13이 실제 게임에서 공을 아예 못 쳐서 1.14부터 앱에서는 기본으로 모두 끈다(고급 설정에서 켤 수 있다, [Cfg.rulesOff]).
 * 엔진 자체의 기본값은 켬이다(시험에서 이 기준과 안전장치를 계속 확인하려고).
 *  - ORIGIN: 공이 배운 투수 손 자리에서 나오지 않았다
 *  - KEEP: 커지는 빠르기가 금방 줄었다(손 자리로 따질 수 없을 때만)
 *  - FAST: 던지고 나서 너무 빨리 도착 크기를 넘게 커진다(던진 때를 알 때만)
 */
enum class NewRule(val label: String) {
    ORIGIN("나온 자리"), KEEP("커지는 빠르기"), FAST("너무 빨리 커짐");

    val bit get() = 1 shl ordinal

    companion object {
        /** 모든 새 기준(rulesOffMask로 쓰면 '모두 끔') */
        val ALL: Int = values().fold(0) { m, r -> m or r.bit }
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
    val takeBalls: Boolean = false, // 볼 거르기: 초록 원(볼)이 뜨거나 흰 네모(스트라이크 존) 밖으로 가는 공은 치지 않는다
    val zone: Zone? = null,         // 스트라이크 존(게임의 흰 네모). 있으면 볼 판정에 쓴다.
    val markArea: IntArray? = null, // 노란/초록 원을 찾을 곳(x, y, 폭, 높이). 볼의 원은 네모 밖에 뜨므로 감지 영역보다 넓게. 없으면 감지 영역.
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

    /**
     * (x, y) 근처 기록의 가중 평균(가까운 기록이 없으면 전체 평균 쪽으로). 기록이 없으면 null.
     * prior(기본 크기)를 주면 전체 평균을 기록이 적을수록 prior 쪽으로 당긴다:
     * 도착 크기는 자리마다 달라서, 기록 한두 개가 먼 자리(예: 아래쪽 큰 공) 것이면 다른 자리에는 안 맞는다.
     */
    @Synchronized fun at(x: Double, y: Double, prior: Double? = null): Double? {
        if (rs.isEmpty()) return null
        val mean = if (prior != null) (rs.sum() + PRIOR_N * prior) / (rs.size + PRIOR_N) else rs.average()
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

    companion object {
        const val BW = 0.06
        /** 기본 크기를 기록 몇 개만큼으로 칠지 */
        const val PRIOR_N = 3.0
    }
}

/**
 * 구속별 타이밍 보정.
 * 공마다 '던진 뒤 도착까지 걸린 시간(비행 시간, 짧을수록 빠른 공)'과 '탭할 때 예측한 도착 시각 - 실제 도착 시각'을 모아
 * 비행 시간에 대한 직선으로 맞춘다. 공은 날아오며 조금씩 느려져서(공기 저항) 탭할 때(도착 0.15초 전쯤)의 빠르기로
 * 이어 본 예측은 실제보다 조금 이르다. 그 차이가 구속마다 달라서(느린 공일수록 남은 시간이 길어 더 이르다) 이것으로 맞춘다.
 * 전체 평균(사용자가 맞춘 타이밍)은 건드리지 않고 빠른 공과 느린 공 사이의 차이만, 그 차이가 잡음보다 뚜렷할 때만 보정한다.
 */
class SpeedMap(private val maxN: Int = 40) {
    private val fs = ArrayList<Double>()   // 비행 시간(초)
    private val es = ArrayList<Double>()   // 예측한 도착 시각 - 실제 도착 시각(초)
    @Volatile var dirty = false
    val size @Synchronized get() = fs.size

    @Synchronized fun clear() { fs.clear(); es.clear(); dirty = true }

    @Synchronized fun add(f: Double, e: Double) {
        fs.add(f); es.add(e)
        while (fs.size > maxN) { fs.removeAt(0); es.removeAt(0) }
        dirty = true
    }

    /** 비행 시간이 f초인 공은 예측한 도착 시각에서 이만큼(초) 뺀다(+면 일찍 친다). 아직 모르면 0. */
    @Synchronized fun corr(f: Double): Double {
        val m = model() ?: return 0.0
        return (m[1] * (f - m[0])).coerceIn(-MAX_CORR, MAX_CORR)
    }

    /** [평균 비행 시간, 기울기(초/초)]. 공이 모자라거나 구속이 다 비슷하면 null. */
    @Synchronized fun model(): DoubleArray? {
        val n = fs.size
        if (n < MIN_N) return null
        var keep = BooleanArray(n) { true }
        var out: DoubleArray? = null
        for (pass in 0..1) {
            var k = 0; var sf = 0.0; var se = 0.0
            for (i in 0 until n) if (keep[i]) { k++; sf += fs[i]; se += es[i] }
            if (k < MIN_N) return null
            val mf = sf / k; val me = se / k
            var sxx = 0.0; var sxy = 0.0
            for (i in 0 until n) if (keep[i]) { val d = fs[i] - mf; sxx += d * d; sxy += d * (es[i] - me) }
            // 구속이 거의 같은 공만 있으면 기울기를 알 수 없다
            if (sxx / k < MIN_SPREAD * MIN_SPREAD) return null
            val b = sxy / sxx
            // 기울기가 잡음보다 뚜렷할 때만 믿는다: t = 기울기 ÷ 표준오차. t가 2 이하면 0, 클수록 그대로 쓴다
            // (공이 적거나 들쭉날쭉하면 구속 차이가 없는 것과 구분이 안 되므로 보정하지 않는다).
            var ss = 0.0
            for (i in 0 until n) if (keep[i]) { val r = es[i] - me - b * (fs[i] - mf); ss += r * r }
            val se2 = max(ss / (k - 2), NOISE_FLOOR * NOISE_FLOOR) / sxx
            val w = max(0.0, 1 - T_MIN * T_MIN * se2 / (b * b + 1e-12))
            out = doubleArrayOf(mf, (b * w).coerceIn(-MAX_SLOPE, MAX_SLOPE))
            if (pass == 0) {
                // 크게 벗어난 기록(잘못 잰 것)은 빼고 다시 맞춘다
                val res = DoubleArray(n) { abs(es[it] - me - b * (fs[it] - mf)) }
                val sorted = (0 until n).filter { keep[it] }.map { res[it] }.sorted()
                val lim = max(3 * 1.4826 * sorted[sorted.size / 2], 0.012)
                keep = BooleanArray(n) { res[it] <= lim }
            }
        }
        return out
    }

    /** 사람이 읽는 요약: 빠른 공·느린 공을 얼마나 일찍(+)/늦게(-) 치게 보정하는지 */
    @Synchronized fun describe(): String {
        val m = model() ?: return if (fs.isEmpty()) "아직 없음" else "공 ${fs.size}개 (더 모으는 중)"
        if (abs(corr(m[0] - 0.06)) < 0.0005 && abs(corr(m[0] + 0.06)) < 0.0005) return "공 ${fs.size}개 · 구속에 따른 차이 없음(보정 안 함)"
        fun ms(v: Double) = (v * 1000).let { if (it >= 0) "+%.0f".format(Locale.US, it) else "%.0f".format(Locale.US, it) }
        return "공 ${fs.size}개 · 빠른 공(${kmh(m[0] - 0.06)}km/h) ${ms(corr(m[0] - 0.06))}ms · 느린 공(${kmh(m[0] + 0.06)}km/h) ${ms(corr(m[0] + 0.06))}ms"
    }

    @Synchronized fun encode(): String = fs.indices.joinToString(";") {
        String.format(Locale.US, "%.4f,%.4f", fs[it], es[it])
    }

    @Synchronized fun decode(s: String) {
        fs.clear(); es.clear()
        for (p in s.split(';')) {
            val f = p.split(',')
            if (f.size != 2) continue
            val fl = f[0].toDoubleOrNull() ?: continue
            val e = f[1].toDoubleOrNull() ?: continue
            if (fl !in FLIGHT_MIN..FLIGHT_MAX || abs(e) > 0.1) continue
            fs.add(fl); es.add(e)
        }
        while (fs.size > maxN) { fs.removeAt(0); es.removeAt(0) }
        dirty = false
    }

    companion object {
        const val MIN_N = 8
        const val MIN_SPREAD = 0.025
        /** 기울기를 믿기 시작하는 t 값(기울기 ÷ 표준오차) */
        const val T_MIN = 2.0
        /** 도착 시각을 재는 정확도의 하한(초): 이보다 고르게 맞아도 이만큼은 흔들린다고 본다 */
        const val NOISE_FLOOR = 0.003
        const val MAX_SLOPE = 0.3
        const val MAX_CORR = 0.025
        /** 던진 뒤 도착까지 걸리는 시간으로 그럴듯한 범위(초) */
        const val FLIGHT_MIN = 0.25
        const val FLIGHT_MAX = 1.2
        /**
         * 비행 시간(초) → 구속(km/h). 투수 손에서 홈 플레이트까지 약 16.2m를 공기 저항으로 조금씩 느려지며 날아온다고 보고
         * 처음 빠르기(전광판 구속)로 바꾼다: 16.2m ÷ 0.955(평균/처음) × 3.6 ≈ 61.
         */
        const val KMH_K = 61.0
        fun kmh(flight: Double): Int = (KMH_K / flight).toInt()
    }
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
    private var coolPending = false     // 쉬는 시간이 아직 안 끝났다(끝날 때 지난 공의 흔적을 치운다)

    // 노란 원: 0.2초 넘게 같은 자리·같은 크기로 있어야 인정한다(날아오는 금색 공을 노란 원으로 착각하지 않게).
    private var mkCand: Marker? = null      // 지켜보기 시작한 원(처음 모습)
    private var mkCandTs = 0.0
    private var ghost: Marker? = null       // 진한 원 = 유령 공(자리 + 크기)
    private var ghostTs = -10.0
    private var hint: Marker? = null        // 큰 원 = 자리만
    private var hintTs = -10.0
    private var mkSame = false              // 이번 프레임의 원이 지켜보던 원과 같은지
    private var markerOnTs = -10.0          // 표시 원이 마지막으로 화면에 떠 있던 시각(공을 던지기 전)
    private var circleTs = -100.0           // 원(노랑/초록)이 뜬 공을 마지막으로 치거나 거른 시각
    // 늘 같은 자리에 있는 노랑/초록 무늬(전광판의 B·S 글자 등)는 표시 원이 아니다.
    // 표시 원이 떠 있는 시간(MARKER_MAX_SHOW)보다 오래 그대로 있거나, 표시 원이 뜨기 전부터 사라진 뒤까지 그대로 있으면
    // 배경(pinned)으로 보고 빼고 찾는다.
    private class Spot(var m: Marker, val first: Double, var last: Double) {
        var pinned = false
        fun age() = last - first
        fun isStatic() = pinned || age() >= MARKER_MAX_SHOW
    }
    private val spots = ArrayList<Spot>()
    private val staticMk = ArrayList<Marker>()

    // 구속: 진한 원(유령 공)이 사라진 순간 = 공을 던진 순간. 그때부터 도착까지 걸린 시간으로 구속을 잰다.
    val speeds = SpeedMap()
    private var releaseTs = -10.0
    // 공이 나오는 자리(투수 손): 친 공 가운데 도착까지 따라가 확인한 공이 처음 보인 자리를 모은다(앱을 켤 때마다 새로 배운다).
    private val relXs = ArrayList<Double>()
    private val relYs = ArrayList<Double>()
    private var originBlocked = false   // 이번 공에서 '나온 자리가 맞지 않아' 공이 아니라고 본 궤적이 있었다
    private var originStrikes = 0       // 그러고도 못 친 공이 이어진 수(손 자리가 바뀌었을 수 있다)
    private var tappedSinceRelease = false
    private var unitNow = 1000.0        // 화면 짧은 변(px): 이번 프레임 설정값
    // 탭한 뒤에도 그 공을 도착할 때까지 따라가 실제 도착 시각을 잰다(구속별 예측 오차를 배우려고).
    private var follow: Tracker? = null
    private var followRef = 0.0             // 그 공의 도착 크기(반지름)
    private var followRaw = 0.0             // 탭할 때 예측한 도착 시각(구속 보정 전)
    private var followRel = -10.0           // 그 공을 던진 시각
    private var followUntil = 0.0

    // 새 기준 안전장치([NewRule]). 1.10 기준으로는 공이라 지금 쳤을 궤적(이하 '막힌 궤적')을 새 기준이 막았는데,
    // 그 공을 끝내 못 쳤거나 그 궤적을 나중에 늦게 쳤으면 막은 기준 탓으로 센다. 최근 공 몇 개 안에서([STRIKE_SPAN])
    // VALVE_STRIKES번 세어지면 그 기준을 끈다.
    // (1.12는 실제 게임에서 아예 안 치게 됐는데, 시뮬레이션에서는 공이 손에서 나올 때 몇 장 동안 실제보다 작게 보이면
    //  '커지는 빠르기' 기준이 진짜 공을 끝까지 막았다. 그런 기준이 계속 공을 못 치게 하지 않으려는 것)
    private val ruleStrikes = IntArray(NewRule.values().size)
    private val ruleStrikeAt = IntArray(NewRule.values().size) { -1000 }   // 마지막으로 센 때(judged 번호)
    private val ruleOff = BooleanArray(NewRule.values().size)
    private var judged = 0                  // 결과가 난 공 수: 친 공, 볼로 거른 공, 새 기준에 막혀 못 친 공
    private var shadow: Tracker? = null     // 이번 프레임의 막힌 궤적 가운데 가장 공다운 것
    private var pendMask = 0                // 1.10이라면 쳤을 때 막고 있던 기준들(결과를 기다리는 중)
    private var pendTrack: Tracker? = null
    private var pendAt = 0.0                // 1.10이라면 탭했을 시각
    private var pendUntil = 0.0             // 이때까지 아무 공도 못 치면 못 친 것으로 센다
    private var pendQuiet = 0.0             // 이때까지는 새로 세지 않는다(공 하나에 한 번)
    /** 안전장치가 새 기준을 껐다(앱이 저장하고 알린다). 앱이 읽고 false로 돌린다. */
    @Volatile var rulesChanged = false
    @Volatile var notice: String = ""; private set
    /** 막힌 궤적의 이번 프레임 자리(기록용, 없으면 null) */
    @Volatile var blockedBall: Ball? = null; private set

    var speedCorrection = true                                  // 구속별 보정을 쓸지(시험용으로 끌 수 있게)
    var zonePathTol = ZONE_PATH_TOL                             // 원 없이 궤적으로 볼을 가를 때 여유(네모 폭에 대한 비율, 시험용으로 바꿀 수 있게)
    var aimEarlySig = AIM_EARLY_SIG                             // 볼 판정용 자리를 얼마나 이르게 잡을지(시험용으로 바꿀 수 있게)
    @Volatile var speedInfo: String = ""; private set          // 마지막 공의 구속(화면 표시용)
    @Volatile var lastFlight = 0.0; private set                 // 마지막 공이 던진 뒤 도착까지 걸린 시간(초, 0 = 모름)
    @Volatile var skipTs = -10.0; private set                   // 마지막으로 볼이라 치지 않고 보낸 프레임 시각(기록용)

    // 화면 표시·기록용 상태
    @Volatile var seen = false; private set
    @Volatile var lastBall: Ball? = null; private set          // 프레임 좌표
    @Volatile var markerSeen = false; private set
    @Volatile var markerGreen = false; private set             // 지금 목표가 초록 원(볼)인지
    @Volatile var pitchInfo: String = ""; private set
    @Volatile var lastHow: String = ""; private set
    var rawMarker: Marker? = null; private set                  // 이번 프레임에 찾은 노란 원
    var cands: List<Cand> = emptyList(); private set            // 이번 프레임의 공 후보
    var target: Marker? = null; private set                     // 지금 목표로 삼는 노란 원
    var lastTapTrack = ""; private set                          // 마지막으로 탭한 공의 궤적(문제 찾기용)
    var aimX = Float.NaN; private set                           // 마지막으로 치거나 거른 공이 도착할 거라고 본 자리
    var aimY = Float.NaN; private set

    fun reset() {
        det.reset()
        tracks.clear()
        best = null
        lastTs = 0.0
        coolUntil = 0.0
        coolPending = false
        ghostTs = -10.0
        hintTs = -10.0
        mkCand = null
        mkSame = false
        markerOnTs = -10.0
        circleTs = -100.0
        skipTs = -10.0
        spots.clear()
        staticMk.clear()
        releaseTs = -10.0
        follow = null
        shadow = null
        pendMask = 0
        pendTrack = null
        blockedBall = null
    }

    /** 꺼진 새 기준(NewRule.bit 묶음). 앱 설정에 저장했다가 켤 때 돌려준다. */
    var rulesOffMask: Int
        @Synchronized get() = NewRule.values().filter { ruleOff[it.ordinal] }.sumOf { it.bit }
        @Synchronized set(v) { for (r in NewRule.values()) ruleOff[r.ordinal] = (v and r.bit) != 0 }

    /** 새 기준을 모두 다시 켜고 센 것을 지운다. */
    @Synchronized fun clearRules() {
        ruleOff.fill(false)
        resetStrikes()
    }

    /** 안전장치가 센 것만 지운다(켬·끔은 그대로). */
    @Synchronized fun resetStrikes() {
        ruleStrikes.fill(0)
        ruleStrikeAt.fill(-1000)
        pendMask = 0
        pendTrack = null
    }

    fun ruleIsOff(r: NewRule) = ruleOff[r.ordinal]

    /** 사람이 읽는 상태: 기준마다 켬/꺼짐과 진짜 공을 막은 것으로 센 수(꺼진 기준은 끌 때까지 센 수, 켠 기준은 최근 것만) */
    @Synchronized fun rulesInfo(): String = NewRule.values().joinToString(" · ") {
        val i = it.ordinal
        val n = if (ruleOff[i] || judged - ruleStrikeAt[i] <= STRIKE_SPAN) ruleStrikes[i] else 0
        "${it.label} ${if (ruleOff[i]) "꺼짐" else "켬"}" + (if (n > 0) "($n)" else "")
    }

    fun frame(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, now: Double, c: EngineCfg, active: Boolean): TapPlan? {
        if (lastTs > 0) {
            val d = ts - lastTs
            if (d > 0 && d < 0.5) frameDt = frameDt * 0.9 + d * 0.1
        }
        lastTs = ts
        unitNow = c.unit.toDouble()
        settlePending(now)
        blockedBall = null

        if (c.useMarker) watchMarker(px, stride, rx, ry, rw, rh, ts, c) else rawMarker = null
        // 진한 원은 공을 던질 때 사라지고 공은 1초 안에 도착하므로 1.5초까지만, 큰 원은 3초까지 쓴다.
        val g = if (c.useMarker && ts - ghostTs < 1.5) ghost else null
        val h = if (c.useMarker && ts - hintTs < 3.0) hint else null
        target = g ?: h
        markerSeen = target != null
        markerGreen = target?.green == true

        // 후보를 넉넉히 받는다: 공을 던질 때 투수 몸이 움직여 생기는 하얀 조각들에 밀려 공이 빠지지 않게.
        cands = det.findBalls(px, stride, rx, ry, rw, rh, c.find, MAX_CANDS)
        associate(followBall(cands, ts, c), ts, c)
        // 쉬는 시간(친 공이 지나갈 때까지) 동안 생긴 궤적은 지난 공의 흔적(공 뒤의 배경 변화 등)이다.
        // 쉬는 시간이 끝날 때 지금 안 보이는 궤적은 버린다(오래된 궤적으로 엉뚱하게 치지 않게).
        if (coolPending && now >= coolUntil) {
            coolPending = false
            tracks.removeAll { ts - it.lastT() > frameDt * 1.5 }
        }

        // 공으로 볼 만한 궤적 고르기(못 고르면 방금까지 공으로 보던 궤적을 이어 쓴다)
        val refR = g?.r?.toDouble() ?: (c.targetD / 2.0)
        if (best != null && best !in tracks) best = null
        pick(c, refR)?.let { best = it }
        val cur = best
        val fresh = cur != null && cur.lastT() == ts
        seen = fresh
        lastBall = if (fresh) cur!!.last() else null
        // 표시 원(노란/초록 원)이 떠 있는 동안은 공을 던지기 전이다. 단, 날아오는 금색 공이 원으로 잡힌 것은 빼고.
        val raw = rawMarker
        if (raw != null && mkSame && ts - mkCandTs < MARKER_MAX_SHOW) {
            val b = lastBall
            val isBall = b != null && hypot(raw.x - b.x, raw.y - b.y) < max(raw.r, b.r) * 0.5 && raw.r / max(b.r, 0.5f) in 0.6f..1.6f
            if (!isBall) markerOnTs = ts
        }

        val plan = when {
            cur == null -> null
            c.sizeMode -> planApproach(cur, g, h, c)
            else -> plan2D(cur, target, c)
        }
        if (cur != null) pitchInfo = "공 ${cur.size}번 봄 · 지름 ${(cur.maxR() * 2).toInt()}px" +
            (if (plan != null) " · ${plan.why}" else "")
        if (cur == null || plan == null) {
            // 칠 공이 없다: 1.10 기준으로는 공인데 새 기준이 막은 궤적이 있으면 까닭을 남기고 안전장치가 지켜본다.
            checkShadow(g, h, c, ts, now, active)
            return null
        }
        if (!active) return null
        if (now < coolUntil) return null
        val at = plan.t - c.offset
        // 다음 프레임을 기다리면 늦을 때 예약한다.
        if (at - now > frameDt * 1.5) return null
        // 노란 원이 아직 떠 있으면 공을 던지기 전이다(원이 투수 몸에 겹쳐 뜰 때 움직이는 몸을 공으로 착각하기 쉽다).
        if (c.useMarker && ts - markerOnTs < MARKER_HOLD) {
            pitchInfo += " · 던지기 전이라 안 침"
            return null
        }
        aimX = plan.ax.toFloat()
        aimY = plan.ay.toFloat()
        // 볼 거르기: 초록 원(볼)이 뜨거나, 공이 올 자리가 흰 네모(스트라이크 존)에서 확실히 벗어나면 치지 않고 그냥 보낸다.
        if ((g ?: h) != null) circleTs = ts
        val ballWhy = ballReason(plan, g ?: h, c, ts)
        if (ballWhy != null) {
            pitchInfo += " · ${ballWhy}이라 안 침"
            coolUntil = max(max(at, now) + c.cooldown, plan.t + 0.3)
            coolPending = true
            lastTapTrack = cur.toString()
            lastHow = "볼 거름·$ballWhy"
            tappedSinceRelease = true
            skipTs = ts
            resolvePending(cur, null)
            startFollow(cur, plan)
            ghostTs = -10.0
            hintTs = -10.0
            tracks.clear()
            best = null
            return null
        }
        // 칠 때가 지났어도 공이 아직 도착 전이면 바로 친다(안 치는 것보다 낫다).
        if (now > plan.t + 0.03) {
            pitchInfo += " · 너무 늦게 알아채 못 침"
            return null
        }
        if (now > at + 0.005) pitchInfo += " · ${((now - at) * 1000).toInt()}ms 늦게 알아챔"

        val tm = target
        val (hx, hy) = if (tm != null && c.tapMarker) tm.x to tm.y else c.hitX to c.hitY
        // 이 공이 지나갈 때까지는(도착 + 0.3초) 다시 치지 않는다(쉬는 시간을 짧게 해도 같은 공을 두 번 치지 않게).
        coolUntil = max(max(at, now) + c.cooldown, plan.t + 0.3)
        coolPending = true
        lastTapTrack = cur.toString()
        lastHow = plan.why
        // 공이 노란 원 자리에 오는 순간의 크기를 그 자리의 '도착 크기'로 배운다.
        if (g?.green != true) plan.learn?.let { sizes.add(it[0] / c.unit, it[1] / c.unit, it[2] / c.unit, it[3] / c.unit) }
        // 새 기준이 막았던 바로 이 궤적을 제 계획보다 늦게 치는 것이면 막은 기준 탓으로 센다.
        resolvePending(cur, now - at)
        // 탭한 뒤에도 이 공이 실제로 도착하는 순간을 재서 구속별 오차를 배운다.
        startFollow(cur, plan)
        // 이 공은 끝. 다음 공은 새 노란 원을 기다린다.
        ghostTs = -10.0
        hintTs = -10.0
        tracks.clear()
        best = null
        tappedSinceRelease = true
        return TapPlan(max(at, now), hx, hy, plan.why)
    }

    /** 노란 원을 찾아, 0.2초 넘게 같은 자리·크기로 있으면 목표로 기억한다. */
    private fun watchMarker(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, c: EngineCfg) {
        val ma = c.markArea
        // 표시 원은 공 크기 이상이다. 흰 네모를 알면 그 크기에 맞춰 작은 글자·무늬를 거른다.
        val z = c.zone
        val minD = if (z != null) (z.w * 0.07f).coerceIn(c.unit * 0.012f, c.unit * 0.025f) else c.unit * 0.012f
        val maxD = max(rw, rh).toFloat()
        var raw = if (ma != null) det.findMarkers(px, stride, ma[0], ma[1], ma[2], ma[3], minD, maxD, staticMk)
        else det.findMarkers(px, stride, rx, ry, rw, rh, minD, maxD, staticMk)
        val blobs = det.markerBlobs
        updateSpots(blobs, ts)
        val first = mkCand
        // 지켜보던 원이 사라졌는데 그 원이 뜨기 전부터 있던 것이 남아 있으면, 그것은 표시 원이 아니라 배경 무늬다.
        // 배경으로 정해 빼고 나면 '원이 사라짐(= 공을 던짐)'을 제대로 알아챈다.
        val r0 = raw
        if (r0 != null && first != null && ts - mkCandTs >= 0.2 && blobs.none { it.sameSpot(first) }) {
            val before = mkCandTs - 0.1
            if (spots.any { it.last == ts && it.first < before && it.m.sameSpot(r0) }) {
                for (sp in spots) if (sp.last == ts && sp.first < before) sp.pinned = true
                refreshStatic()
                raw = null
            }
        }
        rawMarker = raw
        if (raw == null) {
            // 자리 잡고 떠 있던 원이 사라졌다 = 공을 던졌다. 그 전부터 따라가던 것(투수 몸 등)은 공이 아니다.
            if (first != null && ts - mkCandTs >= 0.2 && ts - mkCandTs < MARKER_MAX_SHOW + 0.2) {
                tracks.clear(); best = null
                // 진한 원(유령 공)은 공을 던지는 순간 사라진다(앞 장과 이번 장 사이). 큰 원은 그보다 먼저 사라지므로 쓰지 않는다.
                if (first.solid) {
                    // 지난 공: 나온 자리로 거른 것이 있었는데 못 쳤으면 센다. 두 번 이어지면 투수 손 자리를 잊고 다시 배운다
                    // (투수·화면이 바뀌어 손 자리가 달라졌는데 진짜 공을 거르는 일이 이어지지 않게).
                    if (originBlocked && !tappedSinceRelease) {
                        if (++originStrikes >= 2) { relXs.clear(); relYs.clear(); originStrikes = 0 }
                    } else if (tappedSinceRelease) originStrikes = 0
                    originBlocked = false
                    tappedSinceRelease = false
                    releaseTs = ts - frameDt * 0.5
                }
            }
            mkCand = null
            mkSame = false
            return
        }
        val same = first != null && first.solid == raw.solid && first.green == raw.green &&
            hypot(raw.x - first.x, raw.y - first.y) < max(2f, raw.r * 0.06f) &&
            abs(raw.r - first.r) < first.r * 0.08f
        mkSame = same
        if (!same) { mkCand = raw; mkCandTs = ts; return }
        // 0.2초 넘게 그대로 있어야 원으로 인정한다. 너무 오래 떠 있는 것은 표시 원이 아니다.
        if (ts - mkCandTs < 0.2 || ts - mkCandTs >= MARKER_MAX_SHOW) return
        if (raw.solid) {
            // 노란 원은 공 크기쯤이라서, 배운 도착 크기(없으면 기본값)의 절반보다 작을 수 없다.
            val expect = sizes.at(raw.x / c.unit.toDouble(), raw.y / c.unit.toDouble(), c.targetD / 2.0 / c.unit)?.times(c.unit) ?: (c.targetD / 2.0)
            if (raw.r < expect * 0.5) return
            ghost = raw
            ghostTs = ts
        } else {
            hint = raw
            hintTs = ts
        }
    }

    /** 찾은 원 모양마다 얼마나 오래 같은 자리에 있었는지 기억해, 오래 그대로인 것(배경 무늬)을 staticMk에 모은다. */
    private fun updateSpots(blobs: List<Marker>, ts: Double) {
        for (b in blobs) {
            val sp = spots.firstOrNull { it.m.sameSpot(b) }
            if (sp != null) { sp.m = b; sp.last = ts } else if (spots.size < MAX_SPOTS) spots.add(Spot(b, ts, ts))
        }
        // 잠깐(가려지거나 한두 장 놓침) 안 보이는 것은 봐준다. 배경으로 정한 것은 1초 넘게 안 보이면 잊는다.
        spots.removeAll { ts - it.last > (if (it.isStatic()) 1.0 else 0.3) }
        refreshStatic()
    }

    private fun refreshStatic() {
        staticMk.clear()
        for (sp in spots) if (sp.isStatic()) staticMk.add(sp.m)
        // 배경 무늬를 목표(진한 원·큰 원)로 기억하고 있었으면 잊는다.
        ghost?.let { g -> if (staticMk.any { it.sameSpot(g) }) ghostTs = -10.0 }
        hint?.let { h -> if (staticMk.any { it.sameSpot(h) }) hintTs = -10.0 }
    }

    /** 탭한(또는 볼이라 보낸) 공을 도착할 때까지 계속 따라가기 시작한다. */
    private fun startFollow(cur: Tracker, plan: Plan) {
        if (follow != null) finishFollow()
        if (plan.r <= 0) return
        follow = cur
        followRef = plan.r
        followRaw = plan.raw
        followRel = releaseTs
        followUntil = plan.raw + 0.15
        val fl = plan.raw - releaseTs
        lastFlight = 0.0
        speedInfo = if (fl in SpeedMap.FLIGHT_MIN..SpeedMap.FLIGHT_MAX) speedText(fl, false) else ""
    }

    /** 따라가는 공에 이번 프레임 후보를 붙인다. 붙인 후보는 빼고 나머지를 돌려준다(새 궤적을 만들지 않게). */
    private fun followBall(cands: List<Cand>, ts: Double, c: EngineCfg): List<Cand> {
        val f = follow ?: return cands
        if (ts > followUntil) { finishFollow(); return cands }
        val e = f.expect(ts) ?: run { finishFollow(); return cands }
        val gate = max(3.0 * e.r + 12, c.unit * 0.05)
        var bi = -1
        var bc = Double.MAX_VALUE
        for ((i, cd) in cands.withIndex()) {
            val d = hypot((cd.ball.x - e.x).toDouble(), (cd.ball.y - e.y).toDouble())
            if (d > gate) continue
            val ratio = cd.ball.r / max(e.r, 0.5f)
            if (ratio < 0.7f || ratio > 1.5f) continue
            val cost = d / gate + abs(ln(ratio.toDouble()))
            if (cost < bc) { bc = cost; bi = i }
        }
        if (bi < 0) {
            if (ts - f.lastT() > 0.1) finishFollow() // 놓쳤다
            return cands
        }
        val resets = f.resets
        f.add(ts, cands[bi].ball)
        // 엉뚱한 것이 붙어 궤적이 끊겼으면 그만둔다
        if (f.resets != resets) { follow = null; return cands }
        if (f.last()!!.r >= followRef * 1.05) finishFollow()
        return cands.filterIndexed { i, _ -> i != bi }
    }

    /**
     * 따라가던 공이 도착했거나(도착 크기를 넘음) 사라졌다. 도착 가까이에서 잰 크기로 실제 도착 시각을 구해
     * '탭할 때 예측한 도착 시각'과 비교하고, 비행 시간(구속)과 함께 기록한다.
     */
    private fun finishFollow() {
        val f = follow ?: return
        follow = null
        val fl0 = followRaw - followRel
        var flight = if (fl0 in SpeedMap.FLIGHT_MIN..SpeedMap.FLIGHT_MAX) fl0 else 0.0
        var measured = false
        // 도착 크기의 60% 넘게 커진 것까지 봤으면, 40% 넘는 점들(도착 0.1초 안쪽)로 도착 순간을 잰다.
        if (f.maxR() >= followRef * 0.6) {
            val tr = f.timeAtRadius(followRef, followRef * 0.4)
            if (tr != null && tr.second < 0.05) {
                val err = followRaw - tr.first
                val fl = tr.first - followRel
                if (abs(err) < 0.08) {
                    // 배울 때도 칠 때와 같은 값(탭할 때 예상한 비행 시간)을 기준으로 삼는다. 실제 비행 시간으로 배우면
                    // 날아오며 느려지는 공(변화구 등)은 칠 때는 빠른 공으로 보여(예상 도착이 이르므로) 빠른 공의 보정을 받아 더 일찍 쳤다.
                    if (fl0 in SpeedMap.FLIGHT_MIN..SpeedMap.FLIGHT_MAX) speeds.add(fl0, err)
                    if (fl in SpeedMap.FLIGHT_MIN..SpeedMap.FLIGHT_MAX) flight = fl
                    measured = true
                }
            }
        }
        // 도착까지 확인한 공이 던진 직후에 처음 보였거나(던진 때를 알 때), 처음 보였을 때 도착 크기의 1/5도 안 됐으면(멀리 = 손 가까이)
        // 그 자리를 투수 손 자리로 배운다(노란 원을 못 봐 던진 때를 모르는 공에서도 배우게).
        if (measured && (f.bornT - followRel in 0.0..REL_BORN_MAX || f.bornR <= followRef * REL_BORN_FRAC)) {
            relXs.add(f.bornX); relYs.add(f.bornY)
            while (relXs.size > REL_KEEP) { relXs.removeAt(0); relYs.removeAt(0) }
        }
        lastFlight = if (measured) flight else 0.0
        speedInfo = if (flight > 0) speedText(flight, measured) else ""
    }

    private fun speedText(flight: Double, measured: Boolean): String =
        "구속 약 ${SpeedMap.kmh(flight)}km/h · 던진 뒤 ${String.format(Locale.US, "%.2f", flight)}초에 도착" + (if (measured) "" else "(예상)")

    /**
     * t = 도착 시각(초, 구속 보정 후), why = 무엇으로 잡았는지, learn = 배울 값(x, y, 도착할 때 공 반지름, 노란 원 반지름),
     * raw = 구속 보정 전 도착 시각, r = 도착할 때 공 반지름(따라가며 실제 도착을 잴 때 쓴다),
     * ax, ay = 지금 궤적으로 본 도착 자리(모르면 NaN),
     * bx, by = 볼 판정용 자리: 도착 크기를 작게 잡은(= 조금 이른) 때의 자리. 공은 투수 손(네모 안)에서 바깥으로 퍼져 오므로
     *          이 자리가 네모 밖이면 실제 도착 자리는 더 밖이다(도착 크기 짐작이 틀려도 스트라이크를 볼로 보지 않게).
     */
    private class Plan(
        val t: Double, val why: String, val learn: DoubleArray? = null, val raw: Double = t, val r: Double = 0.0,
        val ax: Double = Double.NaN, val ay: Double = Double.NaN, val bx: Double = ax, val by: Double = ay,
    )

    /**
     * 다가오는 공이 '도착'하는 시각.
     *  - 위치: 원근 궤적이 노란 원 중심을 지나는 순간(크기와 상관없어서 코스마다 크기가 달라도 맞다)
     *  - 크기: 공이 도착 크기가 되는 순간. 도착 크기는 이 자리에서 배운 크기 → 노란 원 × 배운 비율 → 노란 원 × 1.25 → 기본값 순.
     *    (노란 원은 도착할 때 공보다 작게 그려진다: 사진에서 노란 원 45px, 도착 직전 공 54px)
     * 둘 다 있으면 각자 얼마나 믿을 만한지(화면 속 빠르기, 커지는 빠르기)로 가중 평균한다.
     *  - 변화구: 지금 궤적을 이어 봐도 노란 원과 어긋나면(아직 덜 꺾임) 위치는 버리고 크기(깊이)로만 잡는다.
     *    공이 옆·아래로 꺾여도 다가오는 깊이는 그대로라서 크기로는 제때 잡힌다.
     */
    private fun planApproach(cur: Tracker, g: Marker?, h: Marker?, c: EngineCfg, ignoreNew: Boolean = false): Plan? {
        // ignoreNew: 새 기준([NewRule])은 보지 않는다(1.10이라면 어떻게 쳤을지 볼 때)
        val refR0 = g?.r?.toDouble() ?: (c.targetD / 2.0)
        if (if (ignoreNew) !approachingBase(cur, refR0) else !approaching(cur, refR0)) return null
        // 처음 본 뒤로 1.6배 넘게 커진 것만 믿는다. 진짜 공은 투수 손(아주 작을 때)부터 보이므로
        // 도착 0.15초 전에도 이미 2배쯤 커져 있다. 제자리에서 조금 커지는 투수 몸 등은 여기서 걸러진다.
        if (cur.growth() < MIN_PLAN_GROWTH) return null
        // 지금도 계속 커지는 중이어야 한다(커지다 멈춘 것은 공이 아니다).
        if (cur.recentGrowthRatio() < 0.4) return null
        val p = cur.persp(c.curve) ?: return cur.predictSize(c.targetD.toDouble())?.let { Plan(it, "크기(기본)") }
        // 궤적이 매끄러워야 한다(이리저리 튀는 잡티 거르기). 맨 앞에 붙은 잡티 점은 이어 붙일 때 버린다([Tracker.dropStrayHead]).
        if (cur.perspPosErr(p) > posErrLim(cur)) return null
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
            val guessS = p.sAtRadius((sizes.at(lx, ly, c.targetD / 2.0 / u) ?: (c.targetD / 2.0 / u)) * u)?.takeIf { it in -0.25..end }
            ax = guessS?.let { p.x(it) } ?: cur.last()!!.x.toDouble()
            ay = guessS?.let { p.y(it) } ?: cur.last()!!.y.toDouble()
        }

        // 도착 크기
        val rRef: Double
        val relSig: Double
        val sizeWhy: String
        val learned = sizes.at(ax / u, ay / u, c.targetD / 2.0 / u)
        val k = sizes.ratio()
        when {
            learned != null && sizes.near(ax / u, ay / u) > 0.5 -> { rRef = learned * u; relSig = 0.06; sizeWhy = "배운크기" }
            g != null && k != null -> { rRef = g.r * k.coerceIn(0.7, 1.8); relSig = 0.08; sizeWhy = "노란원크기" }
            g != null -> { rRef = g.r * GHOST_TO_BALL; relSig = 0.15; sizeWhy = "노란원크기" }
            learned != null -> { rRef = learned * u; relSig = 0.12; sizeWhy = "배운크기" }
            else -> { rRef = c.targetD / 2.0; relSig = 0.2; sizeWhy = "기본크기" }
        }
        val sSize = p.sAtRadius(rRef)?.takeIf { it > -0.25 && it < end }

        // 노란 원 자리에 오는 순간(화면에서 실제로 그쪽으로 움직이는 공일 때만)
        var sPos: Double? = null
        var posD = Double.MAX_VALUE
        // 지금 궤적이 노란 원과 어긋나는지(아직 덜 꺾인 변화구일 때 그렇다)
        var bends = false
        if (pos != null) {
            val (s, d) = p.closest(pos.x.toDouble(), pos.y.toDouble(), -0.25, end)
            val gate = max(if (pos.solid) pos.r * 1.5f else pos.r * 0.6f, c.unit * 0.04f).toDouble()
            // 그 순간 공 크기도 도착 크기쯤이어야 한다(멀리 내다본 궤적이 엉뚱하게 지나가는 것 막기)
            val rAt = p.r(s)
            val sizeOk = rAt > rRef * 0.6 && rAt < rRef * 1.8
            val moving = p.speed(s) >= c.unit * 0.3
            if (d <= gate && s < end - 0.002 && moving && sizeOk) { sPos = s; posD = d } else if (moving) bends = true
        }
        val posSig = if (pos?.solid == true) max(2.0, 0.08 * pos.r) else max(3.0, 0.25 * (pos?.r ?: 0f))
        // 변화구는 지금 궤적을 이어 봐도 노란 원을 지나지 않거나(아직 안 꺾임) 엉뚱한 때 지난다.
        // 위치로 잡은 때가 크기(깊이)로 잡은 때와 너무 다르면 위치는 버리고 크기로만 잡는다.
        // (깊이는 공이 옆·아래로 꺾여도 그대로라서 변화구도 크기로는 맞게 잡힌다)
        if (sPos != null && sSize != null) {
            val sdP = posSig / max(p.speed(sPos), 1.0)
            val sdS = relSig / max(p.growth(sSize), 0.5)
            if (abs(sPos - sSize) > 3 * hypot(sdP, sdS) + 0.015) { sPos = null; bends = true }
        }
        // 크기로 잡은 도착 순간에 (지금 궤적을 그대로 이은) 공이 노란 원에서 한참 벗어나 있어도 변화구다
        if (g != null && sSize != null && hypot(p.x(sSize) - g.x, p.y(sSize) - g.y) > max(g.r * 1.2, c.unit * 0.02)) bends = true

        val s = when {
            sPos != null && sSize != null -> {
                val vp = (posSig / max(p.speed(sPos), 1.0)).let { it * it }
                val vs = (relSig / max(p.growth(sSize), 0.5)).let { it * it }
                (sPos / vp + sSize / vs) / (1 / vp + 1 / vs)
            }
            sPos != null -> sPos
            sSize != null -> sSize
            else -> return null
        }
        // 위치로는 못 잡고 크기로만 잡을 때: 공이 아직 점처럼 작으면 크기 재기가 들쭉날쭉해 예측이 크게 빗나간다
        // (투수 몸 앞에서는 공이 흐려 작게 재진다). 조금 더 커질 때까지 기다린다.
        //  - 변화구(궤적이 노란 원과 어긋남): 직구보다 느리게 오므로 도착 크기의 30%까지 기다려도 늦지 않다.
        //  - 노란 원이 있는데 위치로 못 잡은 공(화면 정면으로 오는 공): 25%
        //  - 노란 원이 없을 때: 20%
        val minFrac = when {
            bends -> MIN_PLAN_FRAC_BEND
            g != null -> MIN_PLAN_FRAC_GHOST
            else -> MIN_PLAN_FRAC
        }
        if (sPos == null && cur.last()!!.r < rRef * minFrac) return null
        // 노란 원(진한 원)이 있으면 공이 대략 그쪽으로 와야 한다. 변화구는 마지막에 꺾여 들어오므로 넉넉하게 본다.
        if (g != null && hypot(p.x(s) - g.x, p.y(s) - g.y) > max(g.r * 6.0, c.unit * 0.15)) return null
        val why = when {
            sPos != null && sSize != null -> "위치+$sizeWhy"
            sPos != null -> "위치"
            bends -> "$sizeWhy·변화구"
            else -> sizeWhy
        }
        // 노란 원 자리를 지나는 순간이 또렷하면(궤적이 노란 원 한가운데를 지나고, 화면에서 빨리 움직이고, 반듯하면)
        // 그때 공 크기를 배운다. 변화구처럼 궤적이 비껴가는 공에서는 배우지 않는다.
        var learn: DoubleArray? = null
        if (g != null && sPos != null && posD <= g.r * 0.5 && p.speed(sPos) >= c.unit * 0.4 && cur.sizeFitErr() < 0.08) {
            val rArr = p.r(sPos)
            if (rArr > g.r * 0.6 && rArr < g.r * 2.5) learn = doubleArrayOf(g.x.toDouble(), g.y.toDouble(), rArr, g.r.toDouble())
        }
        // 구속 보정: 던진 순간을 알면 비행 시간(=구속)으로, 그 구속의 공들이 예측보다 얼마나 일찍/늦게 왔는지 배운 만큼 맞춘다.
        val raw = p.t0 + s
        val fl = raw - releaseTs
        val corr = if (speedCorrection && fl in SpeedMap.FLIGHT_MIN..SpeedMap.FLIGHT_MAX) speeds.corr(fl) else 0.0
        val ms = (corr * 1000).toInt()
        val why2 = if (ms != 0) "$why·구속보정${if (ms > 0) "+" else ""}${ms}ms" else why
        // 볼 판정용 자리: 도착 크기를 믿을 만한 만큼 작게 잡은 때(배운 크기면 조금, 기본 크기면 많이)
        val sCall = p.sAtRadius(rRef * (1 - aimEarlySig * relSig))?.coerceIn(-0.25, s) ?: s
        return Plan(raw - corr, why2, learn, raw, rRef, p.x(s), p.y(s), p.x(sCall), p.y(sCall))
    }

    /**
     * 볼이면 그 까닭, 아니면 null.
     *  - 게임이 초록 원을 띄웠다(볼).
     *  - 흰 네모(스트라이크 존)를 알면: 원(공 올 자리)이 네모에서 공 하나 넘게 벗어났다.
     *    원이 없으면 궤적으로 본 '조금 이른 때의 자리'(bx, by)가 이미 네모에서 공 하나 + 조금 넘게 벗어났다
     *    (도착 크기 짐작이 틀리거나 변화구가 마지막에 꺾여 들어와도 스트라이크를 거르지 않게 보수적으로 본다).
     *    단, 게임이 원을 띄우는 중이면(최근 CIRCLE_ACTIVE초 안에 원이 뜬 공이 있었다) 원을 못 본 공은 궤적만으로 거르지 않는다.
     *    원이 뜬 공들로 배운 도착 크기를 원 없는 공에 쓰면 크기를 너무 크게 잡아(= 도착 자리를 너무 바깥으로 잡아)
     *    네모에 걸치는 스트라이크를 거르는 일이 시뮬레이션에서 나왔다.
     * 공이 네모에 조금이라도 걸치면 스트라이크다.
     */
    private fun ballReason(plan: Plan, mk: Marker?, c: EngineCfg, ts: Double): String? {
        if (!c.takeBalls) return null
        if (c.useMarker && mk?.green == true) return "볼(초록 원)"
        val z = c.zone ?: return null
        val rArr = if (plan.r > 0) plan.r else c.targetD / 2.0
        if (c.useMarker && mk != null) {
            val tol = rArr * ZONE_MARK_TOL + (if (mk.solid) 0.0 else z.w * ZONE_HINT_TOL.toDouble())
            return if (z.outside(mk.x, mk.y) > tol) "볼(원이 네모 밖)" else null
        }
        if (c.useMarker && ts - circleTs < CIRCLE_ACTIVE) return null
        if (plan.bx.isNaN() || plan.by.isNaN()) return null
        return if (z.outside(plan.bx.toFloat(), plan.by.toFloat()) > rArr + z.w * zonePathTol) "볼(네모 밖으로 감)" else null
    }

    /** 화면에서 지점에 도착하는 공(다가오지 않는 게임용) */
    private fun plan2D(cur: Tracker, mk: Marker?, c: EngineCfg): Plan? {
        if (cur.speed() < c.unit * 0.25) return null
        val t = if (mk != null) {
            cur.predictHitPersp(mk.x.toDouble(), mk.y.toDouble(), max(mk.r * 1.5f, c.unit * 0.04f).toDouble(), c.curve)
        } else {
            cur.predictHitPersp(c.hitX.toDouble(), c.hitY.toDouble(), c.radius.toDouble(), c.curve)
        } ?: return null
        return Plan(t, "지점")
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
            // 다가오는 공: 던지기 바로 전 공 옆에서 반짝한 조각이 맨 앞 점으로 붙었으면 버린다
            if (c.sizeMode) p.tr.dropStrayHead(c.curve, MAX_STRAY_HEAD, MIN_FIT_AFTER_DROP, posErrLim(p.tr))
        }
        for ((i, cd) in cands.withIndex()) {
            if (used[i]) continue
            if (tracks.size >= MAX_TRACKS) {
                // 이번 장에 이어지지 않은 궤적 중 가장 오래 못 본 것을 버린다.
                // 이번 장에 이어진 궤적(공일 수 있다)은 새 후보 때문에 버리지 않는다: 자리가 없으면 새 궤적을 만들지 않는다.
                val old = tracks.filter { it !== best && it.lastT() < ts }.minByOrNull { it.lastT() } ?: break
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
     *  - 던진 순간을 알면: 그대로 커지면 던진 뒤 [MIN_FLIGHT_TO_BIG]초도 안 돼 노란 원(없으면 기본 도착 크기)의 두 배가 되는 것은
     *    공이 아니다(도착할 때 공은 노란 원의 1.25배쯤이므로 그보다 한참 크다).
     *    던질 때 노란 원이 사라지며 드러난 투수 몸·다리가 도착 자리 둘레에서 빠르게 커지는 것을 공으로 보고 0.2초쯤 일찍 치는 일이
     *    시뮬레이션에서 나왔다. 실제 공은 아무리 빨라도 그보다 오래 걸린다.
     *  - 투수 손(배운 자리)에서 나왔다([originOk]).
     *  - 손 자리로 따질 수 없을 때만: 커지는 빠르기가 그대로 간다(뒤쪽 절반의 1/r 기울기가 앞쪽 절반의 [MIN_GROWTH_KEEP]배는 된다).
     *    투수 다리는 커지는 빠르기가 금방 줄어서, 한두 장 뒤에는 위의 '너무 빨리 커짐' 기준을 통과해 버리고
     *    원을 못 봐 던진 순간을 모를 때는 그 기준이 아예 없어서 공으로 보고 0.2~0.35초 일찍 쳤다(시뮬레이션).
     *    손 자리로 따질 수 있을 때 쓰지 않는 것은, 느린 변화구에서 진짜 공도 크기 잡음 때문에 이 값이 낮게 나와 늦게 친 일이 있어서다.
     * 마지막 세 가지(손 자리, 너무 빨리 커짐, 커지는 빠르기)가 새 기준([NewRule], [newRuleMask])이고, 안전장치가 끌 수 있다.
     */
    private fun approaching(t: Tracker, refR: Double): Boolean {
        if (!approachingBase(t, refR)) return false
        val m = newRuleMask(t, refR, false)
        if ((m and NewRule.ORIGIN.bit) != 0) originBlocked = true
        return m == 0
    }

    /** 1.10까지의 기준(새 기준 빼고): 곧게 다가오며 커지는 것인지 */
    private fun approachingBase(t: Tracker, refR: Double): Boolean {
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

    /**
     * 새 기준([NewRule]) 가운데 이 궤적을 공이 아니라고 막는 것(NewRule.bit 묶음, 없으면 0). 꺼진 기준은 보지 않는다.
     * all = false면 1.12와 같은 차례로 보다가 처음 막는 것에서 멈추고, true면 막는 것을 다 모은다(까닭 남기기·안전장치용).
     * 공이 나온 자리(투수 손)로 따질 수 있으면 그것만 쓴다. 따질 수 없을 때(손 자리를 아직 모르거나 원을 못 봤을 때, 그 기준이 꺼졌을 때)만
     * '커지는 빠르기가 금방 줄면 공이 아니다'(던질 때 드러난 투수 다리)를 쓴다. 이 기준은 느린 변화구(60fps)에서 진짜 공도
     * 한동안 걸러(잰 크기의 작은 흔들림 탓으로 보인다) 0.1초쯤 늦게 치는 일이 있었다(시뮬레이션, 느린 포크·슬라이더).
     */
    private fun newRuleMask(t: Tracker, refR: Double, all: Boolean): Int {
        var m = 0
        val o = if (ruleOff[NewRule.ORIGIN.ordinal]) null else originOk(t, refR)
        if (o == false) {
            m = m or NewRule.ORIGIN.bit
            if (!all) return m
        }
        if (o == null && !ruleOff[NewRule.KEEP.ordinal] && t.growthKeep() < MIN_GROWTH_KEEP) {
            m = m or NewRule.KEEP.bit
            if (!all) return m
        }
        if (!ruleOff[NewRule.FAST.ordinal] && t.lastT() - releaseTs in 0.0..SpeedMap.FLIGHT_MAX) {
            val big = t.predictSize(4 * refR)
            if (big != null && big - releaseTs < MIN_FLIGHT_TO_BIG) m = m or NewRule.FAST.bit
        }
        return m
    }

    /** 막은 까닭(기준과 그 값). 기록·화면에 남겨 실제 게임에서 어떤 기준이 공을 막는지 알 수 있게 한다. */
    private fun ruleText(t: Tracker, refR: Double, mask: Int): String {
        val out = ArrayList<String>()
        if ((mask and NewRule.ORIGIN.bit) != 0) {
            val o = originGap(t, refR)
            out += if (o != null) "${NewRule.ORIGIN.label}: 손에서 ${o[0].toInt()}px(${o[1].toInt()}px까지)" else NewRule.ORIGIN.label
        }
        if ((mask and NewRule.KEEP.bit) != 0) {
            out += String.format(Locale.US, "%s %.2f(%.2f 미만)", NewRule.KEEP.label, t.growthKeep(), MIN_GROWTH_KEEP)
        }
        if ((mask and NewRule.FAST.bit) != 0) {
            val big = t.predictSize(4 * refR)
            out += if (big != null) String.format(Locale.US, "%s: 던지고 %.2f초(%.2f초 미만)", NewRule.FAST.label, big - releaseTs, MIN_FLIGHT_TO_BIG)
            else NewRule.FAST.label
        }
        return out.joinToString(", ")
    }

    /**
     * 칠 공을 못 고른 프레임에서: 1.10 기준으로는 공인데 새 기준이 막은 궤적(shadow)이 있으면 까닭을 화면·기록에 남기고,
     * 1.10이라면 바로 지금 쳤을 때면 안전장치가 그 공의 결과를 지켜보게 한다([settlePending], [resolvePending]).
     */
    private fun checkShadow(g: Marker?, h: Marker?, c: EngineCfg, ts: Double, now: Double, active: Boolean) {
        val sh = shadow ?: return
        if (!c.sizeMode) return
        val refR = g?.r?.toDouble() ?: (c.targetD / 2.0)
        val mask = newRuleMask(sh, refR, true)
        if (mask == 0) return
        if (sh.lastT() == ts) blockedBall = sh.last()
        val sp = planApproach(sh, g, h, c, ignoreNew = true) ?: return
        pitchInfo = "공 ${sh.size}번 봄 · 지름 ${(sh.maxR() * 2).toInt()}px · ${sp.why} · 새 기준(${ruleText(sh, refR, mask)})에 걸려 안 침"
        if (!active || now < coolUntil || now < pendQuiet || pendMask != 0) return
        // 1.10이라면 지금 쳤을지: 칠 때가 됐고, 원이 떠 있지 않고, 볼로 거르지 않고, 너무 늦지 않았다
        val at = sp.t - c.offset
        if (at - now > frameDt * 1.5) return
        if (now > sp.t + 0.03) return
        if (c.useMarker && ts - markerOnTs < MARKER_HOLD) return
        if (ballReason(sp, g ?: h, c, ts) != null) return
        pendMask = mask
        pendTrack = sh
        pendAt = max(at, now)
        pendUntil = sp.t + PEND_WAIT
        pendQuiet = sp.t + PEND_QUIET
    }

    /** 1.10이라면 쳤을 공을 새 기준이 막았는데 기다리는 시간이 지나도록 아무 공도 못 쳤으면, 막은 기준 탓으로 센다. */
    private fun settlePending(now: Double) {
        if (pendMask == 0 || now <= pendUntil) return
        judged++
        strike(pendMask)
        pendMask = 0
        pendTrack = null
    }

    /**
     * 공을 쳤거나(late = 제 계획보다 늦게 친 정도, 초) 볼로 보냈다(late = null).
     * 새 기준이 막았던 바로 그 궤적을 늦게 친 것이면 막은 기준 탓으로 센다. 다른 궤적을 쳤으면 막은 것이 공이 아니었을 수 있으니 세지 않는다.
     */
    private fun resolvePending(cur: Tracker, late: Double?) {
        judged++
        if (pendMask == 0) return
        if (late != null && pendTrack === cur && late > PEND_LATE) strike(pendMask)
        pendMask = 0
        pendTrack = null
    }

    @Synchronized private fun strike(mask: Int) {
        val off = ArrayList<String>()
        for (r in NewRule.values()) {
            if ((mask and r.bit) == 0 || ruleOff[r.ordinal]) continue
            // 앞서 센 것이 오래전(결과가 난 공 STRIKE_SPAN개보다 전)이면 잊고 새로 센다: 볼을 우연히 막아 안 친 것 같은
            // 드문 일이 오래 쌓여 기준을 끄지 않게(시뮬레이션에서 볼이 섞이면 공 100개에 1번쯤 이렇게 세어졌다).
            if (judged - ruleStrikeAt[r.ordinal] > STRIKE_SPAN) ruleStrikes[r.ordinal] = 0
            ruleStrikeAt[r.ordinal] = judged
            if (++ruleStrikes[r.ordinal] >= VALVE_STRIKES) {
                ruleOff[r.ordinal] = true
                off.add("'${r.label}'")
            }
        }
        if (off.isNotEmpty()) {
            notice = off.joinToString(", ") + " 기준이 진짜 공을 막는 것 같아 껐어요"
            rulesChanged = true
        }
    }

    /** 배운 투수 손 자리(공이 처음 보이는 자리). 모자라거나 들쭉날쭉하면 null. */
    private fun releasePoint(unit: Double): DoubleArray? {
        if (relXs.size < REL_MIN_N) return null
        val mx = relXs.sorted()[relXs.size / 2]
        val my = relYs.sorted()[relYs.size / 2]
        val dev = relXs.indices.map { hypot(relXs[it] - mx, relYs[it] - my) }.sorted()[relXs.size / 2]
        if (dev > REL_MAX_DEV * unit) return null
        return doubleArrayOf(mx, my)
    }

    /**
     * 공이 투수 손(배운 자리)에서 나온 것으로 볼 수 있는지.
     * 공은 손에서 작게 나와 커지면서 도착 자리(노란 원)로 간다. 화면 속 자리는 크기에 따라 손에서 도착 자리 쪽으로 곧게 옮겨 가므로,
     * 처음 보였을 때 작았다면 그 자리는 손 가까이여야 한다(처음 보인 크기만큼 간 거리 + 공 두 개 + 꺾이는 양 넉넉히).
     * 던진 뒤 도착 자리 둘레에서 작게 생겨 커지는 것(노란 원이 사라지며 드러난 투수 몸·다리, 자세가 바뀌며 생긴 하얀 조각)은 공이 아니다.
     * 느린 변화구는 공이 아직 멀리 있을 동안 이런 것이 먼저 커져서, 공으로 보고 0.3~0.5초 일찍 치는 일이 시뮬레이션에서 나왔다.
     * 느리거나 날아오며 느려지는 공도 손에서 나오는 것은 같으므로 이 판정에 걸리지 않는다.
     * 손 자리를 아직 모르거나(처음 몇 공), 도착 자리(원)를 모르거나, 던진 때를 모르면 따질 수 없어 null.
     */
    private fun originOk(t: Tracker, refR: Double): Boolean? {
        val o = originGap(t, refR) ?: return null
        return o[0] <= o[1]
    }

    /** [originOk]에 쓰는 값: [처음 보인 자리가 손에서 떨어진 거리, 허용 거리](px). 따질 수 없으면 null. */
    private fun originGap(t: Tracker, refR: Double): DoubleArray? {
        val m = target ?: return null
        if (t.bornT - releaseTs !in 0.0..SpeedMap.FLIGHT_MAX) return null
        val rel = releasePoint(unitNow) ?: return null
        val rArr = if (m.solid) refR * GHOST_TO_BALL else refR
        val d = hypot(m.x - rel[0], m.y - rel[1])
        val f = ((t.bornR / rArr - 1.0 / REL_DEPTH) / (1 - 1.0 / REL_DEPTH)).coerceIn(0.0, 1.0)
        return doubleArrayOf(hypot(t.bornX - rel[0], t.bornY - rel[1]), 2 * rArr + f * (d + 4 * rArr))
    }

    /** 원근 궤적에서 위치가 이만큼(px) 넘게 벗어나면 매끄럽지 않다(잡티): 2.5px 또는 지금 공 반지름의 25% 중 큰 것 */
    private fun posErrLim(t: Tracker): Double = max(2.5, 0.25 * (t.last()?.r ?: 0f))

    /** 공으로 볼 궤적을 고른다. 1.10 기준으로는 공인데 새 기준에 막힌 궤적 가운데 가장 공다운 것은 [shadow]에 둔다. */
    private fun pick(c: EngineCfg, refR: Double): Tracker? {
        var bestT: Tracker? = null
        var bestS = Double.NEGATIVE_INFINITY
        var shadowS = Double.NEGATIVE_INFINITY
        shadow = null
        for (t in tracks) {
            if (t.size < 3) continue
            val s = if (c.sizeMode) {
                if (!approachingBase(t, refR)) continue
                val sc = t.size - t.sizeFitErr() * 20
                val m = newRuleMask(t, refR, false)
                if (m != 0) {
                    if ((m and NewRule.ORIGIN.bit) != 0) originBlocked = true
                    if (sc > shadowS) { shadowS = sc; shadow = t }
                    continue
                }
                sc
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
        /** 표시 원이 사라진 뒤에도 이만큼은 '아직 떠 있다'고 본다(한두 장 못 찾는 것 대비) */
        const val MARKER_HOLD = 0.045
        /** 이보다 오래 계속 떠 있는 '원'은 표시 원이 아니라 배경(노란 광고판 등)이다 */
        const val MARKER_MAX_SHOW = 4.0
        /** 한 번에 지켜볼 원 모양 자리 수 */
        const val MAX_SPOTS = 24
        /**
         * 한 장에서 받는 공 후보 수와 동시에 따라가는 궤적 수.
         * 공을 던질 때 투수 몸이 움직이면 공만 한 하얀 조각이 여러 개 생긴다. 예전처럼 후보를 8개(하얀 정도로 줄 세움)만 받으면
         * 공이(특히 덜 하얀 실버·플래티넘 공이) 조각들에 밀려 빠지고, 공을 늦게 알아채 늦게 치거나 못 쳤다.
         */
        const val MAX_CANDS = 32
        const val MAX_TRACKS = 24
        /** 투수 손 자리: 이만큼 모이면 쓴다, 최근 이만큼만 기억한다, 던진 뒤 이 시간(초) 안에 처음 보인 공만 배운다,
         *  모인 자리들이 (화면 짧은 변 × 이 값)보다 흩어져 있으면 안 쓴다 */
        const val REL_MIN_N = 3
        const val REL_KEEP = 7
        const val REL_BORN_MAX = 0.12
        /** 처음 보였을 때 크기가 도착 크기의 이만큼 안쪽이면 손 가까이에서 처음 보인 것으로 본다(손에서 나올 때는 1/7쯤) */
        const val REL_BORN_FRAC = 0.2
        const val REL_MAX_DEV = 0.03
        /** 도착할 때 공 크기 ÷ 손에서 나올 때 크기(= 카메라에서 투수 손까지 거리 ÷ 도착 자리까지 거리, 사진에서 6~8) */
        const val REL_DEPTH = 7.0
        /**
         * 던진 뒤 공이 노란 원의 두 배 크기가 될 때까지 걸리는 시간의 하한(초). 두 배는 도착하고 조금 뒤이므로,
         * 이보다 빠르면 도착까지 0.28초도 안 걸린 셈이다(시속 210km가 넘는다). 시뮬레이션의 실제 공은 모두 0.4초 넘게 걸렸고,
         * 던질 때 나타난 투수 다리 등은 0.26~0.29초로 나왔다(0.25초로는 다리를 공으로 보고 0.25초 일찍 친 일이 있었다).
         */
        const val MIN_FLIGHT_TO_BIG = 0.3
        /**
         * 공으로 보려면 뒤쪽 절반의 커지는 빠르기(1/r 기울기)가 앞쪽 절반의 이만큼은 되어야 한다([Tracker.growthKeep]).
         * 시뮬레이션(투구 1251개, 특별 공·빨간 막 포함)에서 칠 때의 진짜 공은 0.54 아래로 내려간 적이 없고,
         * 공으로 보고 일찍 친 투수 다리는 모두 0.43 아래였다.
         * 느린 변화구(직구보다 1.3~1.6배 느림, 60fps)에서는 진짜 공도 이보다 낮게 나와 0.1초쯤 늦게 친 일이 있어서,
         * 공이 나온 자리(투수 손)로 따질 수 없을 때만 쓴다([approaching]).
         */
        const val MIN_GROWTH_KEEP = 0.5
        /** 안전장치: 새 기준 하나가 진짜 공을 막은 것으로 이만큼 세어지면 그 기준을 끈다 */
        const val VALVE_STRIKES = 2
        /** 이어서 셀 수 있는 사이: 앞서 센 것이 결과가 난 공 이만큼 안에 있어야 한다(최근 5개 공 안에 두 번이면 끈다) */
        const val STRIKE_SPAN = 4
        /**
         * 1.10이라면 쳤을 공을 새 기준이 막은 뒤, 그 공이 도착할 때(예상)부터 이만큼(초) 지나도록 아무 공도 못 치면 못 친 것으로 센다.
         * 막은 것이 투수 다리 같은 것이었다면 진짜 공은 그 안에 와서 쳐진다(시뮬레이션에서 그런 것은 진짜 공보다 0.2~0.5초 일찍 칠 뻔했다).
         */
        const val PEND_WAIT = 0.7
        /** 한 공에서 한 번만 센다: 막은 공이 도착할 때(예상)부터 이만큼(초)은 새로 세지 않는다 */
        const val PEND_QUIET = 1.2
        /** 새 기준이 막았던 바로 그 궤적을 제 계획보다 이만큼(초) 넘게 늦게 쳤으면 막은 기준 탓으로 센다 */
        const val PEND_LATE = 0.04
        /** 궤적이 매끄럽지 않을 때 맨 앞에서 버려 볼 점 수(던지기 직전 공 옆 잡티가 붙은 경우, [Tracker.dropStrayHead]) */
        const val MAX_STRAY_HEAD = 2
        /** 맨 앞 점을 버린 뒤 남아야 하는 점 수(너무 적으면 아무 궤적이나 매끄러워 보인다) */
        const val MIN_FIT_AFTER_DROP = 6
        /** 진한 원 가운데가 네모에서 (도착 공 반지름 × 이만큼) 넘게 벗어나면 볼 */
        const val ZONE_MARK_TOL = 1.25
        /** 큰 원(글자 원)은 가운데가 조금 어긋나 뜨므로 네모 폭 × 이만큼 더 봐준다 */
        const val ZONE_HINT_TOL = 0.08f
        /** 원이 뜬 공을 이만큼(초) 안에 봤으면 게임이 원을 띄우는 중으로 보고, 원을 못 본 공은 궤적만으로 거르지 않는다 */
        const val CIRCLE_ACTIVE = 30.0
        /**
         * 원 없이 궤적으로만 볼 때: 볼 판정용 자리가 네모에서 (도착 공 반지름 + 네모 폭 × 이만큼) 넘게 벗어나야 볼.
         * (시뮬레이션, 원이 안 뜰 때: 볼 172개 중 80개를 거르고 스트라이크 188개는 하나도 안 거름. 더 줄이면 늦게 꺾여 들어오는 변화구를 거름)
         */
        const val ZONE_PATH_TOL = 0.05f
        /** 볼 판정용 자리를 잡을 때 도착 크기를 (1 - 이 값 × 크기 짐작의 불확실도)배로 작게 잡는다 */
        const val AIM_EARLY_SIG = 1.0
    }
}
