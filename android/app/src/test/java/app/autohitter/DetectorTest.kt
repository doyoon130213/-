package app.autohitter

import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.random.Random

/** 장면에 더 그릴 것: (시각, 이번 투구 안의 시각, 투구 번호, 원 그리기) */
typealias DrawExtra = (Double, Double, Int, (Double, Double, Double, Int) -> Unit) -> Unit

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

    private class GhostRun(val taps: List<TapPlan>, val eng: Engine, val rec: Recorder)

    /**
     * 노란 원(유령 공)이 투구 전에 도착 자리에 뜨고, 공을 던지면 사라지는 장면 3개를 엔진에 넣는다.
     * breakX: 변화구처럼 마지막에 옆으로 휘는 양(px). 공은 처음엔 노란 원에서 그만큼 비껴간 곳을 향해 온다.
     */
    private fun runGhostPitches(
        offset: Double, fps: Double, breakX: Double = 0.0,
        zone: Zone? = null, skipBall: Boolean = false, skipLow: Boolean = false, useMarker: Boolean = true,
        dropY: Double = 0.0, colors: List<Int>? = null, colorCall: Boolean = true, logFlights: Boolean = false,
        unseenBall: Boolean = true, extra: DrawExtra? = null, noBall: Set<Int> = emptySet(),
    ): GhostRun {
        val w = 300; val h = 400
        val cfg = EngineCfg(
            find = FindParams(FindParams.WHITE, 0xFFFFFF, 40, 30, 3f, 70f),
            sizeMode = true, targetD = 40f, hitX = 150f, hitY = 200f, radius = 100f,
            useMarker = useMarker, tapMarker = true, curve = true, offset = offset, cooldown = 0.8, unit = 300f,
            zone = zone, skipBall = skipBall, skipLow = skipLow, colorCall = colorCall, unseenBall = unseenBall,
        )
        val eng = Engine()
        if (logFlights) eng.startFlights()
        val rec = Recorder()
        val taps = ArrayList<TapPlan>()
        var t = 0.0
        while (t < GHOST_CYC * GHOST_PITCHES.size) {
            val k = (t / GHOST_CYC).toInt()
            val (ax, ay, ar) = GHOST_PITCHES[k]
            val lt = t - k * GHOST_CYC
            val px = IntArray(w * h) { 0xFF302820.toInt() }
            fun disk(cx: Double, cy: Double, r: Double, c: Int) {
                for (y in (cy - r).toInt()..(cy + r).toInt()) for (x in (cx - r).toInt()..(cx + r).toInt()) {
                    if (x !in 0 until w || y !in 0 until h) continue
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) px[y * w + x] = c
                }
            }
            extra?.invoke(t, lt, k, ::disk)
            if (lt in 0.3..1.0) disk(ax, ay, ar, colors?.get(k) ?: YELLOW) // 노란 원(0xAABBGGRR = R E0, G BC, B 2A)
            // 공: 1.0초에 (150, 120)에서 출발해 1.45초에 (ax, ay)에 반지름 ar로 도착(원근)
            val s = (lt - 1.0) / 0.45
            if (s >= 0 && k !in noBall) {
                val z = 7.0 - 6.0 * s
                if (z > 0.6) {
                    val x0 = 150.0; val y0 = 120.0
                    val f = (7.0 / z - 1) / 6.0
                    val bx = x0 + (ax - breakX - x0) * f + breakX * f * s * s * s
                    val by = y0 + (ay - dropY - y0) * f + dropY * f * s * s * s
                    disk(bx, by, ar / z, 0xFFFAFAFA.toInt())
                }
            }
            val plan = eng.frame(px, w, 0, 0, w, h, t, t + 0.01, cfg, true)
            plan?.let { taps.add(it) }
            rec.add(px, w, 0, 0, w, h, t, eng, plan)
            t += 1 / fps
        }
        return GhostRun(taps, eng, rec)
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

    @Test
    fun judgesBallAgainstZone() {
        val z = Zone(100f, 100f, 200f, 200f)
        assertEquals(Call.STRIKE, Call.judge(150.0, 150.0, 10.0, z, 0.0))
        assertEquals(Call.STRIKE, Call.judge(150.0, 205.0, 10.0, z, 0.0))  // 아래 끝에 걸침
        assertEquals(Call.LOW, Call.judge(150.0, 215.0, 10.0, z, 0.0))
        assertEquals(Call.STRIKE, Call.judge(150.0, 215.0, 10.0, z, 6.0))  // 여유를 주면 스트라이크
        assertEquals(Call.HIGH, Call.judge(150.0, 80.0, 10.0, z, 0.0))
        assertEquals(Call.LEFT, Call.judge(85.0, 150.0, 10.0, z, 0.0))
        assertEquals(Call.RIGHT, Call.judge(215.0, 150.0, 10.0, z, 0.0))
        assertEquals(Call.LOW, Call.judge(80.0, 230.0, 10.0, z, 0.0))     // 왼쪽 아래: 낮은 볼로 본다
    }

    /**
     * 낮은 볼 거르기: 노란 원이 존 아래에 뜬 공(2번째, (200, 300))은 치지 않는다.
     * 존 옆으로 빠진 공은 '낮은 볼만'일 때는 친다.
     */
    @Test
    fun skipsLowBall() {
        for (fps in listOf(30.0, 60.0)) {
            // 1번째 (110, 260) 스트라이크, 2번째 (200, 300) 낮은 볼, 3번째 (150, 230) 스트라이크
            val r = runGhostPitches(0.15, fps, zone = Zone(90f, 180f, 210f, 270f), skipLow = true, colorCall = false)
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(0 * GHOST_CYC + 1.45 - 0.15, r.taps[0].at, 0.03)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[1].at, 0.03)
            assertEquals(1, r.eng.takes)
            // 옆으로 빠진 공(1번째, 존 왼쪽)은 낮은 볼이 아니라서 친다
            val side = runGhostPitches(0.15, fps, zone = Zone(140f, 180f, 260f, 320f), skipLow = true, colorCall = false)
            assertEquals("fps=$fps", 3, side.taps.size)
            assertEquals(0, side.eng.takes)
        }
    }

    /** 볼 거르기: 존 왼쪽으로 빠진 공(1번째)을 치지 않는다. 존을 안 그렸으면 다 친다. */
    @Test
    fun skipsBallOutsideZone() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, zone = Zone(140f, 180f, 260f, 320f), skipBall = true, colorCall = false)
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(1 * GHOST_CYC + 1.45 - 0.15, r.taps[0].at, 0.03)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[1].at, 0.03)
            assertEquals(1, r.eng.takes)
            assertTrue(r.eng.lastCall, r.eng.lastCall.isNotEmpty())
            val noZone = runGhostPitches(0.15, fps, skipBall = true, colorCall = false)
            assertEquals(3, noZone.taps.size)
        }
    }

    /**
     * 떨어지는 변화구(포크): 처음엔 존 안쪽(아래로 60px 덜 내려간 곳)을 향해 오다가 마지막에 존 아래로 떨어진다.
     * 노란 원이 진짜 도착 자리를 알려 주므로, 궤적은 존 안을 향해도 낮은 볼로 보고 치지 않는다.
     */
    @Test
    fun skipsDroppingBallByMarker() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, zone = Zone(90f, 180f, 210f, 270f), skipLow = true, dropY = 60.0, colorCall = false)
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(1, r.eng.takes)
        }
    }

    /** 노란 원이 없는 게임: 궤적을 이어 본 도착 자리로 낮은 볼을 가린다. */
    @Test
    fun skipsLowBallWithoutMarker() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, zone = Zone(90f, 180f, 210f, 270f), skipLow = true, useMarker = false)
            assertEquals("fps=$fps taps=${r.taps.map { it.how }}", 2, r.taps.size)
            assertEquals(1, r.eng.takes)
        }
    }

    /**
     * 3D에서 크게 휘는 공. 투수 손(150, 120)에서 출발해 dur초 뒤 (ax, ay)에 반지름 ar로 도착한다(원근, 깊이 7 → 1).
     * 옆(bx)·아래(by)로 휘는 양은 s^pw를 따른다: pw 2 = 일정하게 휨(회전·중력), 3 = 늦게 확 꺾임.
     * 노란 원은 게임처럼 도착할 때 공보다 작게(÷1.25) 그린다.
     */
    private data class Curvy(val ax: Double, val ay: Double, val ar: Double, val bx: Double, val by: Double, val pw: Double, val dur: Double)

    private fun runCurvy(pitches: List<Curvy>, fps: Double, useMarker: Boolean = true, zone: Zone? = null, skipBall: Boolean = false): GhostRun {
        val w = 300; val h = 400
        val cfg = EngineCfg(
            find = FindParams(FindParams.WHITE, 0xFFFFFF, 40, 30, 3f, 70f),
            sizeMode = true, targetD = 40f, hitX = 150f, hitY = 200f, radius = 100f,
            useMarker = useMarker, tapMarker = true, curve = true, offset = 0.15, cooldown = 0.8, unit = 300f,
            zone = zone, skipBall = skipBall,
        )
        val eng = Engine()
        val rec = Recorder()
        val taps = ArrayList<TapPlan>()
        var t = 0.0
        while (t < GHOST_CYC * pitches.size) {
            val k = (t / GHOST_CYC).toInt()
            val pc = pitches[k]
            val lt = t - k * GHOST_CYC
            val px = IntArray(w * h) { 0xFF302820.toInt() }
            fun disk(cx: Double, cy: Double, r: Double, c: Int) {
                for (y in (cy - r).toInt()..(cy + r).toInt() + 1) for (x in (cx - r).toInt()..(cx + r).toInt() + 1) {
                    if (x !in 0 until w || y !in 0 until h) continue
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) px[y * w + x] = c
                }
            }
            if (lt in 0.3..1.0) disk(pc.ax, pc.ay, pc.ar / 1.25, 0xFF2ABCE0.toInt())
            val s = (lt - 1.0) / pc.dur
            if (s >= 0) {
                val z = 7.0 - 6.0 * s
                if (z > 0.6) {
                    val sx = (pc.ax - 150 - pc.bx) * s + pc.bx * Math.pow(s, pc.pw)
                    val sy = (pc.ay - 120 - pc.by) * s + pc.by * Math.pow(s, pc.pw)
                    disk(150 + sx / z, 120 + sy / z, pc.ar / z, 0xFFFAFAFA.toInt())
                }
            }
            val plan = eng.frame(px, w, 0, 0, w, h, t, t + 0.01, cfg, true)
            plan?.let { taps.add(it) }
            rec.add(px, w, 0, 0, w, h, t, eng, plan)
            t += 1 / fps
        }
        return GhostRun(taps, eng, rec)
    }

    /**
     * 크게 휘는 공(1.9): 꺾이기 전 궤적은 노란 원을 한참 비껴가지만, 노란 원을 지나는 곡선을 계산해 제때 친다.
     * 빠른 공(0.35초)은 크기로만 잡으려고 공이 커지길 기다리면 늦는다.
     */
    @Test
    fun engineHitsHeavyCurves() {
        val ps = listOf(
            Curvy(110.0, 260.0, 24.0, 120.0, 0.0, 2.0, 0.35),    // 빠른 슬라이더: 오른쪽으로 가다 왼쪽으로 크게 꺾임
            Curvy(190.0, 290.0, 20.0, -130.0, 60.0, 2.0, 0.35),  // 빠르게 꺾이며 떨어짐
            Curvy(150.0, 240.0, 22.0, 0.0, 140.0, 2.0, 0.45),    // 크게 떨어지는 커브
            Curvy(170.0, 280.0, 22.0, -100.0, 80.0, 3.0, 0.45),  // 늦게 확 꺾이는 공
        )
        for (fps in listOf(30.0, 60.0)) {
            val r = runCurvy(ps, fps)
            assertEquals("fps=$fps taps=${r.taps}", ps.size, r.taps.size)
            for ((i, tp) in r.taps.withIndex()) {
                assertEquals("fps=$fps pitch $i ${tp.how}", i * GHOST_CYC + 1.0 + ps[i].dur - 0.15, tp.at, 0.03)
            }
        }
    }

    /** 휘는 궤적 계산: 곧은 공은 1차, 일정하게 휘는 공은 2차로 보고, 휜 궤적으로 도착 자리를 맞힌다. */
    @Test
    fun curveFitFollowsBreak() {
        val rnd = Random(5)
        // 돌려주는 값: 궤적, 공이 도착 크기(24)가 되는 순간(마지막으로 본 때부터 초)
        fun fit(bx: Double): Pair<CurveFit, Double> {
            val ts = ArrayList<Double>(); val xs = ArrayList<Double>(); val ys = ArrayList<Double>(); val rs = ArrayList<Double>()
            var t = 0.0
            while (t <= 0.45 * 0.75) { // 도착 0.45초 중 75%까지 본다
                val s = t / 0.45
                val z = 7.0 - 6.0 * s
                ts.add(t)
                xs.add(150 + ((110 - 150 - bx) * s + bx * s * s) / z + rnd.nextDouble(-0.4, 0.4))
                ys.add(120 + (260 - 120) * s / z + rnd.nextDouble(-0.4, 0.4))
                rs.add(24 / z + rnd.nextDouble(-0.2, 0.2))
                t += 1 / 60.0
            }
            val cf = CurveFitter.fit(ts, xs, ys, rs, 3)!!
            val sArr = cf.p.sAtRadius(24.0)!!
            assertEquals(0.45 - ts.last(), sArr, 0.015) // 크기로 잡은 도착 순간
            return cf to sArr
        }
        val (straight, s0) = fit(0.0)
        assertEquals(1, straight.deg)
        assertEquals(110.0, straight.p.x(s0), 4.0)
        assertEquals(260.0, straight.p.y(s0), 4.0)
        val (curve, s1) = fit(150.0)
        assertEquals(2, curve.deg)
        assertEquals(110.0, curve.p.x(s1), 4.0)
        assertEquals(260.0, curve.p.y(s1), 4.0)
        // 곧게 이어 보면 도착 자리를 한참 빗나간다
        val line = curve.all.first { it.deg == 1 }.p
        assertTrue("곧게 본 도착 x=${line.x(s1)}", abs(line.x(s1) - 110.0) > 30)
        // 곧은 궤적은 그럴듯하지 않으니 도착 자리 오차를 키우지 않는다
        assertTrue("spread=${curve.spread(s1)}", curve.spread(s1) < 10)
    }

    /** 기록에 예측한 휜 궤적이 남는다: 끝이 도착 자리(노란 원)이고, 곧은 선에서 크게 벗어난다. */
    @Test
    fun recordsCurvedPath() {
        val pc = Curvy(110.0, 260.0, 24.0, 120.0, 0.0, 2.0, 0.45)
        val r = runCurvy(listOf(pc), 60.0)
        assertEquals(1, r.taps.size)
        assertTrue(r.taps[0].how, r.taps[0].how.contains("휨"))
        val shot = r.rec.forSave(10.0).last { it.tap != null }
        assertTrue(shot.info, shot.info.contains("휨"))
        val path = shot.path
        assertNotNull(path)
        val n = path!!.size / 2
        assertEquals(pc.ax, path[n * 2 - 2].toDouble(), 8.0)
        assertEquals(pc.ay, path[n * 2 - 1].toDouble(), 8.0)
        val x0 = path[0].toDouble(); val y0 = path[1].toDouble()
        val x1 = path[n * 2 - 2].toDouble(); val y1 = path[n * 2 - 1].toDouble()
        val len = kotlin.math.hypot(x1 - x0, y1 - y0)
        val dev = (1 until n - 1).maxOf { abs((path[it * 2] - x0) * (y1 - y0) - (path[it * 2 + 1] - y0) * (x1 - x0)) / len }
        assertTrue("휜 정도 $dev", dev > 8)
        assertTrue(r.eng.lastDbg.isNotEmpty())
    }

    /**
     * 노란 원이 없을 때 볼 판정: 처음엔 오른쪽(존 안쪽)으로 가다가 크게 꺾여 존 왼쪽으로 빠지는 공.
     * 휜 궤적으로 도착 자리를 내다봐 볼로 보고 치지 않는다. 휘어도 존 안으로 들어오는 공은 친다.
     */
    @Test
    fun skipsBreakingBallWithoutMarker() {
        val zone = Zone(130f, 180f, 250f, 330f)
        val ps = listOf(
            Curvy(80.0, 260.0, 22.0, -150.0, 0.0, 2.0, 0.6),  // 존 왼쪽으로 빠지는 커브
            Curvy(190.0, 260.0, 22.0, -60.0, 0.0, 2.0, 0.6),  // 휘어도 존 안으로 들어오는 공
        )
        for (fps in listOf(30.0, 60.0)) {
            val r = runCurvy(ps, fps, useMarker = false, zone = zone, skipBall = true)
            assertEquals("fps=$fps taps=${r.taps.map { it.how }} call=${r.eng.lastCall}", 1, r.taps.size)
            assertEquals(1, r.eng.takes)
            assertEquals(1 * GHOST_CYC + 1.6 - 0.15, r.taps[0].at, 0.04)
        }
    }

    // ---------- 노란 원 = 스트라이크, 초록 원 = 볼 (1.10) ----------

    private fun markerFrame(draw: (disk: (Double, Double, Double, Int) -> Unit, rect: (Int, Int, Int, Int, Int) -> Unit) -> Unit): IntArray {
        val w = 300; val h = 400
        val px = IntArray(w * h) { 0xFF302820.toInt() }
        val disk = { cx: Double, cy: Double, r: Double, c: Int ->
            for (y in (cy - r).toInt()..(cy + r).toInt()) for (x in (cx - r).toInt()..(cx + r).toInt()) {
                if (x in 0 until w && y in 0 until h && (x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) px[y * w + x] = c
            }
        }
        val rect = { l: Int, t: Int, r: Int, b: Int, c: Int ->
            for (y in t until b) for (x in l until r) if (x in 0 until w && y in 0 until h) px[y * w + x] = c
        }
        draw(disk, rect)
        return px
    }

    private fun markerOf(px: IntArray): Marker? = Detector().findMarkers(px, 300, 0, 0, 300, 400, 4f, 400f, maxGreen = 120f)

    @Test
    fun findsYellowAndGreenMarkers() {
        val y = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, YELLOW) })
        assertNotNull(y); assertTrue(!y!!.green); assertTrue(y.solid)
        assertEquals(24.0, y.r.toDouble(), 2.0)
        val g = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, GREEN) })
        assertNotNull(g); assertTrue(g!!.green); assertTrue(g.solid)
        assertEquals(120.0, g.x.toDouble(), 1.0); assertEquals(200.0, g.y.toDouble(), 1.0)
        assertEquals(24.0, g.r.toDouble(), 2.0)
        // 잔디 같은 어두운 초록, 큰 네모, 영역 가장자리에 걸친 초록, 아주 큰 초록은 원으로 보지 않는다
        assertNull(markerOf(markerFrame { _, rect -> rect(0, 0, 300, 400, 0xFF3C8232.toInt()) }))
        assertNull(markerOf(markerFrame { _, rect -> rect(100, 150, 190, 240, GREEN) }))
        // 꽉 찬 노란 네모(표시 칸·배너)도 원이 아니다
        assertNull(markerOf(markerFrame { _, rect -> rect(100, 150, 140, 190, YELLOW) }))
        assertNull(markerOf(markerFrame { disk, _ -> disk(10.0, 200.0, 24.0, GREEN) }))
        assertNull(markerOf(markerFrame { disk, _ -> disk(150.0, 200.0, 150.0, GREEN) }))
        // 노란 원과 초록 원이 함께 보이면 더 큰(진한 부분이 넓은) 쪽
        val both = markerOf(markerFrame { disk, _ -> disk(80.0, 100.0, 14.0, YELLOW); disk(200.0, 300.0, 26.0, GREEN) })
        assertTrue(both!!.green)
    }

    /** 초록 원(2번째 공)은 볼이라서 존을 안 그려도 안 친다. 노란 원은 스트라이크라서 친다. */
    @Test
    fun skipsGreenCircleBall() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(YELLOW, GREEN, YELLOW))
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(0 * GHOST_CYC + 1.45 - 0.15, r.taps[0].at, 0.03)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[1].at, 0.03)
            assertEquals(1, r.eng.takes)
            // 마지막 공(초록)이면 '볼 · 안 침 (초록 원)'이 남는다
            val last = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(YELLOW, YELLOW, GREEN))
            assertEquals(2, last.taps.size)
            assertTrue(last.eng.lastCall, last.eng.lastCall.contains("볼") && last.eng.lastCall.contains("초록") && last.eng.lastCall.contains("안 침"))
            // 안 거르면(볼은 안 치기 끔) 초록 원도 친다: 초록 원도 도착 자리와 크기를 알려 준다
            val all = runGhostPitches(0.15, fps, colors = listOf(YELLOW, GREEN, YELLOW))
            assertEquals("fps=$fps taps=${all.taps}", 3, all.taps.size)
            assertEquals(GHOST_PITCHES[1].first, all.taps[1].x.toDouble(), 2.0)
            assertEquals(GHOST_PITCHES[1].second, all.taps[1].y.toDouble(), 2.0)
            // 색 판정을 끄면 초록 원은 원으로 보지 않는다(존도 없으니 판정 불가 → 친다)
            val off = runGhostPitches(0.15, fps, skipBall = true, colorCall = false, colors = listOf(YELLOW, GREEN, YELLOW))
            assertEquals("fps=$fps taps=${off.taps}", 3, off.taps.size)
            assertEquals(0, off.eng.takes)
        }
    }

    /** 원 색이 우선: 존 밖으로 보여도 노란 원(스트라이크)이면 친다. 초록 원이면 존 안이어도 안 친다. */
    @Test
    fun colorBeatsZone() {
        for (fps in listOf(30.0, 60.0)) {
            // 존은 1번째 공(110, 260)을 벗어난 모양. 그래도 노란 원이라 친다.
            val y = runGhostPitches(0.15, fps, zone = Zone(140f, 180f, 260f, 320f), skipBall = true, colors = listOf(YELLOW, YELLOW, YELLOW))
            assertEquals("fps=$fps taps=${y.taps}", 3, y.taps.size)
            assertEquals(0, y.eng.takes)
            // 3번째 공(150, 230)은 존 안. 그래도 초록 원이라 안 친다.
            val g = runGhostPitches(0.15, fps, zone = Zone(90f, 180f, 210f, 270f), skipBall = true, colors = listOf(YELLOW, YELLOW, GREEN))
            assertEquals("fps=$fps taps=${g.taps}", 2, g.taps.size)
            assertEquals(1, g.eng.takes)
        }
    }

    /** 낮은 볼만 거를 때: 초록 원이어도 존 아래로 빠질 때만 안 친다(존이 있어야 어느 쪽인지 안다). */
    @Test
    fun skipsOnlyLowAmongGreenCircles() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, zone = Zone(90f, 180f, 210f, 270f), skipLow = true, colors = listOf(GREEN, GREEN, GREEN))
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(1, r.eng.takes)
            assertEquals(0 * GHOST_CYC + 1.45 - 0.15, r.taps[0].at, 0.03)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[1].at, 0.03)
        }
    }

    private fun rgbInt(r: Int, g: Int, b: Int) = (255 shl 24) or (b shl 16) or (g shl 8) or r

    /** 초록은 연두~청록까지 색조로 넓게 받고, 노랑·하늘색은 초록이 아니다. 흐린(반투명) 큰 초록 원도 받는다. */
    @Test
    fun greenCoversShadesAndRejectsOthers() {
        val lime = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(150, 230, 70)) })
        assertTrue("lime", lime != null && lime.green)
        val teal = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(50, 200, 140)) })
        assertTrue("teal", teal != null && teal.green)
        val soft = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(110, 190, 100)) })
        assertTrue("soft", soft != null && soft.green)
        // 노랑에 가까운 연두는 노랑(스트라이크)으로 둔다
        val yg = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(210, 220, 40)) })
        assertTrue("yellowish", yg != null && !yg.green)
        // 하늘색·파랑은 원이 아니다
        assertNull(markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(40, 200, 205)) }))
        assertNull(markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, rgbInt(60, 90, 230)) }))
        // 흐린(반투명) 큰 초록 원은 자리만 알려 주는 원으로 받는다
        val hint = Detector().findMarkers(
            markerFrame { disk, _ -> disk(120.0, 200.0, 40.0, rgbInt(60, 140, 70)) }, 300, 0, 0, 300, 400, 4f, 400f, maxGreen = 120f, minGreenHint = 9f,
        )
        assertTrue("hint", hint != null && hint.green && !hint.solid)
        // 지름이 작은 초록 점은 흐린 원으로 안 친다
        val dot = Detector().findMarkers(
            markerFrame { disk, _ -> disk(120.0, 200.0, 5.0, rgbInt(60, 140, 70)) }, 300, 0, 0, 300, 400, 4f, 400f, maxGreen = 120f, minGreenHint = 9f,
        )
        assertNull(dot)
        // 색 판정을 끄면 초록은 보지 않는다
        assertNull(Detector().findMarkers(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, GREEN) }, 300, 0, 0, 300, 400, 4f, 400f, greenToo = false))
        // 원 색을 읽어 둔다(문제 찾기용)
        val g = markerOf(markerFrame { disk, _ -> disk(120.0, 200.0, 24.0, GREEN) })!!
        assertEquals(0x40, g.rgb and 255); assertEquals(0xD8, (g.rgb shr 8) and 255); assertEquals(0x48, (g.rgb shr 16) and 255)
    }

    /** 초록 원을 못 알아봐도(여기서는 어두운 색) 노란 원은 늘 보이니, 원이 안 보이는 공은 볼로 보고 거른다. */
    @Test
    fun treatsUnseenCircleAsBall() {
        val invisible = rgbInt(70, 80, 75)
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(YELLOW, invisible, YELLOW))
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(1, r.eng.takes)
            assertEquals(2, r.eng.hits)
            assertEquals(3, r.eng.history.lines().size)
            assertTrue(r.eng.history, r.eng.history.contains("원을 못 봄") && r.eng.history.contains("안 침"))
            // 이 판단을 끄면 친다
            val off = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(YELLOW, invisible, YELLOW), unseenBall = false)
            assertEquals("fps=$fps taps=${off.taps}", 3, off.taps.size)
            // '낮은 볼만'일 때는 모르는 공을 친다
            val low = runGhostPitches(0.15, fps, skipLow = true, colors = listOf(YELLOW, invisible, YELLOW))
            assertEquals("fps=$fps taps=${low.taps}", 3, low.taps.size)
            // 원을 아예 안 쓰는 설정이면 거르지 않는다(원이 없는 게임)
            val noMk = runGhostPitches(0.15, fps, skipBall = true, useMarker = false)
            assertEquals("fps=$fps taps=${noMk.taps}", 3, noMk.taps.size)
        }
    }

    /** 거르기를 끄면 판정 기록에 '거르기 꺼짐'이 남고 모든 공을 친다. */
    @Test
    fun recordsHistoryWhenNotSkipping() {
        val r = runGhostPitches(0.15, 30.0, colors = listOf(YELLOW, GREEN, YELLOW))
        assertEquals(3, r.taps.size)
        assertEquals(3, r.eng.hits)
        assertEquals(0, r.eng.takes)
        assertTrue(r.eng.history, r.eng.history.contains("거르기 꺼짐"))
    }

    // ---------- 판정 믿음직하게 (1.12) ----------

    /** 초록 원을 못 알아볼 만큼 어두운 색(배경과 비슷) */
    private val INVISIBLE = rgbInt(70, 80, 75)

    private fun ghostAt(k: Int) = GHOST_PITCHES[k]

    /** 처음부터 화면에 붙박이로 있는 노란 점(점수판 불빛 같은 것)은 원으로 안 센다. 원이 안 보이는 공을 스트라이크로 착각하지 않는다. */
    @Test
    fun ignoresStaticYellowOnScreen() {
        val hud: DrawExtra = { _, _, _, disk -> disk(40.0, 40.0, 14.0, YELLOW) }
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(GREEN, INVISIBLE, YELLOW), extra = hud)
            assertEquals("fps=$fps taps=${r.taps}", 1, r.taps.size)
            assertEquals(2, r.eng.takes)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[0].at, 0.03)
        }
    }

    /** 오래(6초 넘게) 안 사라지는 원은 투구 전에 잠깐 뜨는 원이 아니라서 증거로 쓰지 않는다. */
    @Test
    fun givesUpOnCirclesThatNeverGoAway() {
        val w = 300; val h = 400
        val cfg = EngineCfg(
            find = FindParams(FindParams.WHITE, 0xFFFFFF, 40, 30, 3f, 70f),
            sizeMode = true, targetD = 40f, hitX = 150f, hitY = 200f, radius = 100f,
            useMarker = true, tapMarker = true, curve = true, offset = 0.15, cooldown = 0.8, unit = 300f,
            skipBall = true,
        )
        val eng = Engine()
        var noteAt3 = ""; var seenAt3 = false
        var noteAt8 = ""; var seenAt10 = true
        for (i in 0 until 330) {
            val t = i / 30.0
            val px = IntArray(w * h) { 0xFF302820.toInt() }
            if (t >= 0.5) for (y in 180..220) for (x in 130..170) if ((x - 150) * (x - 150) + (y - 200) * (y - 200) <= 400) px[y * w + x] = YELLOW
            eng.frame(px, w, 0, 0, w, h, t, t + 0.01, cfg, true)
            if (i == 90) { noteAt3 = eng.markerNote; seenAt3 = eng.markerSeen }
            if (i == 240) noteAt8 = eng.markerNote
            if (i == 329) seenAt10 = eng.markerSeen
        }
        assertTrue(noteAt3, seenAt3 && noteAt3.startsWith("노랑") && !noteAt3.contains("무시"))
        assertTrue(noteAt8, noteAt8.contains("계속 떠 있어서 무시"))
        assertTrue("오래 뜬 원을 계속 목표로 삼는다", !seenAt10)
    }

    /** 시작하자마자 이미 떠 있던 원은 투구 전에 뜬 원이 아니라서 증거로 안 센다(그 공은 원을 못 본 것으로 거른다). */
    @Test
    fun ignoresMarkerThatWasThereFromTheStart() {
        val early: DrawExtra = { t, _, k, disk -> if (k == 0 && t < 0.9) disk(ghostAt(0).first, ghostAt(0).second, ghostAt(0).third, YELLOW) }
        val r = runGhostPitches(0.15, 30.0, skipBall = true, colors = listOf(INVISIBLE, YELLOW, YELLOW), extra = early)
        assertEquals("taps=${r.taps}", 2, r.taps.size)
        assertEquals(1, r.eng.takes)
        assertTrue(r.eng.history, r.eng.history.contains("원을 못 봄"))
    }

    /** 공 크기에 전혀 안 맞는 큰 노란 덩어리(화면 표시)는 원이 아니다. */
    @Test
    fun ignoresYellowBlobOfWrongSize() {
        val banner: DrawExtra = { _, lt, k, disk -> if (k == 1 && lt in 0.3..1.0) disk(150.0, 200.0, 80.0, YELLOW) }
        val r = runGhostPitches(0.15, 30.0, skipBall = true, colors = listOf(YELLOW, INVISIBLE, YELLOW), extra = banner)
        assertEquals("taps=${r.taps}", 2, r.taps.size)
        assertEquals(1, r.eng.takes)
    }

    /** 공 없이 원만 뜬 투구(초록)의 증거가 남아 다음 공(노랑)을 볼로 잘못 판정하면 안 된다. */
    @Test
    fun staleEvidenceDoesNotLeakIntoNextPitch() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, skipBall = true, colors = listOf(YELLOW, GREEN, YELLOW), noBall = setOf(1))
            assertEquals("fps=$fps taps=${r.taps}", 2, r.taps.size)
            assertEquals(0, r.eng.takes)
            assertEquals(2 * GHOST_CYC + 1.45 - 0.15, r.taps[1].at, 0.03)
            assertEquals("노랑 · 침", r.eng.callWord)
        }
    }

    /** 노란 원 둘레에 흐린 초록 큰 원이 같이 뜨면 볼이다. 흐린 노란 큰 원이 같이 뜨면 스트라이크다. */
    @Test
    fun greenHintBeatsYellowGhost() {
        val hintG = rgbInt(60, 140, 70)
        val hintY = rgbInt(200, 170, 70)
        fun hint(c: Int): DrawExtra = { _, lt, k, disk -> if (k == 1 && lt in 0.3..1.0) disk(ghostAt(1).first, ghostAt(1).second, 40.0, c) }
        for (fps in listOf(30.0, 60.0)) {
            val g = runGhostPitches(0.15, fps, skipBall = true, extra = hint(hintG))
            assertEquals("fps=$fps taps=${g.taps}", 2, g.taps.size)
            assertEquals(1, g.eng.takes)
            val y = runGhostPitches(0.15, fps, skipBall = true, extra = hint(hintY))
            assertEquals("fps=$fps taps=${y.taps}", 3, y.taps.size)
            assertEquals(0, y.eng.takes)
        }
    }

    /** 방금 판정을 짧게 남긴다('초록 · 안 침', '노랑 · 침', '못 봄 · 안 침'). 원이 안 보여서 거른 공이 연달아 몇 개인지도 센다. */
    @Test
    fun remembersWhatItDecided() {
        val g = runGhostPitches(0.15, 30.0, skipBall = true, colors = listOf(YELLOW, YELLOW, GREEN))
        assertEquals("초록 · 안 침", g.eng.callWord)
        assertEquals(0, g.eng.unseenStreak)
        val y = runGhostPitches(0.15, 30.0, skipBall = true, colors = listOf(INVISIBLE, INVISIBLE, YELLOW))
        assertEquals("노랑 · 침", y.eng.callWord)
        assertEquals(0, y.eng.unseenStreak)
        val u = runGhostPitches(0.15, 30.0, skipBall = true, colors = listOf(INVISIBLE, INVISIBLE, INVISIBLE))
        assertEquals("못 봄 · 안 침", u.eng.callWord)
        assertEquals(3, u.eng.unseenStreak)
        assertEquals(0, u.taps.size)
        // 거르기를 끄면 그냥 친다
        val off = runGhostPitches(0.15, 30.0, colors = listOf(INVISIBLE, INVISIBLE, INVISIBLE))
        assertEquals("침", off.eng.callWord)
        assertEquals(3, off.taps.size)
    }

    // ---------- 감지 영역 자동 인식 (1.10) ----------

    @Test
    fun regionFitJoinsFlightsAndRejectsStray() {
        val u = 300.0
        // 투수 손(150, 120)에서 (110, 260), (200, 300)으로 날아온 공 두 개
        val a = doubleArrayOf(95.0, 118.0, 140.0, 290.0, 150.0, 125.0, 115.0, 262.0)
        val b = doubleArrayOf(145.0, 118.0, 220.0, 320.0, 150.0, 122.0, 200.0, 300.0)
        assertNull(RegionFit.fit(listOf(a), u, 300.0, 400.0)) // 하나로는 모자란다
        val box = RegionFit.fit(listOf(a, b), u, 300.0, 400.0)!!
        assertTrue(box.toList().toString(), box[0] <= 95 && box[1] <= 118 && box[2] >= 220 && box[3] >= 320)
        assertTrue(box.toList().toString(), box[0] >= 0 && box[2] <= 300 && box[3] <= 400)
        // 엉뚱한 곳에서 출발한 물체(예: 화면 구석)는 영역을 넓히지 않는다
        val stray = doubleArrayOf(5.0, 5.0, 60.0, 90.0, 10.0, 10.0, 50.0, 80.0)
        val box2 = RegionFit.fit(listOf(a, stray, b), u, 300.0, 400.0)!!
        assertEquals(box.toList(), box2.toList())
        // 출발점이 제각각이면 못 정한다
        assertNull(RegionFit.fit(listOf(a, stray), u, 300.0, 400.0))
    }

    /** 공이 날아오는 장면을 보고 감지 영역을 정한다: 투수 손부터 세 도착 자리까지 들어가야 한다. */
    @Test
    fun learnsRegionFromPitches() {
        for (fps in listOf(30.0, 60.0)) {
            val r = runGhostPitches(0.15, fps, logFlights = true)
            assertTrue("fps=$fps flights=${r.eng.flights.size}", r.eng.flights.size >= 2)
            val box = RegionFit.fit(r.eng.flights, 300.0, 300.0, 400.0)
            assertNotNull("fps=$fps", box)
            box!!
            // 손(150, 120)과 도착 자리(110, 260, 반지름 26) (200, 300, 18)가 들어간다
            assertTrue("fps=$fps ${box.toList()}", box[0] <= 110 - 26 && box[2] >= 200 + 18 && box[1] <= 120 && box[3] >= 300)
        }
    }

    companion object {
        const val GHOST_CYC = 2.0
        val YELLOW = 0xFF2ABCE0.toInt()
        val GREEN = 0xFF48D840.toInt() // R 40, G D8, B 48
        // (도착 x, 도착 y, 도착 반지름): 반지름이 코스마다 다르다
        val GHOST_PITCHES = listOf(Triple(110.0, 260.0, 26.0), Triple(200.0, 300.0, 18.0), Triple(150.0, 230.0, 22.0))
    }
}
