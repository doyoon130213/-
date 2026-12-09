package app.autohitter

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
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
        val tr = Tracker()
        // 지름이 초당 100px씩 커지는 다가오는 공. 지름 60px이 되는 시각 = 0.5초
        for (i in 0 until 10) {
            val t = i / 30.0
            tr.add(t, Ball(200f, 150f, ((10 + 100 * t) / 2).toFloat()))
        }
        assertEquals(0.5, tr.predictSize(60.0)!!, 0.005)
    }
}
