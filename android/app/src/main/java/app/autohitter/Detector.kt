package app.autohitter

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max

/** 공 하나의 위치(중심)와 반지름. */
data class Ball(val x: Float, val y: Float, val r: Float)

/** 인식 설정. 크기 값은 모두 캡처 프레임 픽셀 기준이다. */
data class DetectParams(
    val motion: Boolean,
    val color: Int,          // 0xRRGGBB
    val tol: Int,            // 색 허용 범위 (채널별 최대 차이)
    val motionThresh: Int,   // 움직임 기준 밝기 차이
    val minD: Float,         // 공 최소 지름
    val maxD: Float,         // 공 최대 지름
    val moveOnly: Boolean = false,    // 색 모드에서 움직이는 것만 공으로 본다
    val preferRound: Boolean = false, // 동그란 것만 받고, 단서가 없으면 가장 동그란 것을 고른다
    val brightOnly: Boolean = false,  // 움직이는 것 중 가장 밝은 부분만 남긴다(흰 공 찾기용)
    val minFill: Float = 0.35f,       // 사각형 안을 이만큼은 채워야 덩어리로 인정
)

/**
 * 프레임에서 공을 찾는다.
 * 픽셀 배열은 RGBA_8888 버퍼를 little-endian Int로 읽은 값(0xAABBGGRR)이다.
 */
class Detector {
    private var bg = FloatArray(0)
    private var bgKey = -1L
    private var mask = ByteArray(0)
    private var queue = IntArray(0)

    fun reset() {
        bgKey = -1L
    }

    fun detect(
        px: IntArray, stride: Int,
        rx: Int, ry: Int, rw: Int, rh: Int,
        p: DetectParams, hint: Ball?,
    ): Ball? {
        if (rw <= 0 || rh <= 0) return null
        val n = rw * rh
        if (mask.size < n) {
            mask = ByteArray(n)
            queue = IntArray(n)
        }
        if (p.motion) {
            if (!motionMask(px, stride, rx, ry, rw, rh, p.motionThresh)) return null
            if (p.brightOnly) keepBrightest(px, stride, rx, ry, rw, rh)
        } else if (p.moveOnly) {
            // 움직임 마스크와 색 마스크가 둘 다 맞는 곳만 남긴다.
            if (!motionMask(px, stride, rx, ry, rw, rh, p.motionThresh)) return null
            colorMask(px, stride, rx, ry, rw, rh, p.color, p.tol, and = true)
            if (p.brightOnly) keepBrightest(px, stride, rx, ry, rw, rh)
        } else {
            colorMask(px, stride, rx, ry, rw, rh, p.color, p.tol, and = false)
        }
        return blobs(rx, ry, rw, rh, p, hint)
    }

    private fun colorMask(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, color: Int, tol: Int, and: Boolean) {
        val tr = (color shr 16) and 255
        val tg = (color shr 8) and 255
        val tb = color and 255
        var m = 0
        for (y in 0 until rh) {
            var i = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val v = px[i++]
                val ok = abs((v and 255) - tr) <= tol &&
                    abs(((v shr 8) and 255) - tg) <= tol &&
                    abs(((v shr 16) and 255) - tb) <= tol
                mask[m] = if (ok && (!and || mask[m].toInt() == 1)) 1 else 0
                m++
            }
        }
    }

    private fun gray(v: Int) = ((v and 255) * 77 + ((v shr 8) and 255) * 150 + ((v shr 16) and 255) * 29) shr 8

    /** 마스크된 곳 중 가장 밝은 값보다 30 이상 어두운 곳은 지운다(공이 흰 유니폼 앞을 지날 때 분리). */
    private fun keepBrightest(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int) {
        var top = 0
        for (y in 0 until rh) {
            val i0 = (ry + y) * stride + rx
            for (x in 0 until rw) if (mask[y * rw + x].toInt() == 1) top = max(top, gray(px[i0 + x]))
        }
        if (top < 170) return // 밝게 움직이는 게 없으면 그대로 둔다
        val cut = top - 30
        for (y in 0 until rh) {
            val i0 = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val m = y * rw + x
                if (mask[m].toInt() == 1 && gray(px[i0 + x]) < cut) mask[m] = 0
            }
        }
    }

    /** 배경(이동 평균)과 다른 곳을 움직임으로 본다. 첫 프레임은 배경만 만들고 false. */
    private fun motionMask(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, thresh: Int): Boolean {
        val n = rw * rh
        val key = (rx.toLong() shl 48) or (ry.toLong() shl 32) or (rw.toLong() shl 16) or rh.toLong()
        val init = key != bgKey || bg.size < n
        if (bg.size < n) bg = FloatArray(n)
        var m = 0
        for (y in 0 until rh) {
            var i = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val v = px[i++]
                val g = ((v and 255) * 77 + ((v shr 8) and 255) * 150 + ((v shr 16) and 255) * 29) shr 8
                if (init) {
                    bg[m] = g.toFloat()
                    mask[m] = 0
                } else {
                    val b = bg[m]
                    mask[m] = if (abs(g - b) > thresh) 1 else 0
                    bg[m] = b + (g - b) * 0.1f
                }
                m++
            }
        }
        bgKey = key
        return !init
    }

    /**
     * 노란 원(공이 들어올 자리를 알려 주는 표시)을 찾는다. 반투명해도 되도록 '노란 느낌'으로 판단한다.
     * 가장 큰 동그란 노란 덩어리의 중심과 반지름.
     */
    fun findMarker(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, minD: Float, maxD: Float): Ball? {
        val n = rw * rh
        if (mask.size < n) { mask = ByteArray(n); queue = IntArray(n) }
        var m = 0
        var any = false
        for (y in 0 until rh) {
            var i = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val v = px[i++]
                val r = v and 255; val g = (v shr 8) and 255; val b = (v shr 16) and 255
                val ok = r > 140 && g > 110 && r - b > 80 && g - b > 60 && abs(r - g) < 70
                mask[m++] = if (ok) 1 else 0
                if (ok) any = true
            }
        }
        if (!any) return null
        // 글자("4FB" 등)가 가운데를 가려도 되도록 채움 기준을 느슨하게 한다.
        return blobs(rx, ry, rw, rh, DetectParams(false, 0, 0, 0, minD, maxD, minFill = 0.3f), null)
    }

    /** 덩어리를 찾아 크기·모양이 공 같은 것 중 하나를 고른다. */
    private fun blobs(rx: Int, ry: Int, rw: Int, rh: Int, p: DetectParams, hint: Ball?): Ball? {
        var best: Ball? = null
        var bestScore = Double.NEGATIVE_INFINITY
        val n = rw * rh
        for (s in 0 until n) {
            if (mask[s].toInt() != 1) continue
            var head = 0
            var tail = 0
            queue[tail++] = s
            mask[s] = 2
            var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
            var count = 0; var sx = 0L; var sy = 0L
            while (head < tail) {
                val c = queue[head++]
                val cx = c % rw
                val cy = c / rw
                count++; sx += cx; sy += cy
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                if (cx > 0 && mask[c - 1].toInt() == 1) { mask[c - 1] = 2; queue[tail++] = c - 1 }
                if (cx < rw - 1 && mask[c + 1].toInt() == 1) { mask[c + 1] = 2; queue[tail++] = c + 1 }
                if (cy > 0 && mask[c - rw].toInt() == 1) { mask[c - rw] = 2; queue[tail++] = c - rw }
                if (cy < rh - 1 && mask[c + rw].toInt() == 1) { mask[c + rw] = 2; queue[tail++] = c + rw }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val d = max(bw, bh)
            if (d < p.minD || d > p.maxD) continue
            val ar = bw.toFloat() / bh
            if (ar < 0.4f || ar > 2.5f) continue
            val fill = count.toFloat() / (bw * bh)
            if (fill < p.minFill) continue
            // 동그란 것만: 원은 사각형 안을 약 78.5% 채우고 가로세로가 비슷하다(아주 작은 점은 봐준다).
            if (p.preferRound && d >= 5 && (fill < 0.55f || fill > 0.95f || ar < 0.7f || ar > 1.43f)) continue
            val b = Ball(rx + sx.toFloat() / count, ry + sy.toFloat() / count, (bw + bh) / 4f)
            val score = when {
                hint != null -> -hypot(b.x - hint.x, b.y - hint.y).toDouble()
                // 원은 사각형 안을 약 78.5% 채운다. 그에 가깝고 정사각형에 가까울수록 높은 점수.
                p.preferRound -> -(abs(count.toDouble() / (bw * bh) - 0.785) * 3 + abs(ln(ar.toDouble())))
                else -> count.toDouble()
            }
            if (score > bestScore) {
                bestScore = score
                best = b
            }
        }
        return best
    }
}

/** 픽셀(0xAABBGGRR) 도우미 */
object Px {
    /** (x, y) 주변 3x3의 평균 색을 0xRRGGBB로 */
    fun avgColor(px: IntArray, stride: Int, w: Int, h: Int, x: Int, y: Int): Int {
        var sr = 0; var sg = 0; var sb = 0; var n = 0
        for (dy in -1..1) for (dx in -1..1) {
            val xx = (x + dx).coerceIn(0, w - 1)
            val yy = (y + dy).coerceIn(0, h - 1)
            val v = px[yy * stride + xx]
            sr += v and 255; sg += (v shr 8) and 255; sb += (v shr 16) and 255; n++
        }
        return ((sr / n) shl 16) or ((sg / n) shl 8) or (sb / n)
    }

    private fun near(v: Int, rgb: Int, tol: Int) =
        abs((v and 255) - ((rgb shr 16) and 255)) <= tol &&
            abs(((v shr 8) and 255) - ((rgb shr 8) and 255)) <= tol &&
            abs(((v shr 16) and 255) - (rgb and 255)) <= tol

    /**
     * (x, y)를 누른 곳의 색과 비슷한 덩어리를 찾아 크기를 잰다.
     * 덩어리가 maxR보다 크면(배경 등) null.
     */
    fun measureBlob(px: IntArray, stride: Int, w: Int, h: Int, x: Int, y: Int, tol: Int, maxR: Int): Ball? {
        if (x !in 0 until w || y !in 0 until h) return null
        val seed = avgColor(px, stride, w, h, x, y)
        val size = 2 * maxR + 1
        val seen = BooleanArray(size * size)
        val queue = IntArray(size * size)
        var head = 0; var tail = 0
        val x0 = x - maxR; val y0 = y - maxR
        queue[tail++] = maxR * size + maxR
        seen[maxR * size + maxR] = true
        var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
        var count = 0; var sx = 0L; var sy = 0L
        while (head < tail) {
            val c = queue[head++]
            val lx = c % size; val ly = c / size
            if (lx == 0 || ly == 0 || lx == size - 1 || ly == size - 1) return null // 너무 큼
            count++; sx += lx; sy += ly
            if (lx < minX) minX = lx; if (lx > maxX) maxX = lx
            if (ly < minY) minY = ly; if (ly > maxY) maxY = ly
            for (k in 0 until 4) {
                val nx = lx + if (k == 0) -1 else if (k == 1) 1 else 0
                val ny = ly + if (k == 2) -1 else if (k == 3) 1 else 0
                val gx = x0 + nx; val gy = y0 + ny
                if (gx !in 0 until w || gy !in 0 until h) continue
                val i = ny * size + nx
                if (seen[i]) continue
                seen[i] = true
                if (near(px[gy * stride + gx], seed, tol)) queue[tail++] = i
            }
        }
        if (count < 4) return null
        return Ball(x0 + sx.toFloat() / count, y0 + sy.toFloat() / count, (maxX - minX + maxY - minY + 2) / 4f)
    }
}

/**
 * 움직이는 공을 지켜보며 공의 색과 크기를 스스로 알아낸다.
 * 같은 물체를 5번 이상, 충분히 빠르게 움직이는 것으로 확인하면 결과를 돌려준다.
 */
class BallLearner(private val minSpeed: Double) {
    private val tr = Tracker(keep = 10, maxGap = 0.25)
    private val colors = ArrayList<Int>()
    private val diams = ArrayList<Float>()
    private var lastResets = 0

    fun reset() {
        tr.reset(); colors.clear(); diams.clear(); lastResets = tr.resets
    }

    fun last() = tr.last()

    /** 결과: (0xRRGGBB 색, 지름) */
    fun add(t: Double, ball: Ball?, color: Int): Pair<Int, Float>? {
        tr.add(t, ball)
        if (tr.resets != lastResets) {
            lastResets = tr.resets
            colors.clear(); diams.clear()
        }
        if (ball == null) return null
        colors.add(color); diams.add(ball.r * 2)
        if (colors.size < 5 || (tr.speed() < minSpeed && tr.growth() < 1.4)) return null
        fun med(f: (Int) -> Int) = colors.map(f).sorted()[colors.size / 2]
        val r = med { (it shr 16) and 255 }
        val g = med { (it shr 8) and 255 }
        val b = med { it and 255 }
        return Pair((r shl 16) or (g shl 8) or b, diams.sorted()[diams.size / 2])
    }
}

/** 최근 위치들로 공의 궤적을 맞추고, 타격 지점에 언제 오는지 예측한다. 시간 단위는 초. */
class Tracker(private val keep: Int = 8, private val maxGap: Double = 0.2) {
    private val ts = ArrayDeque<Double>()
    private val xs = ArrayDeque<Double>()
    private val ys = ArrayDeque<Double>()
    private val rs = ArrayDeque<Double>()

    val size get() = ts.size
    /** 궤적을 처음부터 다시 시작한 횟수 */
    var resets = 0
        private set

    fun reset() {
        if (ts.isNotEmpty()) resets++
        ts.clear(); xs.clear(); ys.clear(); rs.clear()
    }

    /** 현재 속력 (px/s). 점이 3개 미만이면 0. */
    fun speed(): Double {
        if (ts.size < 3) return 0.0
        return hypot(fit(xs, 1)[1], fit(ys, 1)[1])
    }

    fun last(): Ball? =
        if (ts.isEmpty()) null else Ball(xs.last().toFloat(), ys.last().toFloat(), rs.last().toFloat())

    fun add(t: Double, b: Ball?) {
        if (ts.isNotEmpty() && t - ts.last() > maxGap) reset()
        if (b == null) return
        if (ts.size >= 3) {
            // 예측에서 너무 벗어나면 다른 물체로 보고 새로 시작한다.
            val cx = fit(xs, 1)
            val cy = fit(ys, 1)
            val dt = t - ts.last()
            val err = hypot(ev(cx, dt) - b.x, ev(cy, dt) - b.y)
            val step = hypot(xs.last() - xs[xs.size - 2], ys.last() - ys[ys.size - 2])
            if (err > max(5.0 * b.r, 2 * step + 20)) reset()
        }
        ts.addLast(t); xs.addLast(b.x.toDouble()); ys.addLast(b.y.toDouble()); rs.addLast(b.r.toDouble())
        if (ts.size > keep) {
            ts.removeFirst(); xs.removeFirst(); ys.removeFirst(); rs.removeFirst()
        }
    }

    /**
     * 공이 (hx, hy)에 가장 가까워지는 시각. radius 밖으로 지나가거나 horizon 안에 오지 않으면 null.
     * 이미 지나갔다면 과거 시각이 나올 수 있다(호출하는 쪽에서 버린다).
     */
    fun predictHit(hx: Double, hy: Double, radius: Double, curve: Boolean, horizon: Double = 1.0): Double? {
        if (ts.size < 3) return null
        val lx = fit(xs, 1)
        val ly = fit(ys, 1)
        if (hypot(lx[1], ly[1]) < 30.0) return null // 거의 멈춰 있는 물체
        val deg = if (curve && ts.size >= 5) 2 else 1
        val cx = if (deg == 1) lx else fit(xs, deg)
        val cy = if (deg == 1) ly else fit(ys, deg)
        var bestD = Double.MAX_VALUE
        var bestS = 0.0
        var s = -0.2
        while (s <= horizon) {
            val d = hypot(ev(cx, s) - hx, ev(cy, s) - hy)
            if (d < bestD) { bestD = d; bestS = s }
            s += 0.001
        }
        if (bestD > radius) return null
        if (bestS > horizon - 0.002) return null
        return ts.last() + bestS
    }

    /**
     * 원근을 고려한 도착 예측. 3D에서 곧게 날아오는 공은 화면에서
     *   1/r, x/r, y/r 가 시간에 대해 직선이 된다(가까워질수록 빨라지고 커지는 것까지 맞춘다).
     * 공이 (hx, hy)에 가장 가까워지는 시각을 돌려준다.
     */
    fun predictHitPersp(hx: Double, hy: Double, radius: Double, curve: Boolean, horizon: Double = 1.0): Double? {
        if (ts.size < 4) return null
        // 작은 공일수록 크기 오차가 1/r에 크게 번지므로, 큰(가까운) 측정값에 더 무게를 둔다(가중치 r^4).
        val wf = fit(ArrayDeque(rs.map { 1.0 / max(it, 0.5) }), 1, rs.map { it * it * it * it })
        val t0 = ts.last()
        val us = ArrayDeque<Double>()
        val vs = ArrayDeque<Double>()
        for (i in ts.indices) {
            val w = ev(wf, ts[i] - t0)
            if (w <= 0) return predictHit(hx, hy, radius, curve, horizon)
            us.addLast(xs[i] * w)
            vs.addLast(ys[i] * w)
        }
        val deg = if (curve && ts.size >= 6) 2 else 1
        val cu = fit(us, deg)
        val cv = fit(vs, deg)
        var bestD = Double.MAX_VALUE
        var bestS = 0.0
        var s = -0.2
        var end = horizon
        while (s <= horizon) {
            val w = ev(wf, s)
            if (w <= 1e-6) { end = s; break } // 공이 화면 앞까지 왔다
            val d = hypot(ev(cu, s) / w - hx, ev(cv, s) / w - hy)
            if (d < bestD) { bestD = d; bestS = s }
            s += 0.001
        }
        if (bestD > radius) return null
        if (bestS > end - 0.002) return null
        return t0 + bestS
    }

    /** 처음 대비 지금 공 크기 비율 */
    fun growth(): Double = if (rs.size < 2) 1.0 else rs.last() / max(rs.first(), 0.5)

    /**
     * 공 지름이 targetD에 도달하는 시각(다가오는 공).
     * 화면 속 크기는 거리에 반비례하므로(원근), 1/반지름이 시간에 따라 직선으로 줄어든다고 보고 맞춘다.
     */
    fun predictSize(targetD: Double, horizon: Double = 1.0): Double? {
        if (ts.size < 3) return null
        val inv = ArrayDeque(rs.map { 1.0 / max(it, 0.5) })
        val c = fit(inv, 1, rs.map { it * it * it * it })
        val goal = 2.0 / targetD
        if (c[0] <= goal) return ts.last()
        if (c[1] >= 0) return null // 커지지 않는 중
        val dt = (goal - c[0]) / c[1]
        if (dt > horizon) return null
        return ts.last() + dt
    }

    private fun ev(c: DoubleArray, t: Double): Double {
        var v = 0.0
        var p = 1.0
        for (k in c.indices) { v += c[k] * p; p *= t }
        return v
    }

    /** 마지막 시각을 0으로 둔 다항식 최소제곱 맞춤. 계수는 낮은 차수부터. */
    private fun fit(v: ArrayDeque<Double>, deg: Int, wts: List<Double>? = null): DoubleArray {
        val m = deg + 1
        val a = Array(m) { DoubleArray(m + 1) }
        val t0 = ts.last()
        for (i in ts.indices) {
            val t = ts[i] - t0
            val pw = DoubleArray(2 * m)
            pw[0] = 1.0
            for (k in 1 until 2 * m) pw[k] = pw[k - 1] * t
            val wt = wts?.get(i) ?: 1.0
            for (r in 0 until m) {
                for (c in 0 until m) a[r][c] += wt * pw[r + c]
                a[r][m] += wt * v[i] * pw[r]
            }
        }
        for (col in 0 until m) {
            var piv = col
            for (r in col + 1 until m) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            val tmp = a[col]; a[col] = a[piv]; a[piv] = tmp
            if (abs(a[col][col]) < 1e-12) return if (deg > 1) fit(v, deg - 1, wts).copyOf(m) else doubleArrayOf(v.last(), 0.0)
            for (r in 0 until m) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..m) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(m) { a[it][m] / a[it][it] }
    }
}
