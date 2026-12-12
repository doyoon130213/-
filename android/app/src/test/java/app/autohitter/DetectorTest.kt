package app.autohitter

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.random.Random

class DetectorTest {
    private val w = 400
    private val h = 300

    /** 0xAABBGGRR 형식 픽셀 */
    private fun rgba(r: Int, g: Int, b: Int) = (255 shl 24) or (b shl 16) or (g shl 8) or r

    private fun frame(bx: Double, by: Double, br: Double, rnd: Random): IntArray {
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val n = rnd.nextInt(30)
            px[y * w + x] = rgba(20 + n, 90 + n, 40 + n) // 잡음 섞인 잔디색
        }
        // 화면 구석의 공처럼 생기지 않은 흰 막대 (걸러져야 함)
        for (y in 10 until 14) for (x in 10 until 200) px[y * w + x] = rgba(255, 255, 255)
        val r2 = br * br
        for (y in (by - br).toInt()..(by + br).toInt()) for (x in (bx - br).toInt()..(bx + br).toInt()) {
            if (x !in 0 until w || y !in 0 until h) continue
            if ((x - bx) * (x - bx) + (y - by) * (y - by) <= r2) px[y * w + x] = rgba(250, 250, 245)
        }
        return px
    }

    private val colorParams = DetectParams(false, 0xFFFFFF, 30, 30, 6f, 60f)

    @Test
    fun findsBallByColor() {
        val d = Detector()
        val b = d.detect(frame(220.0, 150.0, 10.0, Random(1)), w, 0, 0, w, h, colorParams, null)
        assertNotNull(b)
        assertEquals(220f, b!!.x, 1f)
        assertEquals(150f, b.y, 1f)
        assertEquals(10f, b.r, 1.5f)
    }

    @Test
    fun ignoresBallOutsideRegion() {
        val d = Detector()
        val b = d.detect(frame(350.0, 150.0, 10.0, Random(1)), w, 0, 0, 300, h, colorParams, null)
        assertNull(b)
    }

    @Test
    fun findsBallByMotion() {
        val d = Detector()
        val p = colorParams.copy(motion = true, motionThresh = 40)
        assertNull(d.detect(frame(-100.0, 150.0, 10.0, Random(2)), w, 0, 0, w, h, p, null)) // 공 없는 배경 만들기
        val b = d.detect(frame(200.0, 120.0, 10.0, Random(3)), w, 0, 0, w, h, p, null)
        assertNotNull(b)
        assertEquals(200f, b!!.x, 1.5f)
        assertEquals(120f, b.y, 1.5f)
    }

    /** 일정한 속도로 날아오는 공: 30fps 프레임으로 도착 시각을 맞히는지 */
    @Test
    fun predictsStraightArrival() {
        val d = Detector()
        val tr = Tracker()
        val speed = 600.0 // px/s
        val hitX = 100.0
        val arrive = (380.0 - hitX) / speed
        var t = 0.0
        val rnd = Random(4)
        var pred: Double? = null
        while (t < arrive - 0.06) {
            val bx = 380.0 - speed * t
            tr.add(t, d.detect(frame(bx, 150.0, 10.0, rnd), w, 0, 0, w, h, colorParams, tr.last()))
            pred = tr.predictHit(hitX, 150.0, 30.0, curve = true)
            t += 1.0 / 30 + rnd.nextDouble(-0.004, 0.004) // 프레임 간격 흔들림
        }
        assertNotNull(pred)
        assertEquals(arrive, pred!!, 0.008)
    }

    /** 포물선으로 날아오는 공 */
    @Test
    fun predictsArcArrival() {
        val d = Detector()
        val tr = Tracker()
        val dur = 0.8
        fun pos(t: Double): Pair<Double, Double> {
            val p = t / dur
            return Pair(380 - 300 * p, 200 - 150 * 4 * p * (1 - p) + 20 * p)
        }
        val (hx, hy) = pos(dur)
        var t = 0.0
        var pred: Double? = null
        while (t < dur - 0.07) {
            val (x, y) = pos(t)
            tr.add(t, d.detect(frame(x, y, 9.0, Random(t.hashCode())), w, 0, 0, w, h, colorParams, tr.last()))
            pred = tr.predictHit(hx, hy, 25.0, curve = true)
            t += 1.0 / 30
        }
        assertNotNull(pred)
        assertEquals(dur, pred!!, 0.012)
    }

    @Test
    fun missesWhenBallPassesFarAway() {
        val tr = Tracker()
        for (i in 0 until 6) tr.add(i / 30.0, Ball((380 - 20 * i).toFloat(), 50f, 8f))
        assertNull(tr.predictHit(100.0, 250.0, 30.0, curve = false))
    }

    @Test
    fun ignoresStillObject() {
        val tr = Tracker()
        for (i in 0 until 6) tr.add(i / 30.0, Ball(100f, 150f, 8f))
        assertNull(tr.predictHit(100.0, 150.0, 30.0, curve = false))
    }

    @Test
    fun measuresTappedBall() {
        val px = frame(200.0, 150.0, 12.0, Random(5))
        val b = Px.measureBlob(px, w, w, h, 203, 148, 40, 100)
        assertNotNull(b)
        assertEquals(200f, b!!.x, 1f)
        assertEquals(12f, b.r, 1.5f)
        assertEquals(0xFAFAF5, Px.avgColor(px, w, w, h, 200, 150))
        // 잔디(배경)를 누르면 너무 커서 null
        assertNull(Px.measureBlob(px, w, w, h, 50, 250, 40, 60))
    }

    @Test
    fun learnsBallFromMotion() {
        val d = Detector()
        val learner = BallLearner(minSpeed = 80.0)
        val p = DetectParams(true, 0, 0, 30, 4f, 90f)
        val rnd = Random(6)
        d.detect(frame(-100.0, 150.0, 10.0, rnd), w, 0, 0, w, h, p, null) // 배경
        var res: Pair<Int, Float>? = null
        var t = 0.0
        while (res == null && t < 1.0) {
            t += 1.0 / 30
            val px = frame(380 - 500 * t, 150.0, 10.0, rnd)
            val b = d.detect(px, w, 0, 0, w, h, p, null)
            val c = if (b != null) Px.avgColor(px, w, w, h, b.x.toInt(), b.y.toInt()) else 0
            res = learner.add(t, b, c)
        }
        assertNotNull(res)
        assertEquals(0xFAFAF5, res!!.first)
        assertEquals(20f, res.second, 3f)
    }

    @Test
    fun predictsSizeArrival() {
        // 원근: 거리 z(t) = 18 - 30t (m), 반지름 = 60/z. 지름 30px(반지름 15)이 되는 때 z=4 → t=14/30
        val tr = Tracker()
        for (i in 0 until 10) {
            val t = i / 60.0
            tr.add(t, Ball(200f, 150f, (60 / (18 - 30 * t)).toFloat()))
        }
        assertEquals(14 / 30.0, tr.predictSize(30.0)!!, 0.005)
    }

    /** 이 게임처럼: 멀리서 다가오며 커지는 흰 공 + 움직이는 흰 유니폼 + 가만히 있는 흰 선 */
    private fun pitchFrame(t: Double, rnd: Random): Pair<IntArray, Double> {
        val px = IntArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            val n = rnd.nextInt(12)
            px[y * w + x] = rgba(25 + n, 40 + n, 90 + n) // 남색 관중석 벽
        }
        // 가만히 있는 흰 스트라이크 존 선
        for (y in 40 until 260) { px[y * w + 120] = rgba(255, 255, 255); px[y * w + 280] = rgba(255, 255, 255) }
        for (x in 120..280) { px[40 * w + x] = rgba(255, 255, 255); px[260 * w + x] = rgba(255, 255, 255) }
        // 투수 유니폼: 밝은 회색 덩어리가 팔을 휘두르듯 움직인다
        val ux = 180 + (40 * kotlin.math.sin(t * 9)).toInt()
        for (y in 150 until 230) for (x in ux until ux + 45) px[y * w + x] = rgba(225, 225, 228)
        // 공: z = 18 - 30t, 반지름 = 60/z, 조금씩 오른쪽 위로 이동
        val z = 18 - 30 * t
        val r = 60 / z
        val bx = 200 + 40 * t
        val by = 170 - 60 * t
        if (t > 0) for (y in (by - r).toInt()..(by + r).toInt() + 1) for (x in (bx - r).toInt()..(bx + r).toInt() + 1) {
            if (x !in 0 until w || y !in 0 until h) continue
            if ((x - bx) * (x - bx) + (y - by) * (y - by) <= r * r) px[y * w + x] = rgba(252, 252, 250)
        }
        return Pair(px, r)
    }

    @Test
    fun tracksApproachingBallAmongMovingUniform() {
        val d = Detector()
        val tr = Tracker()
        val p = DetectParams(false, 0xFCFCFA, 20, 30, 3f, 60f, moveOnly = true)
        val rnd = Random(7)
        d.detect(pitchFrame(-1.0, rnd).first, w, 0, 0, w, h, p, null)
        // 지름 28px(반지름 14)이 되는 때: z = 60/14 → t = (18 - 60/14)/30
        val arrive = (18 - 60.0 / 14) / 30
        var t = 1.0 / 30
        var pred: Double? = null
        var found = 0
        while (t < arrive - 0.05) {
            val (px, _) = pitchFrame(t, rnd)
            val b = d.detect(px, w, 0, 0, w, h, p, tr.last())
            if (b != null) {
                found++
                // 공이 아닌 유니폼이나 선을 잡으면 안 된다
                assertEquals(200 + 40 * t, b.x.toDouble(), 2.0)
            }
            tr.add(t, b)
            pred = tr.predictSize(28.0)
            t += 1.0 / 30
        }
        assertTrue(found >= 8)
        assertNotNull(pred)
        assertEquals(arrive, pred!!, 0.02)
    }

    @Test
    fun learnsApproachingBall() {
        val d = Detector()
        val learner = BallLearner(minSpeed = 1000.0) // 옆으로는 거의 안 움직이는 공
        val p = DetectParams(true, 0, 0, 30, 3f, 80f, preferRound = true, brightOnly = true)
        val rnd = Random(8)
        d.detect(pitchFrame(-1.0, rnd).first, w, 0, 0, w, h, p, null)
        var res: Pair<Int, Float>? = null
        var t = 0.0
        while (res == null && t < 0.5) {
            t += 1.0 / 30
            val (px, _) = pitchFrame(t, rnd)
            val b = d.detect(px, w, 0, 0, w, h, p, learner.last())
            val c = if (b != null) Px.avgColor(px, w, w, h, b.x.toInt(), b.y.toInt()) else 0
            res = learner.add(t, b, c)
        }
        assertNotNull(res)
        assertEquals(0xFCFCFA, res!!.first)
    }

    /** 3D로 곧게 날아오는 공을 원근 투영한 화면 위치·크기 */
    private fun proj(t: Double): Triple<Double, Double, Double> {
        val z = 18.4 - 32 * t          // 거리(m), 시속 115km
        val x = 0.3 - 0.5 * t          // 좌우(m)
        val yy = 1.8 - 1.6 * t + 2.5 * t * t // 높이(m, 살짝 떨어짐)
        val f = 780.0 // 홈플레이트에서 반지름 약 12px (게임 화면과 비슷)
        return Triple(200 + f * x / z, 200 - f * (yy - 1.0) / z, f * 0.037 / z)
    }

    @Test
    fun predictsPerspectiveArrivalAtMarker() {
        // 홈플레이트(z = 2.4m)를 지나는 때와 그때 화면 위치(노란 원 자리)
        val arrive = (18.4 - 2.4) / 32
        val (mx, my, _) = proj(arrive)
        val tr = Tracker(keep = 10)
        val rnd = Random(9)
        var t = 0.05
        var pred: Double? = null
        while (t < arrive - 0.06) {
            val (x, y, r) = proj(t)
            // 측정 잡음: 위치 ±0.5px, 반지름 ±0.5px (작은 공은 크기 재기가 거칠다)
            tr.add(t, Ball((x + rnd.nextDouble(-0.5, 0.5)).toFloat(), (y + rnd.nextDouble(-0.5, 0.5)).toFloat(),
                (r + rnd.nextDouble(-0.5, 0.5)).coerceAtLeast(1.0).toFloat()))
            pred = tr.predictHitPersp(mx, my, 30.0, curve = true)
            t += 1.0 / 30
        }
        assertNotNull(pred)
        assertEquals(arrive, pred!!, 0.015)
    }

    /** 게임 전체 흐름: 노란 원이 먼저 뜨고 → 공이 원근으로 다가오는 화면을 실제로 그려서 인식·예측 */
    @Test
    fun fullPitchWithYellowMarker() {
        val W = 400; val H = 400
        // 이 화면에 맞춘 원근 투영: 홈플레이트에서 (210, 200), 반지름 약 7.7px
        fun proj(t: Double): Triple<Double, Double, Double> {
            val z = 18.4 - 32 * t
            val x = 0.3 - 0.5 * t
            val yy = 1.8 - 1.6 * t + 2.5 * t * t
            return Triple(200 + 500 * x / z, 330 - 500 * (yy - 1.0) / z, 500 * 0.037 / z)
        }
        fun draw(t: Double, withBall: Boolean, withMarker: Boolean, rnd: Random): IntArray {
            val px = IntArray(W * H)
            for (k in px.indices) { val n = rnd.nextInt(10); px[k] = rgba(20 + n, 33 + n, 80 + n) }
            // 투수 유니폼(움직임)
            val ux = 170 + (30 * kotlin.math.sin(t * 8)).toInt()
            for (y in 190 until 300) for (x in ux until ux + 50) px[y * W + x] = rgba(222, 222, 226)
            val arrive = 16.0 / 32
            if (withMarker) { // 반투명 노란 원 (공이 들어올 자리)
                val (mx, my, _) = proj(arrive)
                for (y in 0 until H) for (x in 0 until W) if ((x - mx) * (x - mx) + (y - my) * (y - my) <= 30.0 * 30) {
                    px[y * W + x] = rgba(200, 170, 55)
                }
            }
            if (withBall) {
                val (bx, by, r) = proj(t)
                for (y in (by - r - 1).toInt()..(by + r + 1).toInt()) for (x in (bx - r - 1).toInt()..(bx + r + 1).toInt()) {
                    if (x !in 0 until W || y !in 0 until H) continue
                    if ((x - bx) * (x - bx) + (y - by) * (y - by) <= r * r) px[y * W + x] = rgba(254, 254, 252)
                }
            }
            return px
        }
        val arrive = 16.0 / 32
        val (mx, my, _) = proj(arrive)
        val rnd = Random(10)
        val det = Detector()
        val tr = Tracker(keep = 10)
        val p = DetectParams(false, 0xFEFEFC, 24, 30, 3f, 80f, moveOnly = true, preferRound = true, brightOnly = true)
        // 투구 전: 노란 원이 보인다
        val pre = draw(-0.5, false, true, rnd)
        val mk = det.findMarker(pre, W, 0, 0, W, H, 10f, 400f)
        assertNotNull(mk)
        assertEquals(mx, mk!!.x.toDouble(), 2.0)
        assertEquals(my, mk.y.toDouble(), 2.0)
        det.detect(pre, W, 0, 0, W, H, p, null)
        // 투구: 노란 원은 사라지고 공이 날아온다 (30fps)
        var t = 0.02
        var pred: Double? = null
        while (t < arrive - 1.5 / 30) {
            val px = draw(t, true, false, rnd)
            val b = det.detect(px, W, 0, 0, W, H, p, tr.last())
            tr.add(t, b)
            pred = tr.predictHitPersp(mk.x.toDouble(), mk.y.toDouble(), max(mk.r * 1.5f, 40f).toDouble(), true)
            t += 1.0 / 30
        }
        assertNotNull(pred)
        assertEquals(arrive, pred!!, 0.02)
    }

    /**
     * 잔상으로 길쭉해진 흰 공이 다가오고, 그 옆에서 흰 유니폼(사각형)이 크기를 바꾸며 움직인다.
     * 엔진은 공이 도착 크기가 되는 순간에 한 번만 탭해야 한다.
     */
    @Test
    fun engineHitsBlurredApproachingBall() {
        val w = 300; val h = 400
        val arrive = 1.0 + 0.45
        val cfg = EngineCfg(
            find = FindParams(FindParams.WHITE, 0xFFFFFF, 40, 30, 3f, 60f),
            sizeMode = true, targetD = 40f, hitX = 150f, hitY = 200f, radius = 100f,
            useMarker = true, tapMarker = true, curve = true, offset = 0.0, cooldown = 0.8, unit = 300f,
        )
        fun ball(t: Double): DoubleArray? {
            val k = (t - 1.0) / 0.45
            if (k < 0) return null
            val z = 7.0 - 6.0 * k
            if (z < 0.6) return null
            val x = 60.0 * 7 + (-30.0 - 60.0 * 7) * k
            val y = -40.0 * 7 + (20.0 + 40.0 * 7) * k
            return doubleArrayOf(150 + x / z, 200 + y / z, 20 / z)
        }
        for (fps in listOf(20.0, 30.0, 60.0)) {
            val eng = Engine()
            val taps = ArrayList<Double>()
            var t = 0.0
            while (t < 2.5) {
                val px = IntArray(w * h) { 0xFF302820.toInt() }
                // 유니폼: 크기와 위치가 바뀌는 흰 사각형
                val uw = (30 + 20 * kotlin.math.sin(t * 7)).toInt(); val ux = 40 + (t * 30).toInt()
                for (y in 250 until 330) for (x in ux until ux + uw) px[y * w + x] = 0xFFE6E6E6.toInt()
                // 공: 직전 1/60초 동안의 위치를 겹쳐 그린다(잔상)
                for (q in 0 until 5) {
                    val b = ball(t - q / 240.0) ?: continue
                    for (y in (b[1] - b[2]).toInt()..(b[1] + b[2]).toInt()) for (x in (b[0] - b[2]).toInt()..(b[0] + b[2]).toInt()) {
                        if (x !in 0 until w || y !in 0 until h) continue
                        if ((x - b[0]) * (x - b[0]) + (y - b[1]) * (y - b[1]) <= b[2] * b[2]) px[y * w + x] = 0xFFFAFAFA.toInt()
                    }
                }
                eng.frame(px, w, 0, 0, w, h, t, t + 0.01, cfg, true)?.let { taps.add(it.at) }
                t += 1 / fps
            }
            assertEquals("fps=$fps taps=$taps", 1, taps.size)
            assertEquals("fps=$fps", arrive, taps[0], 0.03)
        }
    }

    /** flights = 공마다 엔진이 잰 '던진 뒤 도착까지 걸린 시간'(초, 0 = 못 잼) */
    private class GhostRun(val taps: List<TapPlan>, val eng: Engine, val rec: Recorder, val flights: List<Double>)

    /**
     * 노란 원(유령 공)이 투구 전에 도착 자리에 뜨고, 공을 던지면 사라지는 장면 3개를 엔진에 넣는다.
     * breakX: 변화구처럼 마지막에 옆으로 휘는 양(px). 공은 처음엔 노란 원에서 그만큼 비껴간 곳을 향해 온다.
     * green: 이 번호의 공은 볼(초록 원). fake: 원이 떠 있는 동안(던지기 전) 다가오는 공처럼 커지는 하얀 것을 그린다.
     * after: 공이 지나간 뒤 이 시각(장면 안 시각)부터 0.25초 동안 제자리에서 공처럼 커지다 사라지는 하얀 것을 그린다.
     * zone: 흰 네모(스트라이크 존)를 안다고 엔진에 알려 준다. blob: 늘 같은 자리에 있는 작은 초록 무늬(전광판 글자 같은 것)를 그린다.
     * rounds: 공 3개를 이만큼 되풀이한다(k번째 공은 GHOST_PITCHES[k % 3]).
     * leg: 이 번호의 공은 던질 때 도착 자리 옆에서 투수 다리 같은 하얀 것이 드러나 커지는데, 커지는 빠르기가 금방 준다.
     * flash: 이 번호의 공은 던지기 바로 전 한 장에만 공 출발점 옆에서 하얀 조각이 반짝인다.
     * ghostLag: 노란 원이 공을 던지고도 이만큼(초) 더 떠 있다가 사라진다(엔진은 원이 사라진 때를 던진 때로 본다). lagOnly: 이 번호의 공만(없으면 모두).
     * emDur, occ0: 공이 손에서 나올 때 처음 emDur초 동안 실제보다 작게 보인다(던진 순간 occ0배에서 차츰 제 크기로, 손에 가려진 것처럼).
     * engine: 이어서 쓸 엔진(앞 시험의 상태를 이어받을 때).
     */
    private fun runGhostPitches(
        offset: Double, fps: Double, breakX: Double = 0.0,
        green: Set<Int> = emptySet(), takeBalls: Boolean = false, fake: Boolean = false, after: Double = -1.0,
        zone: Zone? = null, blob: Boolean = false, noCircle: Set<Int> = emptySet(), noBall: Set<Int> = emptySet(),
        clutter: Int = 0, ballColor: ((Double) -> Int)? = null, redTint: Boolean = false, blobAtArrival: Boolean = false,
        blobGrow: Double = 0.12, decel: Double = 0.0, flight: Double = 0.45, rounds: Int = 1, bodyFrom: Int = -1,
        leg: Set<Int> = emptySet(), flash: Set<Int> = emptySet(), ghostLag: Double = 0.0, emDur: Double = 0.0, occ0: Double = 1.0,
        engine: Engine? = null, lagOnly: Set<Int>? = null,
    ): GhostRun {
        val w = 300; val h = 400
        val cfg = EngineCfg(
            find = FindParams(FindParams.WHITE, 0xFFFFFF, 40, 30, 3f, 70f),
            sizeMode = true, targetD = 40f, hitX = 150f, hitY = 200f, radius = 100f,
            useMarker = true, tapMarker = true, curve = true, offset = offset, cooldown = 0.8, unit = 300f,
            takeBalls = takeBalls, zone = zone,
        )
        val eng = engine ?: Engine()
        val rec = Recorder()
        val taps = ArrayList<TapPlan>()
        val flights = ArrayList<Double>()
        var t = 0.0
        var lastK = 0
        while (t < GHOST_CYC * GHOST_PITCHES.size * rounds) {
            val k = (t / GHOST_CYC).toInt()
            if (k != lastK) { flights.add(eng.lastFlight); lastK = k }
            val (ax, ay, ar) = GHOST_PITCHES[k % GHOST_PITCHES.size]
            val lt = t - k * GHOST_CYC
            val px = IntArray(w * h) { 0xFF302820.toInt() }
            fun disk(cx: Double, cy: Double, r: Double, c: Int) {
                for (y in (cy - r).toInt()..(cy + r).toInt()) for (x in (cx - r).toInt()..(cx + r).toInt()) {
                    if (x !in 0 until w || y !in 0 until h) continue
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) px[y * w + x] = c
                }
            }
            // 노란 원(0xAABBGGRR = R E0, G BC, B 2A), 볼이면 초록 원(R 40, G D0, B 50)
            val ghostCol = if (k in green) GREEN_GHOST else 0xFF2ABCE0.toInt()
            val lag = if (lagOnly == null || k in lagOnly) ghostLag else 0.0
            if (!redTint && lt in 0.3..(1.0 + lag) && k !in noCircle) disk(ax, ay, ar, ghostCol)
            if (blob) disk(270.0, 30.0, 8.0, GREEN_GHOST)
            // 던지기 전에 원근으로 커지며 다가오는 하얀 것(투수 몸 등): 원이 떠 있으니 공이 아니다
            if (fake && lt in 0.35..0.95) {
                val z = 7.0 - 6.0 * (lt - 0.35) / 0.6
                val f = (7.0 / z - 1) / 6.0
                disk(60.0 + 30 * f, 330.0 - 30 * f, 20.0 / z, 0xFFFAFAFA.toInt())
            }
            // 친 뒤(쉬는 시간)에 제자리에서 커지다 사라지는 하얀 것(공 뒤의 배경 변화 등)
            if (after >= 0 && lt in after..(after + 0.25)) {
                val q = (lt - after) / 0.25
                disk(240.0, 120.0, 1.0 / (1.0 / 5 - (1.0 / 5 - 1.0 / 8.5) * q), 0xFFFAFAFA.toInt())
            }
            // 던진 직후(1.0초부터 blobGrow초 동안) 공이 도착할 자리(노란 원이 있던 곳 바로 옆)에서 하얀 것이 빠르게 커지다 사라진다
            // (노란 원이 사라지며 드러난 투수 몸·다리가 움직이는 것 같은 것). 그렇게 빨리 도착 크기 쪽으로 커지는 공은 없다.
            if (blobAtArrival && lt in 1.0..1.0 + blobGrow) {
                val q = (lt - 1.0) / blobGrow
                disk(ax + ar * 0.9, ay - ar * 0.3, 1.0 / (1.0 / 5 - (1.0 / 5 - 1.0 / 10) * q), 0xFFFAFAFA.toInt())
            }
            // 던질 때(1.0초부터 0.3초 동안) 도착 자리 옆에서 투수 다리 같은 하얀 것이 드러나 커진다.
            // 처음엔 공보다 빠르게 커지다가 커지는 빠르기가 금방 줄어(반지름이 도착 공의 1.4배 쪽으로 다가감) 천천히 옆으로 움직인다.
            if (k in leg && lt in 1.0..1.3) {
                val q = lt - 1.0
                disk(ax + ar * 1.3 + 20 * q, ay + ar * 0.2, ar * (1.4 - 1.0 * kotlin.math.exp(-q / 0.06)), 0xFFFAFAFA.toInt())
            }
            // 던지기 바로 전 한 장에만 공 출발점 옆에서 하얀 조각이 반짝인다(투수 손·유니폼 같은 것)
            if (k in flash && lt > 1.0 - 1.5 / fps && lt < 1.0 - 0.5 / fps) disk(134.0, 134.0, 5.0, 0xFFFAFAFA.toInt())
            // 공을 던지는 동안(0.95~1.3초) 투수 몸 조각처럼 작고 하얀 것들이 공 출발점 둘레에서 매 장 자리를 바꾸며 깜빡인다
            if (clutter > 0 && lt in 0.95..1.3) {
                val cr = Random((t * 1000).toLong())
                for (q in 0 until clutter) disk(90.0 + cr.nextDouble() * 120, 60.0 + cr.nextDouble() * 120, 2.0 + cr.nextDouble() * 1.5, 0xFFFAFAFA.toInt())
            }
            // 던진 뒤(1.12초부터) 공이 도착할 자리 바로 옆에서 투수 몸 같은 하얀 것이 생겨 0.15초 동안 공처럼 커지다가 그대로 있다
            // (bodyFrom번째 공부터). 느린 공은 이때 아직 멀리 작게 있다.
            if (bodyFrom >= 0 && k >= bodyFrom && lt in 1.12..(1.0 + flight)) {
                val q = ((lt - 1.12) / 0.15).coerceAtMost(1.0)
                disk(ax + ar * 0.8, ay + ar * 0.2, ar / (5.0 - (5.0 - 1 / 0.45) * q), 0xFFFAFAFA.toInt())
            }
            // 공: 1.0초에 (150, 120)에서 출발해 1.0 + flight초에 (ax, ay)에 반지름 ar로 도착(원근).
            // decel: 날아오며 느려지는 정도(처음 빠르기 1 + decel, 도착할 때 1 - decel. 변화구)
            val s = (lt - 1.0) / flight
            if (s >= 0 && k !in noBall) {
                val z = 7.0 - 6.0 * s * (1 + decel * (1 - s))
                if (z > 0.6) {
                    val x0 = 150.0; val y0 = 120.0
                    val f = (7.0 / z - 1) / 6.0
                    val bx = x0 + (ax - breakX - x0) * f + breakX * f * s * s * s
                    val by = y0 + (ay - y0) * f
                    val el = lt - 1.0
                    val br = ar / z * (if (el < emDur) occ0 + (1 - occ0) * el / emDur else 1.0)
                    if (ballColor == null) disk(bx, by, br, 0xFFFAFAFA.toInt())
                    else for (y in (by - br).toInt()..(by + br).toInt()) for (x in (bx - br).toInt()..(bx + br).toInt()) {
                        if (x !in 0 until w || y !in 0 until h) continue
                        val d = kotlin.math.hypot(x - bx, y - by) / br
                        if (d <= 1) px[y * w + x] = ballColor(d)
                    }
                }
            }
            // 빨간 반투명 막(특별 공 때 게임이 스트라이크 존 둘레에 덮는다): 실제 화면(305435f3)에서 잰 색 바뀜을 직선으로 줄인 것.
            // 빨강은 밝게 들뜨고 초록·파랑은 고르게 어두워진다. 원은 막 위에 그려진다(사진의 구종 배지처럼).
            if (redTint) for (i in px.indices) {
                val v = px[i]
                px[i] = rgba(132 + 39 * (v and 255) / 100, 4 + 72 * ((v shr 8) and 255) / 100, 8 + 67 * ((v shr 16) and 255) / 100)
            }
            if (redTint && lt in 0.3..(1.0 + lag) && k !in noCircle) disk(ax, ay, ar, ghostCol)
            val plan = eng.frame(px, w, 0, 0, w, h, t, t + 0.01, cfg, true)
            plan?.let { taps.add(it) }
            rec.add(px, w, 0, 0, w, h, t, eng, plan, cfg.targetD / 2f)
            t += 1 / fps
        }
        flights.add(eng.lastFlight)
        return GhostRun(taps, eng, rec, flights)
    }

    /**
     * 코스마다 도착 크기가 다르다: 투구 전에 노란 원(유령 공)이 도착 자리에 뜨고, 공을 던지면 사라진다.
     * 엔진은 공이 그 자리에 오는 순간 노란 원 자리를 탭해야 한다.
     */
    @Test
    fun engineUsesYellowGhostPerPitch() {
        val (taps, eng, rec) = runGhostPitches(0.0, 30.0).let { Triple(it.taps, it.eng, it.rec) }
        assertEquals("taps=$taps", GHOST_PITCHES.size, taps.size)
        for ((i, tp) in taps.withIndex()) {
            val (ax, ay, _) = GHOST_PITCHES[i]
            assertEquals("pitch $i ${tp.how}", i * GHOST_CYC + 1.45, tp.at, 0.02)
            assertEquals(ax, tp.x.toDouble(), 2.0)
            assertEquals(ay, tp.y.toDouble(), 2.0)
        }
        assertTrue(eng.sizes.size >= 3)
        // 기록: 마지막 공이 탭과 함께 남아 있어야 한다
        val last = rec.last
        assertTrue("record", last != null && last.any { it.tap != null })
        val pl = SheetPlan(last!!, 4)
        // (마지막 공은 0.6초 조용해진 뒤에 남으므로 시험 끝의 공이 아니라 그 앞 공일 수 있다)
        assertTrue(pl.tapShot != null && taps.any { abs(pl.tapShot!!.ts - it.at) < 0.05 })
        // 배운 크기는 저장했다 다시 읽어도 같다
        val m2 = SizeMap(); m2.decode(eng.sizes.encode())
        assertEquals(eng.sizes.size, m2.size)
        assertEquals(eng.sizes.ratio()!!, m2.ratio()!!, 0.01)
    }

    /** 게임은 공이 도착하기 150ms 전에 눌러야 맞는다: 그만큼 일찍 예측해서 쳐야 한다(30·60fps). */
    @Test
    fun engineTapsEarlyWithLargeOffset() {
        for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.15, fps).taps
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 변화구(슬라이더): 공이 처음엔 노란 원 옆을 향해 곧게 오다가 마지막에 휘어 노란 원에 들어온다.
     * 궤적만 이어 보면 노란 원을 비껴가지만, 크기(깊이)로 제때 쳐야 한다(+150ms, 30·60fps).
     * (예전에는 궤적이 노란 원을 지날 때까지 기다리다 40~80ms 늦게 쳤다)
     */
    @Test
    fun engineHitsLateBreakingBall() {
        for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.15, fps, breakX = 45.0).taps
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.04)
            }
        }
    }

    /**
     * 공을 던질 때 투수 몸이 움직여 공만 한 하얀 조각이 여러 개 생겨도, 공을 놓치지 않고 제때 친다.
     * 흰 공도, 가운데만 하얗고 둘레가 파르스름한 특별 공(플래티넘)이나 회색 특별 공(실버)도.
     * (예전에는 한 장에서 공 후보를 8개까지만 남겨, 하얀 조각들에 밀려 공을 늦게 알아채 늦게 치거나 못 쳤다)
     */
    @Test
    fun engineHitsBallThroughReleaseClutter() {
        val platinum = { d: Double -> if (d < 0.35) rgba(235, 240, 255) else rgba(120, 170, 245) }
        val silver = { d: Double -> if (d < 0.3) rgba(215, 215, 218) else rgba(165, 165, 168) }
        for ((name, col) in listOf("흰 공" to null, "플래티넘" to platinum, "실버" to silver)) for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.15, fps, clutter = 12, ballColor = col).taps
            assertEquals("$name fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("$name fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 빨간 반투명 막이 덮인 채로 공이 날아와도 제때 친다: 막에 물든 흰 공은 초록·파랑이 줄어 '하얀 색'이 아니게 된다.
     * 조금 어두운 흰 공(240), 밝은 회색 실버 공(가운데 230, 둘레 205)으로 본다.
     * (예전에는 막에 물든 공을 공 색으로 보지 않아 아예 못 찾았다)
     */
    @Test
    fun engineHitsBallUnderRedOverlay() {
        val dimWhite = { _: Double -> rgba(240, 240, 240) }
        val silver = { d: Double -> if (d < 0.5) rgba(230, 230, 232) else rgba(205, 205, 208) }
        for ((name, col) in listOf("어두운 흰 공" to dimWhite, "실버" to silver)) for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.15, fps, ballColor = col, redTint = true).taps
            assertEquals("$name fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("$name fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 던진 직후 공이 도착할 자리에서 하얀 것이 빠르게 커져도(투수 몸 등) 그것을 공으로 보고 일찍 치지 않는다:
     * 그대로 이어 보면 던진 뒤 0.2초 만에 도착하는 셈인데, 그렇게 빠른 공은 없다(시속 240km가 넘는다).
     */
    @Test
    fun engineIgnoresFastGrowingBlobAtArrival() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, blobAtArrival = true)
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 위와 같은데 조금 덜 빠르게(0.155초 동안) 커지는 것: 그대로 이어 보면 던진 뒤 0.27초쯤에 노란 원의 두 배가 되는 셈이다.
     * 이것도 공일 수 없다(도착까지 0.28초가 안 걸리면 시속 210km가 넘는다).
     * (시뮬레이션에서 던질 때 나타난 투수 다리를 공으로 보고 0.25초 일찍 친 일이 있었다: 두 배까지 0.26초로 나왔다)
     */
    @Test
    fun engineIgnoresQuickGrowingBlobAtArrival() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, blobAtArrival = true, blobGrow = 0.155)
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 느린 변화구(던진 뒤 0.85초에 도착, 날아오며 조금 느려지고 옆으로 꺾임)도 제때 친다.
     */
    @Test
    fun engineHitsSlowBreakingBall() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, flight = 0.85, decel = 0.12, breakX = 30.0)
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.85 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 던질 때 도착 자리 옆에서 투수 다리 같은 하얀 것이 드러나 커져도 공으로 보지 않는다(원이 뜰 때도, 안 뜰 때도).
     * 다리는 처음엔 공보다 빠르게 커지지만 커지는 빠르기가 금방 줄어서, 한두 장 뒤에는 '너무 빨리 커짐' 기준을 통과한다.
     * 원을 못 봐 던진 순간을 모를 때는 그 기준이 아예 없다.
     * (이 기준이 없을 때는 원이 안 뜬 60fps 공에서 다리를 공으로 보고 0.22초 일찍 쳤다)
     * 2바퀴째 공 3개는 원이 안 뜬다(1바퀴째 배운 크기로 친다).
     */
    @Test
    fun engineIgnoresLegWithFadingGrowth() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, rounds = 2, noCircle = setOf(3, 4, 5), leg = (0..5).toSet())
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", 6, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 느린 공이 아직 멀리 작게 있을 때, 도착 자리 바로 옆에서 투수 몸 같은 하얀 것이 공처럼 커진다.
     * 공은 투수 손(처음 공들로 배운 자리)에서 작게 나오므로, 손에서 먼 곳에 작게 생긴 것은 공이 아니다.
     * (시뮬레이션에서 느린 커브일 때 이런 것을 공으로 보고 0.3~0.5초 일찍 친 일이 있었다)
     * 처음 세 공으로 손 자리를 배운 뒤, 다음 세 공에 하얀 것이 나온다.
     */
    @Test
    fun engineIgnoresBodyBlobWhileSlowBallFar() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, flight = 0.85, rounds = 2, bodyFrom = GHOST_PITCHES.size)
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size * 2, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.85 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 노란 원을 못 본 공(던진 때를 모름)에서도 투수 손 자리를 배운다: 처음 보였을 때 도착 크기의 1/5도 안 되게 작았으면 손 가까이다.
     * 처음 세 공은 원이 없고, 다음 세 공(원 있음)에서 느린 공이 멀리 있을 때 도착 자리 옆에 투수 몸 같은 하얀 것이 공처럼 커진다.
     */
    @Test
    fun engineLearnsHandWithoutCircle() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, flight = 0.85, rounds = 2, bodyFrom = GHOST_PITCHES.size, noCircle = setOf(0, 1, 2))
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            val late = taps.filter { it.at > GHOST_CYC * GHOST_PITCHES.size }
            assertEquals("fps=$fps taps=$taps", GHOST_PITCHES.size, late.size)
            for ((j, tp) in late.withIndex()) {
                val i = GHOST_PITCHES.size + j
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.85 - 0.15, tp.at, 0.03)
            }
        }
    }

    /**
     * 원이 안 뜨는 공에서, 던지기 바로 전 공 출발점 옆에서 반짝한 하얀 조각이 공 궤적의 맨 앞 점으로 붙어도 늦게 치지 않는다.
     * (따라가기 시작할 땐 움직임을 몰라 멀리까지 이어 붙인다. 그 점을 버리지 않으면 궤적이 매끄럽지 않다고 보고
     * 그 점이 궤적에서 빠질 때까지 0.08~0.11초 늦게 쳤다)
     */
    @Test
    fun engineIgnoresStrayPointBeforeRelease() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, rounds = 2, noCircle = setOf(3, 4, 5), flash = setOf(3, 4, 5))
            val taps = run.taps
            assertRulesOn(run.eng, "fps=$fps")
            assertEquals("fps=$fps taps=$taps", 6, taps.size)
            for ((i, tp) in taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.45 - 0.15, tp.at, 0.03)
            }
        }
    }

    /** 볼 거르기: 초록 원이 뜬 공은 치지 않는다(끄면 친다). */
    @Test
    fun engineSkipsGreenBalls() {
        for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.0, fps, green = setOf(1), takeBalls = true).taps
            assertEquals("fps=$fps taps=$taps", 2, taps.size)
            assertEquals(0 * GHOST_CYC + 1.45, taps[0].at, 0.02)
            assertEquals(2 * GHOST_CYC + 1.45, taps[1].at, 0.02)
            val all = runGhostPitches(0.0, fps, green = setOf(1), takeBalls = false).taps
            assertEquals("fps=$fps 볼 거르기 끔 taps=$all", 3, all.size)
            assertEquals(1 * GHOST_CYC + 1.45, all[1].at, 0.02)
        }
    }

    /** 초록 원은 초록으로, 노란 원은 노랑으로 찾고, 흐린 초록(잔디)은 원으로 보지 않는다. */
    @Test
    fun findsGreenMarkerButNotGrass() {
        val w = 200; val h = 200
        fun scene(vararg disks: Triple<Double, Double, Pair<Double, Int>>): IntArray {
            val px = IntArray(w * h) { 0xFF302820.toInt() }
            for ((cx, cy, rc) in disks) {
                val (r, c) = rc
                for (y in 0 until h) for (x in 0 until w) if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) px[y * w + x] = c
            }
            return px
        }
        val grass = rgba(117, 150, 93)
        val brightGrass = rgba(162, 190, 142)
        assertNull(Detector().findMarkers(scene(Triple(100.0, 140.0, 30.0 to grass), Triple(50.0, 50.0, 20.0 to brightGrass)), w, 0, 0, w, h, 6f, 200f))
        val g = Detector().findMarkers(scene(Triple(100.0, 140.0, 30.0 to grass), Triple(60.0, 60.0, 20.0 to GREEN_GHOST)), w, 0, 0, w, h, 6f, 200f)
        assertNotNull(g)
        assertTrue(g!!.green && g.solid)
        assertEquals(60.0, g.x.toDouble(), 1.5)
        assertEquals(20.0, g.r.toDouble(), 2.0)
        // 반투명한 큰 초록 원(어두운 배경에 85%)도 초록으로
        val tg = Detector().findMarkers(scene(Triple(100.0, 100.0, 60.0 to rgba(56, 176, 60))), w, 0, 0, w, h, 6f, 200f)
        assertTrue(tg != null && tg.green)
        val y = Detector().findMarkers(scene(Triple(140.0, 60.0, 20.0 to 0xFF2ABCE0.toInt())), w, 0, 0, w, h, 6f, 200f)
        assertTrue(y != null && !y.green && y.solid)
    }

    /**
     * 원(노란/초록)이 떠 있는 동안은 공을 던지기 전이다. 그때 다가오는 공처럼 커지는 것이 있어도 치지 않고,
     * 원이 사라진 뒤 진짜 공은 제때 친다(낮은 코스는 원이 투수 몸에 겹쳐 떠서 이런 착각이 생기기 쉽다).
     */
    @Test
    fun engineWaitsForReleaseWhileMarkerShown() {
        for (fps in listOf(30.0, 60.0)) for (off in listOf(0.0, 0.15)) {
            val taps = runGhostPitches(off, fps, fake = true).taps
            assertEquals("fps=$fps off=$off taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) assertEquals("fps=$fps off=$off pitch $i", i * GHOST_CYC + 1.45 - off, tp.at, 0.03)
        }
    }

    /**
     * 친 뒤 쉬는 시간 동안 공처럼 커지다 사라진 것은 지난 공의 흔적이다.
     * 쉬는 시간이 끝난 뒤에 그 오래된 궤적으로 치면 안 된다(진짜 공은 그대로 다 친다).
     */
    @Test
    fun engineIgnoresStaleTrackAfterCooldown() {
        for (fps in listOf(30.0, 60.0)) for (a in listOf(1.55, 1.6, 1.65, 1.7, 1.75, 1.8)) {
            val taps = runGhostPitches(0.15, fps, after = a).taps
            assertEquals("fps=$fps after=$a taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) assertEquals("fps=$fps after=$a pitch $i", i * GHOST_CYC + 1.30, tp.at, 0.03)
        }
    }

    /** 구속: 진한 원이 사라진 순간(공을 던짐)부터 실제로 도착할 때까지 걸린 시간(0.45초)을 공마다 잰다. */
    @Test
    fun engineMeasuresFlightTime() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps)
            assertEquals("fps=$fps", GHOST_PITCHES.size, run.flights.size)
            for ((i, f) in run.flights.withIndex()) assertEquals("fps=$fps pitch $i", 0.45, f, 0.03)
            assertEquals("fps=$fps", GHOST_PITCHES.size, run.eng.speeds.size)
            assertTrue(run.eng.speedInfo, run.eng.speedInfo.contains("km/h"))
        }
    }

    /**
     * 구속 보정은 칠 때 '탭할 때 예상한 비행 시간'으로 찾으므로, 배울 때도 같은 값으로 배운다.
     * 날아오며 느려지는 공(변화구)은 예상 도착이 일러 예상 비행 시간이 실제보다 짧다. 실제 비행 시간으로 배우면
     * 칠 때는 빠른 공으로 보여 빠른 공의 보정을 받아 오히려 더 일찍 쳤다(시뮬레이션에서 구속 보정을 켜면 변화구가 더 일찍 맞음).
     */
    @Test
    fun speedMapLearnsAtPlannedFlight() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, decel = 0.3, flight = 0.6)
            val pairs = run.eng.speeds.encode().split(';').map { p -> p.split(',').map { it.toDouble() } }
            assertEquals("fps=$fps", GHOST_PITCHES.size, pairs.size)
            for ((i, fe) in pairs.withIndex()) {
                val (f, e) = fe
                assertTrue("fps=$fps pitch $i: 느려지는 공은 예상보다 늦게 온다(e=$e)", e < -0.005)
                // 실제 비행 시간: 도착 크기(노란 원 × 1.25)가 되는 때까지라서 0.6초보다 조금 길다
                assertEquals("fps=$fps pitch $i: 실제 비행 시간 ${run.flights[i]}", 0.62, run.flights[i], 0.04)
                assertEquals("fps=$fps pitch $i: 배운 비행 시간 = 예상 비행 시간(실제 + 예상 - 실제)", run.flights[i] + e, f, 0.002)
            }
        }
    }

    /** 구속별 보정: 빠른 공과 느린 공 사이의 차이만 배우고(전체 평균은 그대로), 엉뚱한 기록 하나에 흔들리지 않는다. */
    @Test
    fun speedMapLearnsSpeedDifferenceOnly() {
        val m = SpeedMap()
        // 느린 공(비행 시간이 길수록)일수록 예측보다 늦게 온다: 예측 - 실제 = 20ms(공통) - 0.1 × (비행 시간 - 0.5)
        val fl = listOf(0.40, 0.42, 0.45, 0.47, 0.50, 0.52, 0.55, 0.58, 0.60, 0.43, 0.48, 0.56)
        for ((i, f) in fl.withIndex()) {
            if (i < SpeedMap.MIN_N) assertEquals("공이 모자라면 보정 안 함", 0.0, m.corr(0.6), 1e-12)
            m.add(f, 0.02 - 0.1 * (f - 0.5) + (if (i % 2 == 0) 0.002 else -0.002))
        }
        val mean = fl.average()
        assertTrue("느린 공은 늦게(${m.corr(0.6)})", m.corr(0.6) < -0.004)
        assertTrue("빠른 공은 일찍(${m.corr(0.4)})", m.corr(0.4) > 0.004)
        assertEquals("평균 구속은 그대로(사용자가 맞춘 타이밍)", 0.0, m.corr(mean), 0.001)
        val before = m.corr(0.6)
        m.add(0.5, 0.09) // 잘못 잰 기록
        assertEquals(before, m.corr(0.6), 0.002)
        val m2 = SpeedMap(); m2.decode(m.encode())
        assertEquals(m.corr(0.6), m2.corr(0.6), 1e-4)
        // 구속이 다 같으면 기울기를 모르니 보정하지 않는다
        val same = SpeedMap()
        repeat(12) { same.add(0.45, 0.01 * (it % 3)) }
        assertEquals(0.0, same.corr(0.6), 1e-12)
    }

    /**
     * 흰 네모(가는 흰 선 네 개): 여러 해상도에서 찾고, 빨간 반투명 막이 덮여도 찾는다.
     * 비슷한 흰 줄·글자만 있는 화면에서는 못 찾는다.
     */
    @Test
    fun findsStrikeZoneBox() {
        for (sc in listOf(0.56f, 1f, 1.5f)) for (tint in listOf(false, true)) {
            val w = (968 * sc).toInt(); val h = (2376 * sc).toInt()
            val rnd = Random(7)
            fun scene(box: Boolean): IntArray {
                // 어둡고 얼룩진 배경 + 흰 글자 덩어리 + 화면을 가로지르는 흰 줄(네모가 아님)
                val px = IntArray(w * h) { val v = 40 + rnd.nextInt(40); rgba(v, v + 10, v + 5) }
                fun rect(l: Float, t: Float, r: Float, b: Float, c: Int) {
                    for (y in (t * sc).toInt() until (b * sc).toInt()) for (x in (l * sc).toInt() until (r * sc).toInt()) px[y * w + x] = c
                }
                for (i in 0 until 6) rect(100f + i * 30, 600f, 120f + i * 30, 630f, rgba(240, 240, 240))
                rect(0f, 2000f, 968f, 2003f, rgba(235, 235, 235))
                if (box) {
                    val c = rgba(225, 228, 230)
                    rect(506f, 1382f, 776f, 1385f, c); rect(506f, 1760f, 776f, 1763f, c)
                    rect(506f, 1382f, 509f, 1763f, c); rect(773f, 1382f, 776f, 1763f, c)
                }
                // 네모 둘레를 덮는 빨간 반투명 막(게임 사진에 있던 것): 흰 선도 분홍빛이 된다
                if (tint) for (y in (1350 * sc).toInt() until (1800 * sc).toInt()) for (x in (470 * sc).toInt() until (810 * sc).toInt()) {
                    val v = px[y * w + x]
                    px[y * w + x] = rgba(((v and 255) * 0.45 + 200 * 0.55).toInt(), (((v shr 8) and 255) * 0.45 + 20 * 0.55).toInt(), (((v shr 16) and 255) * 0.45 + 30 * 0.55).toInt())
                }
                return px
            }
            val tag = "scale=$sc 빨간 막=$tint"
            val z = ZoneFinder.find(scene(true), w, w, h)
            assertNotNull(tag, z)
            assertEquals("$tag l", 506f * sc, z!!.l, 4f * sc + 1)
            assertEquals("$tag t", 1382f * sc, z.t, 4f * sc + 1)
            assertEquals("$tag r", 776f * sc, z.r, 4f * sc + 1)
            assertEquals("$tag b", 1763f * sc, z.b, 4f * sc + 1)
            assertNull("$tag 네모 없음", ZoneFinder.find(scene(false), w, w, h))
        }
    }

    /** 흰 네모를 알면: 원(공 올 자리)이 네모에서 공 하나 넘게 벗어난 공은 노란 원이어도 볼로 보고 치지 않는다. */
    @Test
    fun engineTakesBallOutsideZone() {
        // 1번 공(200, 300)만 네모 밖(오른쪽 아래로 38px), 나머지는 네모 안
        val zone = Zone(90f, 200f, 165f, 285f)
        for (fps in listOf(30.0, 60.0)) {
            val taps = runGhostPitches(0.15, fps, takeBalls = true, zone = zone).taps
            assertEquals("fps=$fps taps=$taps", 2, taps.size)
            assertEquals(0 * GHOST_CYC + 1.30, taps[0].at, 0.03)
            assertEquals(2 * GHOST_CYC + 1.30, taps[1].at, 0.03)
            // 볼 거르기를 끄면 다 친다
            assertEquals("fps=$fps 볼 거르기 끔", 3, runGhostPitches(0.15, fps, takeBalls = false, zone = zone).taps.size)
        }
    }

    /**
     * 게임이 원을 띄우는 중에 한 공만 원을 못 봤으면, 궤적만으로 볼이라 거르지 않는다(원 있는 공들로 배운 크기가 그 공엔 안 맞을 수 있어서).
     * 원이 아예 안 뜨면 궤적으로 거른다.
     */
    @Test
    fun engineNoPathCallWhileCirclesShown() {
        // 1번 공(200, 300)은 네모 오른쪽으로 50px 넘게 벗어난다(0번·2번은 네모 안)
        val zone = Zone(90f, 200f, 150f, 285f)
        for (fps in listOf(30.0, 60.0)) {
            val shown = runGhostPitches(0.15, fps, takeBalls = true, zone = zone, noCircle = setOf(1)).taps
            assertEquals("fps=$fps 원 뜨는 중 taps=$shown", 3, shown.size)
            assertEquals(1 * GHOST_CYC + 1.30, shown[1].at, 0.08)
            val none = runGhostPitches(0.15, fps, takeBalls = true, zone = zone, noCircle = setOf(0, 1, 2)).taps
            assertEquals("fps=$fps 원 없음 taps=$none", 2, none.size)
            assertEquals(0 * GHOST_CYC + 1.30, none[0].at, 0.08)
            assertEquals(2 * GHOST_CYC + 1.30, none[1].at, 0.08)
        }
    }

    /**
     * 기록: 최근 공마다 결과(침 / 볼로 보고 안 침 / 못 침)를 남기고,
     * 투구 원은 떴는데 공을 못 봐서 치지도 거르지도 않은 공은 '못 침'으로 한 번만 알려 준다(자동 저장용).
     */
    @Test
    fun recorderKeepsRecentPitchesAndFlagsMissed() {
        for (fps in listOf(30.0, 60.0)) {
            // 0번: 원만 뜨고 공은 안 보임, 1번: 초록 원(볼), 2번: 보통 공
            val run = runGhostPitches(0.15, fps, green = setOf(1), takeBalls = true, noBall = setOf(0))
            val ps = run.rec.pitches()
            assertTrue("fps=$fps pitches=${ps.map { it.result }}", ps.size >= 2)
            assertTrue("fps=$fps ${ps[0].result}", ps[0].missed && ps[0].result.startsWith("못 침"))
            assertTrue("fps=$fps ${ps[1].result}", !ps[1].missed && ps[1].result.startsWith("볼로 보고 안 침"))
            val m = run.rec.takeMissed()
            assertTrue("fps=$fps missed", m != null && m === ps[0])
            assertEquals(null, run.rec.takeMissed())
            // 그릴 프레임만 추려 둔다
            assertTrue(ps.all { it.shots.size in 1..SheetPlan.MAX_TILES })
            // 다 친 경기는 모두 '침', '못 침' 알림 없음
            val ok = runGhostPitches(0.15, fps).rec
            assertTrue("fps=$fps ${ok.pitches().map { it.result }}", ok.pitches().isNotEmpty() && ok.pitches().all { it.result.startsWith("침") && !it.missed })
            assertEquals(null, ok.takeMissed())
        }
    }

    /**
     * 늘 같은 자리에 있는 초록 무늬(전광판의 'B' 글자 같은 것)는 초록 원이 아니다.
     * 그것 때문에 '원이 아직 떠 있다(던지기 전)'로 착각해 못 치거나, 볼로 착각해 거르면 안 된다.
     */
    @Test
    fun engineIgnoresBackgroundGreenBlob() {
        for (fps in listOf(30.0, 60.0)) for (balls in listOf(false, true)) {
            val taps = runGhostPitches(0.15, fps, takeBalls = balls, blob = true).taps
            assertEquals("fps=$fps 볼 거르기=$balls taps=$taps", GHOST_PITCHES.size, taps.size)
            for ((i, tp) in taps.withIndex()) assertEquals("fps=$fps pitch $i", i * GHOST_CYC + 1.30, tp.at, 0.03)
        }
    }

    /** 새 기준이 하나도 꺼지지 않았다(공이 아닌 것을 제대로 막는 장면에서 안전장치가 기준을 끄면 안 된다). */
    private fun assertRulesOn(eng: Engine, msg: String) =
        assertTrue("$msg 새 기준: ${eng.rulesInfo()}", NewRule.values().none { eng.ruleIsOff(it) })

    /** k번째 공(던진 뒤 flight초에 도착)을 던진 뒤부터 도착 + 0.03초 사이에 친 탭 수 */
    private fun tapsFor(taps: List<TapPlan>, k: Int, flight: Double) =
        taps.count { it.at >= k * GHOST_CYC + 1.0 && it.at <= k * GHOST_CYC + 1.0 + flight + 0.03 }

    /**
     * 안전장치: 노란 원이 공을 던지고도 0.08초 더 떠 있다가 사라지면(엔진은 원이 사라진 때를 던진 때로 본다)
     * 빠른 공(0.33초에 도착)이 '던지고 0.3초도 안 돼 크게 커지는' 것으로 보여 '너무 빨리 커짐' 기준이 진짜 공을 모두 막는다
     * (1.12는 이 장면에서 하나도 못 쳤다: 사용자가 겪은 '아예 안 침'과 같다).
     * 그렇게 막혀 못 친 공이 두 번 나오면 그 기준만 끄고, 그 뒤로는 다 친다(늦게 사라진 원 탓에 조금 늦을 수는 있다).
     * 꺼진 기준은 앱이 저장했다가 다시 켤 때 돌려주고, '배운 것 지우기'로 다시 켠다.
     */
    @Test
    fun engineValveTurnsOffFastRuleWhenCircleVanishesLate() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, rounds = 3, ghostLag = 0.08, flight = 0.33)
            val eng = run.eng
            val info = "fps=$fps 새 기준: ${eng.rulesInfo()} taps=${run.taps}"
            assertTrue(info, eng.ruleIsOff(NewRule.FAST))
            assertFalse(info, eng.ruleIsOff(NewRule.ORIGIN))
            assertFalse(info, eng.ruleIsOff(NewRule.KEEP))
            assertTrue(info, eng.rulesChanged && eng.notice.contains(NewRule.FAST.label))
            for (k in 2 until 9) assertEquals("$info pitch $k", 1, tapsFor(run.taps, k, 0.33))
            assertEquals(info, run.taps.size, (0 until 9).sumOf { tapsFor(run.taps, it, 0.33) })
            val e2 = Engine()
            e2.rulesOffMask = eng.rulesOffMask
            assertTrue(e2.ruleIsOff(NewRule.FAST) && !e2.ruleIsOff(NewRule.KEEP) && !e2.ruleIsOff(NewRule.ORIGIN))
            e2.clearRules()
            assertRulesOn(e2, "지운 뒤")
        }
    }

    /**
     * 1.14 앱 기본값(새 기준 모두 끔, [NewRule.ALL]): 1.12·1.13이 공을 막던 장면(노란 원이 늦게 사라짐, 공이 손에 가려 작게 나옴)에서도
     * 첫 공부터 모두 친다(1.13은 안전장치가 기준을 끄기 전 처음 2~3구를 놓쳤다). 안전장치가 셀 것도 없다.
     */
    @Test
    fun appDefaultRulesOffHitsFromFirstPitch() {
        assertEquals(7, NewRule.ALL)
        for (fps in listOf(30.0, 60.0)) {
            for ((name, flight, make) in listOf(
                Triple("원이 늦게 사라짐", 0.33) { e: Engine -> runGhostPitches(0.15, fps, rounds = 3, ghostLag = 0.08, flight = 0.33, engine = e) },
                Triple("공이 가려져 나옴", 0.45) { e: Engine -> runGhostPitches(0.15, fps, rounds = 3, emDur = 0.12, occ0 = 0.4, engine = e) },
            )) {
                val eng = Engine().apply { rulesOffMask = NewRule.ALL }
                val run = make(eng)
                val info = "fps=$fps $name 새 기준: ${eng.rulesInfo()} taps=${run.taps}"
                for (k in 0 until 9) assertEquals("$info pitch $k", 1, tapsFor(run.taps, k, flight))
                assertEquals(info, 9, run.taps.size)
                assertFalse(info, eng.rulesChanged)
                assertFalse(info, eng.rulesInfo().contains("("))
            }
        }
    }

    /**
     * 안전장치: 공이 손에서 나올 때 처음 0.12초 동안 손에 가려 실제보다 작게(던진 순간 0.4배) 보이면, 그 뒤로 커지는 빠르기가
     * 처음보다 느려 보여 '커지는 빠르기' 기준이 진짜 공을 막는다(1.12는 시뮬레이션에서 이런 공을 대부분 못 치거나 늦게 쳤다).
     * 그렇게 막혀 못 치거나 늦게 친 공이 두 번 나오면 그 기준을 끄고, 그 뒤로는 다 친다.
     */
    @Test
    fun engineValveTurnsOffKeepRuleWhenBallHiddenAtRelease() {
        for (fps in listOf(30.0, 60.0)) {
            val run = runGhostPitches(0.15, fps, rounds = 3, emDur = 0.12, occ0 = 0.4)
            val eng = run.eng
            val info = "fps=$fps 새 기준: ${eng.rulesInfo()} taps=${run.taps}"
            assertTrue(info, eng.ruleIsOff(NewRule.KEEP))
            assertFalse(info, eng.ruleIsOff(NewRule.FAST))
            for (k in 3 until 9) assertEquals("$info pitch $k", 1, tapsFor(run.taps, k, 0.45))
            assertEquals(info, run.taps.size, (0 until 9).sumOf { tapsFor(run.taps, it, 0.45) })
        }
    }

    /**
     * 안전장치는 최근 공 5개 안에서 두 번 세어질 때만 기준을 끈다: 가끔 한 번씩 세어지는 것(볼을 막아 안 친 것도 '못 친 공'으로 세어진다)이
     * 오래 쌓여 기준을 끄지 않게. 원이 늦게 사라져 '너무 빨리 커짐'에 막히는 공이 여섯 개 걸러 한 번이면 끄지 않고, 두 개 걸러 한 번이면 끈다.
     */
    @Test
    fun engineValveForgetsOldStrikes() {
        for (fps in listOf(30.0, 60.0)) {
            val sparse = runGhostPitches(0.15, fps, rounds = 4, ghostLag = 0.08, flight = 0.33, lagOnly = setOf(0, 6))
            assertRulesOn(sparse.eng, "fps=$fps 여섯 개 걸러")
            assertEquals("fps=$fps taps=${sparse.taps}", 10, (0 until 12).count { tapsFor(sparse.taps, it, 0.33) == 1 })
            val dense = runGhostPitches(0.15, fps, rounds = 4, ghostLag = 0.08, flight = 0.33, lagOnly = setOf(0, 2))
            assertTrue("fps=$fps 두 개 걸러 ${dense.eng.rulesInfo()}", dense.eng.ruleIsOff(NewRule.FAST))
            assertEquals("fps=$fps taps=${dense.taps}", 10, (0 until 12).count { tapsFor(dense.taps, it, 0.33) == 1 })
        }
    }

    /** 새 기준에 막혀 못 친 공은 기록에 어떤 기준이 막았는지(그 값까지) 남고, 막힌 공도 그림에 그려진다(빨간 주황 원·'막힘'). */
    @Test
    fun recordShowsWhichNewRuleBlockedBall() {
        val run = runGhostPitches(0.15, 30.0, ghostLag = 0.08, flight = 0.33)
        val ps = run.rec.pitches()
        val missed = ps.filter { it.missed }
        assertTrue("pitches=${ps.map { it.result }}", missed.isNotEmpty())
        for (p in missed) {
            assertTrue(p.result, p.result.contains("새 기준(${NewRule.FAST.label}: 던지고 "))
            val b = p.shots.filter { it.blocked }
            assertTrue(p.result, b.isNotEmpty() && b.all { it.ball != null })
            val pl = SheetPlan(p.shots, 0)
            assertTrue(pl.sel.filter { it.blocked }.all { pl.label(it).contains("막힘") })
        }
    }

    companion object {
        const val GHOST_CYC = 2.0
        /** 초록 원(볼) 색: 0xAABBGGRR = R 40, G D0, B 50 */
        val GREEN_GHOST = 0xFF50D040.toInt()
        // (도착 x, 도착 y, 도착 반지름): 반지름이 코스마다 다르다
        val GHOST_PITCHES = listOf(Triple(110.0, 260.0, 26.0), Triple(200.0, 300.0, 18.0), Triple(150.0, 230.0, 22.0))
    }
}
