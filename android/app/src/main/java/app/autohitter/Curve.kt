package app.autohitter

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 한 차수로 본 궤적: deg = 화면 위치를 몇 차로 봤는지, rms = 본 위치가 궤적에서 벗어난 정도(px, 큰 공에 무게),
 * score = 그럴듯하지 않은 정도(BIC, 작을수록 그럴듯. 가장 그럴듯한 궤적보다 CurveFitter.PLAUSIBLE 넘게 크면 거의 아니다)
 */
class CurveAlt(val deg: Int, val p: Persp, val rms: Double, val score: Double)

/**
 * 휘는 공 계산 결과(1.9).
 *  all: 차수별로 본 궤적. 그럴듯한 순서(BIC)라서 맨 앞이 고른 궤적이다.
 *    deg 1 = 곧게, 2 = 일정하게 휨(회전·중력), 3 = 점점 더 휨(늦게 확 꺾이는 공)
 *    고른 궤적이 노란 원을 비껴가면 엔진이 나머지 중에서 노란 원을 지나는 궤적을 찾는다.
 *  p, deg, rms: 고른 궤적
 */
class CurveFit(
    val all: List<CurveAlt>,
    private val v0: Double, private val v1: Double, private val c01: Double, private val w1: Double,
    /** 크기가 실제로 흩어진 정도 ÷ 오차 모형(분산 비율). 1보다 작으면 크기를 모형보다 정확하게 재고 있다. */
    private val sizeScatter: Double,
) {
    val p: Persp get() = all[0].p
    val deg: Int get() = all[0].deg
    val rms: Double get() = all[0].rms

    /** s초에 공이 있을 자리가 그럴듯한 다른 궤적들과 얼마나 다른지(px). 고른 궤적을 얼마나 믿을지 볼 때 쓴다. */
    fun spread(s: Double): Double {
        val x = p.x(s)
        val y = p.y(s)
        var m = 0.0
        for (a in all) {
            if (a.score > all[0].score + CurveFitter.PLAUSIBLE) continue
            m = max(m, hypot(a.p.x(s) - x, a.p.y(s) - y))
        }
        return m
    }

    /**
     * 깊이(크기)로 잡은 시각 s(마지막으로 본 때부터 초)의 오차(초).
     * 크기가 실제로 흩어진 만큼으로 잰다(깨끗하게 보이면 작고, 잔상·흐림으로 들쭉날쭉하면 크다).
     * 점이 적으면 흩어진 정도를 믿기 어려워 오차 모형 쪽으로 당긴다.
     */
    fun sdDepth(s: Double): Double {
        if (w1 >= 0) return 1.0
        return sqrt(max(0.0, v0 + s * s * v1 + 2 * s * c01) * sizeScatter) / -w1
    }
}

/**
 * 휘는 공 계산.
 * 공은 3D에서 일정한 빠르기로 다가오고(깊이가 시간에 대해 직선), 옆·위아래로는 곧게 또는 휘며 움직인다고 본다.
 *   깊이:  1/r = w0 + w1·s                          (s: 마지막으로 본 때부터 초)
 *   위치:  x = Px(s) / w(s) · w0,  y = Py(s) / w(s) · w0     (Px, Py: 1~3차 다항식)
 * 화면 위치를 w(s)로 나누는 것이 원근이다: 공이 가까워질수록 화면에서 빨라지고, 3D에서 휘는 양도 크게 보인다.
 * 그래서 화면에서는 '처음엔 거의 곧다가 마지막에 확 꺾이는' 공도 3D에서는 부드러운 곡선이 되어 차수 낮은 다항식으로 잡힌다.
 *
 * 깊이(다가오는 빠르기)는 공 크기로만 잰다. 화면 움직임이 빨라지는 것은 다가와서일 수도, 휘어서일 수도 있어
 * 위치로 깊이를 재면 휘는 공에서 틀린다(시뮬레이션으로 확인).
 * 위치 다항식의 차수는 높일수록 잘 맞지만 잡티까지 따라가므로, 오차가 충분히 줄어들 때만 높인다(BIC).
 * 다른 차수로 본 궤적도 버리지 않고 그럴듯한 순서로 같이 돌려준다.
 */
object CurveFitter {
    /** 크기 측정 오차: px + 비율 */
    const val SIG_R = 0.5
    const val SIG_RREL = 0.05
    /** 위치 측정 오차: px + 공 반지름 비율(큰 공은 잔상 때문에 중심이 흔들린다) */
    const val SIG_P = 0.6
    const val SIG_PREL = 0.08
    /** 크기 흩어짐을 믿는 정도: 자유도 PRIOR_DOF만큼은 오차 모형을 섞고, 아무리 깨끗해도 FLOOR 아래로는 안 본다 */
    const val PRIOR_DOF = 2.0
    const val SCATTER_FLOOR = 0.02
    /** BIC 차이가 이보다 크면 덜 그럴듯한 궤적은 거의 아니라고 본다(6 = '강한 증거') */
    const val PLAUSIBLE = 6.0

    fun fit(ts: List<Double>, xs: List<Double>, ys: List<Double>, rs: List<Double>, maxDeg: Int): CurveFit? {
        val n = ts.size
        if (n < 4) return null
        val t0 = ts[n - 1]
        val span = t0 - ts[0]
        val sc = max(span, 0.05) // 시간 눈금: 다항식 계산이 안정하도록 -1..0 쯤으로 맞춘다

        // 깊이: 1/r을 시간에 대한 직선으로(큰 공에 무게 r^4: 작은 공은 크기 오차가 1/r에 크게 번진다)
        var sw = 0.0; var st = 0.0; var stt = 0.0; var sv = 0.0; var stv = 0.0
        for (i in 0 until n) {
            val r = max(rs[i], 0.5)
            val wt = r * r * r * r
            val t = ts[i] - t0
            val v = 1.0 / r
            sw += wt; st += wt * t; stt += wt * t * t; sv += wt * v; stv += wt * t * v
        }
        val det = sw * stt - st * st
        if (det <= 0) return null
        val w0 = (stt * sv - st * stv) / det
        val w1 = (sw * stv - st * sv) / det
        if (w0 <= 0) return null
        // 그 직선의 오차(공분산): 크기 오차 모형으로 무게를 다시 매기고, 실제로 흩어진 만큼(카이제곱) 키운다.
        var a00 = 0.0; var a01 = 0.0; var a11 = 0.0; var chi = 0.0
        for (i in 0 until n) {
            val r = max(rs[i], 0.5)
            val e = (SIG_R + SIG_RREL * r) / (r * r) // 1/r의 오차
            val wt = 1 / (e * e)
            val t = ts[i] - t0
            a00 += wt; a01 += wt * t; a11 += wt * t * t
            val d = 1.0 / r - (w0 + w1 * t)
            chi += wt * d * d
        }
        val dt = a00 * a11 - a01 * a01
        val v0 = if (dt > 0) a11 / dt else 1.0
        val v1 = if (dt > 0) a00 / dt else 1.0
        val c01 = if (dt > 0) -a01 / dt else 0.0
        // 실제로 흩어진 정도(카이제곱/자유도). 점이 적으면 우연히 작게 나올 수 있어 모형(1) 쪽으로 섞는다.
        val dof = max(1, n - 2)
        val scatter = max(SCATTER_FLOOR, (chi + PRIOR_DOF * 1.0) / (dof + PRIOR_DOF))

        // 위치: 원근으로 펼친 값(x·w/w0)을 다항식으로. 무게는 위치 오차에 맞춘다.
        val s = DoubleArray(n) { (ts[it] - t0) / sc }
        val zx = DoubleArray(n)
        val zy = DoubleArray(n)
        val om = DoubleArray(n)
        for (i in 0 until n) {
            val f = (w0 + w1 * (ts[i] - t0)) / w0 // 1 + c·s
            if (f <= 0) return null
            zx[i] = xs[i] * f
            zy[i] = ys[i] * f
            val e = SIG_P + SIG_PREL * rs[i]
            om[i] = 1 / (e * e * f * f)
        }
        // 점이 적거나 짧게 봤으면 높은 차수는 쓰지 않는다(짧은 궤적의 곡선은 멀리 내다볼 때 크게 빗나간다).
        val top = when {
            maxDeg >= 3 && n >= 9 && span >= 0.15 -> 3
            maxDeg >= 2 && n >= 6 && span >= 0.08 -> 2
            else -> 1
        }
        val cx = Array(top + 1) { DoubleArray(it + 1) }
        val cy = Array(top + 1) { DoubleArray(it + 1) }
        val jd = DoubleArray(top + 1) { Double.MAX_VALUE }
        for (d in 1..top) {
            if (!polyFit(s, zx, zy, om, n, d, cx[d], cy[d])) continue
            var e = 0.0
            for (i in 0 until n) {
                val dx = zx[i] - ev(cx[d], s[i])
                val dy = zy[i] - ev(cy[d], s[i])
                e += om[i] * (dx * dx + dy * dy)
            }
            jd[d] = e
        }
        if (jd[1] == Double.MAX_VALUE) return null
        // 차수 고르기(BIC). 오차 크기는 가장 높은 차수로 잰 잡티 수준에 맞춘다.
        var hi = top
        while (jd[hi] == Double.MAX_VALUE) hi--
        val nObs = 2.0 * n
        val scale = max(1.0, jd[hi] / max(1.0, nObs - 2 * (hi + 1)))
        val alts = ArrayList<CurveAlt>()
        for (d in 1..hi) {
            if (jd[d] == Double.MAX_VALUE) continue
            val b = jd[d] / scale + 2 * (d + 1) * ln(nObs)
            val p = persp(t0, sc, w0, w1, cx[d], cy[d])
            var e = 0.0
            var sr = 0.0
            for (i in 0 until n) {
                val wt = rs[i] * rs[i]
                val t = ts[i] - t0
                val dx = xs[i] - p.x(t)
                val dy = ys[i] - p.y(t)
                e += wt * (dx * dx + dy * dy)
                sr += wt
            }
            alts.add(CurveAlt(d, p, if (sr > 0) sqrt(e / sr) else 0.0, b))
        }
        alts.sortBy { it.score }
        return CurveFit(alts, v0, v1, c01, w1, scatter)
    }

    /** 다항식 계수(눈금 시간)를 실제 시간(초)의 원근 궤적으로. x = Px/(w/w0) 이므로 u = x·w = w0·Px. */
    private fun persp(t0: Double, sc: Double, w0: Double, w1: Double, px: DoubleArray, py: DoubleArray): Persp {
        val u = DoubleArray(px.size)
        val v = DoubleArray(py.size)
        var f = 1.0
        for (r in px.indices) { u[r] = w0 * px[r] / f; v[r] = w0 * py[r] / f; f *= sc }
        return Persp(t0, doubleArrayOf(w0, w1), u, v)
    }

    private fun ev(c: DoubleArray, t: Double): Double {
        var v = 0.0
        var p = 1.0
        for (k in c.indices) { v += c[k] * p; p *= t }
        return v
    }

    /** 무게 있는 다항식 최소제곱(x, y 두 개를 한 번에). 풀 수 없으면 false. */
    private fun polyFit(s: DoubleArray, zx: DoubleArray, zy: DoubleArray, w: DoubleArray, n: Int, d: Int, ox: DoubleArray, oy: DoubleArray): Boolean {
        val k = d + 1
        val m = Array(k) { DoubleArray(k + 2) }
        for (i in 0 until n) {
            var pr = 1.0
            for (r in 0 until k) {
                var pc = pr
                val row = m[r]
                for (cc in 0 until k) { row[cc] += w[i] * pc; pc *= s[i] }
                row[k] += w[i] * zx[i] * pr
                row[k + 1] += w[i] * zy[i] * pr
                pr *= s[i]
            }
        }
        for (col in 0 until k) {
            var piv = col
            for (r in col + 1 until k) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            if (abs(m[piv][col]) < 1e-12) return false
            if (piv != col) { val t = m[col]; m[col] = m[piv]; m[piv] = t }
            for (r in 0 until k) {
                if (r == col) continue
                val f = m[r][col] / m[col][col]
                if (f == 0.0) continue
                for (cc in col until k + 2) m[r][cc] -= f * m[col][cc]
            }
        }
        for (r in 0 until k) { ox[r] = m[r][k] / m[r][r]; oy[r] = m[r][k + 1] / m[r][r] }
        return true
    }
}
