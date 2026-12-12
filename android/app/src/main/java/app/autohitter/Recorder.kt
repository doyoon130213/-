package app.autohitter

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max

/**
 * 문제 찾기용 기록. 최근 프레임(감지 영역만, 줄여서)과 그때 엔진이 본 것을 돌려 가며 모아 두다가,
 * 공·노란 원·탭이 있고 나서 0.6초 동안 조용해지면 그 묶음을 '마지막 공'으로 남긴다.
 * 최근 공 몇 개(keep)는 그릴 프레임만 추려 결과(침 / 볼로 보고 안 침 / 못 침)와 함께 따로 둔다.
 * 안드로이드와 상관없는 순수 계산(그림 저장은 RecordSheet).
 */
class Recorder(private val cap: Int = 80, private val maxSide: Int = 200, private val keep: Int = 3) {
    class Shot(
        val ts: Double,
        val w: Int, val h: Int, val sc: Int,   // 줄인 크기, 줄인 배율
        val ox: Int, val oy: Int,              // 영역 왼쪽 위(프레임 좌표)
        val px: IntArray,                      // 줄인 영역 이미지(0xAABBGGRR)
        val cands: List<Ball>,                 // 공 후보
        val ball: Ball?,                       // 공으로 보고 따라가던 것
        val raw: Marker?,                      // 이번 프레임에 찾은 노란 원
        val target: Marker?,                   // 목표로 삼은 노란 원
        val tap: TapPlan?,                     // 이 프레임에서 예약한 탭
        val info: String,
        val skip: Boolean = false,             // 이 프레임에서 볼이라 치지 않고 보냈다
        val blocked: Boolean = false,          // ball이 '1.10 기준으로는 공인데 새 기준에 막혀 안 친 것'이다
    )

    /** 공 하나의 기록(그릴 프레임만)과 그 공을 어떻게 했는지. missed = 공이나 투구 원을 봤는데 치지도 거르지도 않았다. */
    class Pitch(val shots: List<Shot>, val at: Double, val result: String, val missed: Boolean)

    private val ring = arrayOfNulls<Shot>(cap)
    private var head = 0
    private var lastEvent = -1.0
    private var armed = false

    /** 마지막 공 기록(시간 순) */
    @Volatile var last: List<Shot>? = null; private set
    @Volatile var lastAt = 0.0; private set
    private val hist = ArrayDeque<Pitch>()
    private var missedNew: Pitch? = null

    /** arriveR = 도착할 때 공 반지름(기본값, 프레임 픽셀): 이만큼 가까이 온 공을 안 쳤으면 '못 침'으로 본다. */
    fun add(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, ts: Double, e: Engine, tap: TapPlan?, arriveR: Float = 0f) {
        val sc = max(1, (max(rw, rh) + maxSide - 1) / maxSide)
        val w = rw / sc
        val h = rh / sc
        if (w <= 0 || h <= 0) return
        val old = ring[head]
        val buf = if (old != null && old.px.size == w * h) old.px else IntArray(w * h)
        val half = sc / 2
        for (y in 0 until h) {
            val src = (ry + y * sc + half) * stride + rx + half
            val dst = y * w
            if (src + (w - 1) * sc >= px.size) break
            for (x in 0 until w) buf[dst + x] = px[src + x * sc]
        }
        val skip = e.skipTs == ts
        // 공으로 본 것이 없으면 새 기준에 막힌 것이라도 남긴다(기록에서 크기가 어떻게 커졌는지 보이게)
        val blocked = if (e.seen) null else e.blockedBall
        ring[head] = Shot(
            ts, w, h, sc, rx, ry, buf,
            e.cands.map { it.ball }, if (e.seen) e.lastBall else blocked, e.rawMarker, e.target, tap, e.pitchInfo, skip,
            blocked != null,
        )
        head = (head + 1) % cap
        if (e.seen || blocked != null || e.rawMarker != null || tap != null || skip) {
            lastEvent = ts
            armed = true
        }
        if (armed && ts - lastEvent >= 0.6) {
            armed = false
            val all = takeAll()
            last = all
            lastAt = ts
            val p = pitchOf(all, ts, arriveR)
            synchronized(hist) {
                hist.addLast(p)
                while (hist.size > keep) hist.removeFirst()
                if (p.missed) missedNew = p
            }
        }
    }

    /** 최근 공 기록(오래된 것부터) */
    fun pitches(): List<Pitch> = synchronized(hist) { hist.toList() }

    /** 최근 공 기록 중 maxAge초 안의 것(오래된 것부터) */
    fun recent(now: Double, maxAge: Double = RECENT_S): List<Pitch> = synchronized(hist) { hist.filter { now - it.at < maxAge } }

    /** 새로 생긴 '못 친 공' 기록을 꺼낸다(한 번만 돌려준다). */
    fun takeMissed(): Pitch? = synchronized(hist) { missedNew.also { missedNew = null } }

    /** 지금까지 모은 것을 꺼낸다(고리는 비워서 꺼낸 이미지를 덮어쓰지 않게 한다). */
    fun takeAll(): List<Shot> {
        val out = ArrayList<Shot>(cap)
        for (i in 0 until cap) ring[(head + i) % cap]?.let { out.add(it) }
        for (i in 0 until cap) ring[i] = null
        return out
    }

    /** 저장할 기록: 최근(60초 안) 공 기록이 있으면 그것, 없으면 지금까지 모은 것. */
    fun forSave(now: Double): List<Shot> {
        val l = last
        return if (l != null && l.isNotEmpty() && now - lastAt < 60) l else takeAll()
    }

    companion object {
        /** '기록 저장'에 넣을 최근 공: 이만큼(초) 안의 것 */
        const val RECENT_S = 120.0
        /** 도착 크기(반지름)의 이만큼 넘게 커진 공을 안 쳤으면 '못 침' */
        const val MISS_R = 0.6f

        /**
         * 공 하나의 결과를 정한다: 탭했으면 '침', 볼로 보냈으면 '볼로 보고 안 침', 초록 원(볼)만 봤으면 '볼(초록 원)이라 안 침',
         * 공이 도착 크기 가까이 왔거나 투구 원을 봤는데 치지도 거르지도 않았으면 '못 침'(그때 엔진이 남긴 까닭을 붙인다).
         */
        fun pitchOf(all: List<Shot>, at: Double, arriveR: Float): Pitch {
            val tapShot = all.lastOrNull { it.tap != null }
            val skipShot = all.lastOrNull { it.skip }
            val maxR = all.maxOfOrNull { it.ball?.r ?: 0f } ?: 0f
            val circle = all.any { it.target != null }
            val green = all.any { it.target?.green == true }
            val lastBall = all.lastOrNull { it.ball != null }
            // 엔진이 안 친 까닭('던지기 전이라 안 침', '너무 늦게 알아채 못 침' 등)이 남은 마지막 프레임
            val why = all.lastOrNull { it.info.contains("안 침") || it.info.contains("못 침") }?.info
            val result: String
            var missed = false
            when {
                tapShot != null -> result = "침 · " + tapShot.info
                skipShot != null -> result = "볼로 보고 안 침 · " + skipShot.info
                green -> result = "볼(초록 원)이라 안 침" + (lastBall?.let { " · " + it.info } ?: " · 공은 못 봄")
                (arriveR > 0f && maxR >= arriveR * MISS_R) || circle -> {
                    missed = true
                    result = "못 침 · " + (why ?: lastBall?.info ?: "공을 못 봄(원만 봄)")
                }
                else -> result = "공 없음"
            }
            return Pitch(SheetPlan(all, 0).sel, at, result, missed)
        }
    }
}

/**
 * 기록 그림 배치: 어떤 프레임을 몇 번째 칸에 넣을지, 0ms 기준(탭 시각), 칸 크기, 글씨.
 * 그리는 것은 RecordSheet(안드로이드). 이 부분은 컴퓨터에서 시험한다.
 */
class SheetPlan(shots: List<Recorder.Shot>, headerLines: Int) {
    /** 탭을 예약한 프레임 */
    val planned: Recorder.Shot? = shots.lastOrNull { it.tap != null }
    /** 0ms 기준: 탭 시각, 없으면 공을 마지막으로 본 때, 그것도 없으면 노란 원을 마지막으로 본 때 */
    val t0: Double = planned?.tap?.at
        ?: shots.lastOrNull { it.ball != null }?.ts
        ?: shots.lastOrNull { it.raw != null }?.ts
        ?: shots.lastOrNull()?.ts ?: 0.0
    val sel: List<Recorder.Shot>
    /** 탭이 들어간 순간에 가장 가까운 프레임 */
    val tapShot: Recorder.Shot?
    val scale: Float
    val tw: Int
    val th: Int
    val headH = 20 + headerLines * 34
    val rows: Int
    val width: Int
    val height: Int

    init {
        var l = shots.filter { it.ts >= t0 - 0.9 && it.ts <= t0 + 0.35 }
        if (l.isEmpty()) l = shots.takeLast(36)
        if (l.size > MAX_TILES) {
            val k = ceil(l.size / MAX_TILES.toDouble()).toInt()
            l = l.filterIndexed { i, s -> i % k == 0 || s === planned }
        }
        sel = l
        tapShot = if (planned != null) sel.minByOrNull { abs(it.ts - t0) } else null
        val w0 = max(1, sel.maxOfOrNull { it.w } ?: 1)
        val h0 = max(1, sel.maxOfOrNull { it.h } ?: 1)
        scale = (1500f / COLS / w0).coerceIn(1f, 4f)
        tw = (w0 * scale).toInt()
        th = (h0 * scale).toInt()
        rows = max(1, (sel.size + COLS - 1) / COLS)
        width = COLS * (tw + PAD) + PAD
        height = headH + rows * (th + LAB + PAD) + PAD
    }

    /** i번째 칸 그림의 왼쪽 위 */
    fun tileX(i: Int) = PAD + (i % COLS) * (tw + PAD).toFloat()
    fun tileY(i: Int) = headH + (i / COLS) * (th + LAB + PAD).toFloat() + LAB

    /** 프레임 좌표 → 그림 좌표 */
    fun sx(i: Int, s: Recorder.Shot, x: Float) = tileX(i) + (x - s.ox) / s.sc * scale
    fun sy(i: Int, s: Recorder.Shot, y: Float) = tileY(i) + (y - s.oy) / s.sc * scale
    fun sr(s: Recorder.Shot, r: Float) = max(2f, r / s.sc * scale)

    fun label(s: Recorder.Shot): String {
        val ms = ((s.ts - t0) * 1000).toInt()
        var t = (if (ms > 0) "+" else "") + "${ms}ms"
        s.ball?.let { t += "  지름${(it.r * 2).toInt()}" + (if (s.blocked) " 막힘" else "") }
        if (s.tap != null) t += "  예약"
        if (s === tapShot) t += "  ●탭"
        return t
    }

    companion object {
        const val COLS = 6
        const val MAX_TILES = 48
        const val LAB = 34
        const val PAD = 6
    }
}
