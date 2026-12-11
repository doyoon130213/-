package app.autohitter

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/** 공 하나의 위치(중심)와 반지름. a = 덩어리 넓이(픽셀 수, 모르면 0) */
data class Ball(val x: Float, val y: Float, val r: Float, val a: Float = 0f)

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

/** 공 찾기 설정(v1.4). 크기는 캡처 프레임 픽셀 기준. */
data class FindParams(
    val mode: Int,           // WHITE: 흰 공, COLOR: 지정한 색, MOTION: 움직이는 것 아무거나
    val color: Int,          // 0xRRGGBB (COLOR일 때)
    val tol: Int,
    val motionThresh: Int,
    val minD: Float,
    val maxD: Float,
    val moveOnly: Boolean = true,
) {
    companion object {
        const val WHITE = 0
        const val COLOR = 1
        const val MOTION = 2
    }
}

/** 표시 원 색 */
private const val YELLOW = 1
private const val GREEN = 2
/** 한 번에 기억할 원 모양 덩어리 수 */
private const val MAX_BLOBS = 32

/**
 * 노란 원. solid = 진한 원(공이 도착할 자리에 공 크기로 그린 유령 공), 아니면 자리만 알려 주는 큰 원.
 * green = 초록 원(게임이 '볼'일 때 초록색으로 띄운다).
 */
data class Marker(val x: Float, val y: Float, val r: Float, val solid: Boolean, val green: Boolean = false) {
    /** 같은 자리·같은 모양인지(늘 그 자리에 있는 배경 무늬를 알아보는 데 쓴다) */
    fun sameSpot(o: Marker) = solid == o.solid && green == o.green &&
        hypot(x - o.x, y - o.y) <= max(3f, r * 0.2f) && abs(r - o.r) <= max(2f, r * 0.2f)
}

/** 공 후보: 위치·크기(짧은 지름 기준), 픽셀 수, 확실한 부분 비율, 길쭉함, 공다움 점수 */
data class Cand(val ball: Ball, val count: Int, val seedFrac: Float, val elong: Float, val score: Float)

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
     * 노란 원(공이 들어올 자리)을 찾는다. 초록 원(볼)도 같은 방법으로 찾아 green으로 표시한다.
     *  - 진한 노란 원(solid): 공이 도착할 자리에 '공 크기 그대로' 그려진 유령 공. 반지름은 진한 부분 넓이로 잰다.
     *  - 반투명한 큰 원(가운데 '4FB' 같은 구종 글자): 자리만 알려 준다.
     * 진한 원이 있으면 그것을, 없으면 가장 큰 원을 돌려준다.
     * skip과 같은 자리·모양인 것(늘 떠 있는 배경 무늬)은 고르지 않는다. 찾은 원 모양은 전부 [markerBlobs]에 담긴다.
     */
    fun findMarkers(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, minD: Float, maxD: Float,
                    skip: List<Marker> = emptyList()): Marker? {
        markerBlobs.clear()
        val n = rw * rh
        if (mask.size < n) { mask = ByteArray(n); queue = IntArray(n) }
        var m = 0
        var any = false
        for (y in 0 until rh) {
            var i = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val v = px[i++]
                val r = v and 255; val g = (v shr 8) and 255; val b = (v shr 16) and 255
                // 1 = 노란 느낌(반투명 원, 테두리 번짐), 2 = 진한 노랑(유령 공의 몸통)
                // 5 = 초록 느낌, 6 = 진한 초록. (3 = 이미 본 곳)
                mask[m++] = when (markerColor(r, g, b)) {
                    YELLOW -> if (r > 200 && g > 160 && b < 100) 2 else 1
                    GREEN -> if (g > 170 && g - min(r, b) > 100) 6 else 5
                    else -> 0
                }.toByte()
                if (mask[m - 1].toInt() != 0) any = true
            }
        }
        if (!any) return null
        var bestSolid: Marker? = null
        var bestAny: Marker? = null
        var bestSolidN = 0
        var bestAnyN = 0
        for (s in 0 until n) {
            if (mask[s].toInt() == 0 || mask[s].toInt() == 3) continue
            var head = 0; var tail = 0
            queue[tail++] = s
            // 같은 색끼리만 한 덩어리로 본다
            val green = mask[s].toInt() >= 5
            val lo = if (green) 5 else 1
            val coreV = lo + 1
            var cores = if (mask[s].toInt() == coreV) 1 else 0
            mask[s] = 3
            var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
            var cnt = 0; var sx = 0L; var sy = 0L
            while (head < tail) {
                val c = queue[head++]
                val cx = c % rw; val cy = c / rw
                cnt++; sx += cx; sy += cy
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                for (k in 0 until 4) {
                    val nx = cx + if (k == 0) -1 else if (k == 1) 1 else 0
                    val ny = cy + if (k == 2) -1 else if (k == 3) 1 else 0
                    if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue
                    val j = ny * rw + nx
                    val mv = mask[j].toInt()
                    if (mv == lo || mv == coreV) {
                        if (mv == coreV) cores++
                        mask[j] = 3
                        queue[tail++] = j
                    }
                }
            }
            val bw = maxX - minX + 1; val bh = maxY - minY + 1
            val d = max(bw, bh)
            if (d < minD || d > maxD) continue
            val ar = bw.toFloat() / bh
            if (ar < 0.6f || ar > 1.67f) continue
            if (cnt < bw * bh * 0.3f) continue
            val cx = rx + sx.toFloat() / cnt
            val cy = ry + sy.toFloat() / cnt
            val solid = cores >= cnt * 0.5f && cores >= bw * bh * 0.45f
            val mk = if (solid) Marker(cx, cy, kotlin.math.sqrt(cores / Math.PI).toFloat(), true, green)
            else Marker(cx, cy, (bw + bh) / 4f, false, green)
            if (markerBlobs.size < MAX_BLOBS) markerBlobs.add(mk)
            if (skip.any { it.sameSpot(mk) }) continue
            if (solid) {
                if (cores > bestSolidN) { bestSolidN = cores; bestSolid = mk }
            } else if (cnt > bestAnyN) { bestAnyN = cnt; bestAny = mk }
        }
        return bestSolid ?: bestAny
    }

    /** 마지막 [findMarkers]에서 찾은 원 모양 덩어리 전부(skip으로 뺀 것 포함) */
    val markerBlobs = ArrayList<Marker>()

    /**
     * 표시 원의 색: 노랑(색상 약 30~75도) 또는 초록(약 75~165도, 진한 초록).
     * 잔디처럼 흐린 초록(채도 0.4 아래)은 초록 원이 아니다.
     */
    private fun markerColor(r: Int, g: Int, b: Int): Int {
        if (r > 140 && g > 110 && r - b > 80 && g - b > 60 && abs(r - g) < 70 && 4 * (r - b) >= 3 * (g - b)) return YELLOW
        val mn = min(r, b)
        val c = g - mn
        if (g > 130 && g >= r && c > 70 && c * 100 >= g * 45 && 4 * abs(b - r) <= 3 * c) return GREEN
        return 0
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

    /**
     * 공 후보를 모두 찾는다(v1.4).
     * 공은 날아오면서 잔상 때문에 길쭉해지고 실밥 때문에 군데군데 끊기므로,
     *  - '확실한 곳'(씨앗: 하얗게 빛나는 곳)에서 출발해 '그럴듯한 곳'(움직이는 밝은 곳)까지 넓혀 덩어리를 만들고,
     *  - 모양은 타원으로 재서 짧은 지름을 공 지름으로 본다(잔상은 긴 쪽으로만 늘어난다).
     * 점수가 높은(공다운) 순서로 돌려준다.
     */
    fun findBalls(px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, p: FindParams, maxOut: Int = 8): List<Cand> {
        if (rw <= 0 || rh <= 0) return emptyList()
        val n = rw * rh
        if (mask.size < n) { mask = ByteArray(n); queue = IntArray(n) }
        val needMotion = p.mode == FindParams.MOTION || p.moveOnly
        if (needMotion) {
            if (!motionMask(px, stride, rx, ry, rw, rh, p.motionThresh)) return emptyList()
        }
        val tr = (p.color shr 16) and 255
        val tg = (p.color shr 8) and 255
        val tb = p.color and 255
        val tol2 = p.tol * 2
        var anySeed = false
        var m = 0
        for (y in 0 until rh) {
            var i = (ry + y) * stride + rx
            for (x in 0 until rw) {
                val v = px[i++]
                val mov = !needMotion || mask[m].toInt() == 1
                var out = 0
                if (mov) {
                    val r = v and 255; val g = (v shr 8) and 255; val b = (v shr 16) and 255
                    when (p.mode) {
                        FindParams.WHITE -> {
                            // 흰 공(실버·플래티넘처럼 살짝 색이 도는 공 포함)과 금색 공.
                            // 노란 원(공 올 자리)은 움직이지 않아서 '다가오는 공' 검사에서 걸러진다.
                            val lo = minOf(r, g, b); val hi = maxOf(r, g, b)
                            val gold = r >= 200 && g >= 150 && r - b >= 80
                            // 빨간 반투명 막(특별 공 때 게임이 스트라이크 존 둘레에 덮는다)에 물든 흰 공:
                            // 빨강은 그대로이고 초록·파랑이 고르게 줄어 '하얀 색'이 아니게 된다(실제 화면: 흰색 → 빨강 222, 초록·파랑 167).
                            val tinted = r >= 212 && g >= 150 && b >= 145 && abs(g - b) <= 25 && r - min(g, b) <= 80
                            // 공 둘레(배경과 섞인 곳)는 밝기도 어느 정도 있어야 한다: 막에 물든 어두운 배경(빨강만 140쯤)은 공이 아니다.
                            val lum = (r * 77 + g * 150 + b * 29) shr 8
                            if ((lo >= 175 && hi - lo <= 80) || gold || tinted) out = 2
                            else if (hi >= 140 && lum >= 100) out = 1
                        }
                        FindParams.COLOR -> {
                            val dr = abs(r - tr); val dg = abs(g - tg); val db = abs(b - tb)
                            if (dr <= p.tol && dg <= p.tol && db <= p.tol) out = 2
                            else if (dr <= tol2 && dg <= tol2 && db <= tol2) out = 1
                        }
                        else -> out = 2
                    }
                }
                mask[m++] = out.toByte()
                if (out == 2) anySeed = true
            }
        }
        if (!anySeed) return emptyList()
        val res = ArrayList<Cand>()
        for (s in 0 until n) {
            if (mask[s].toInt() != 2) continue
            var head = 0; var tail = 0
            queue[tail++] = s
            mask[s] = 3
            var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
            var cnt = 0; var seeds = 0
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0
            while (head < tail) {
                val c = queue[head++]
                val cx = c % rw; val cy = c / rw
                cnt++
                sx += cx; sy += cy; sxx += cx.toDouble() * cx; syy += cy.toDouble() * cy; sxy += cx.toDouble() * cy
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                // 8방향으로 넓힌다(실밥 같은 가는 틈을 건너도록)
                for (dy in -1..1) {
                    val yy = cy + dy
                    if (yy < 0 || yy >= rh) continue
                    for (dx in -1..1) {
                        val xx = cx + dx
                        if (xx < 0 || xx >= rw) continue
                        val k = yy * rw + xx
                        val mv = mask[k].toInt()
                        if (mv == 1 || mv == 2) {
                            if (mv == 2) seeds++
                            mask[k] = 3
                            queue[tail++] = k
                        }
                    }
                }
            }
            seeds++ // 시작점
            val bw = maxX - minX + 1; val bh = maxY - minY + 1
            val mx = sx / cnt; val my = sy / cnt
            val cxx = sxx / cnt - mx * mx + 1.0 / 12
            val cyy = syy / cnt - my * my + 1.0 / 12
            val cxy = sxy / cnt - mx * my
            val tr2 = (cxx + cyy) / 2
            val det = kotlin.math.sqrt(max(0.0, (cxx - cyy) * (cxx - cyy) / 4 + cxy * cxy))
            val l1 = tr2 + det; val l2 = max(1e-6, tr2 - det)
            val major = 4 * kotlin.math.sqrt(l1)
            val minor = 4 * kotlin.math.sqrt(l2)
            val small = cnt < 16
            val d = if (small) max(bw, bh).toDouble() else minor
            if (d < p.minD || d > p.maxD) continue
            val elong = if (small) max(bw, bh).toDouble() / min(bw, bh) else major / minor
            val ellFill = if (small) 1.0 else cnt / (Math.PI / 4 * major * minor)
            if (elong > 3.2) continue
            if (!small && (ellFill < 0.55 || ellFill > 1.5)) continue
            val seedFrac = seeds.toDouble() / cnt
            val score = -abs(ln(ellFill)) * 2 - ln(elong) * 0.7 + seedFrac
            res.add(Cand(Ball((rx + mx).toFloat(), (ry + my).toFloat(), (d / 2).toFloat(), cnt.toFloat()), cnt, seedFrac.toFloat(), elong.toFloat(), score.toFloat()))
        }
        res.sortByDescending { it.score }
        return if (res.size > maxOut) res.subList(0, maxOut) else res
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

/** 스트라이크 존(게임의 흰 네모). 좌표는 선 한가운데. */
data class Zone(val l: Float, val t: Float, val r: Float, val b: Float) {
    val w get() = r - l
    val h get() = b - t
    /** 점이 네모 밖으로 얼마나 나가 있는지(px). 네모 안이면 0 */
    fun outside(x: Float, y: Float): Float = hypot(max(0f, max(l - x, x - r)), max(0f, max(t - y, y - b)))
    fun grow(mx: Float, my: Float = mx) = Zone(l - mx, t - my, r + mx, b + my)
    fun scale(s: Float) = Zone(l * s, t * s, r * s, b * s)
    fun same(o: Zone, tol: Float) = abs(l - o.l) <= tol && abs(t - o.t) <= tol && abs(r - o.r) <= tol && abs(b - o.b) <= tol

    /**
     * 노란/초록 원을 찾을 곳(x, y, 폭, 높이): 네모 둘레를 넓게 잡는다(볼은 원이 네모 밖에 뜬다).
     * 화면(w×h) 안으로 자른다. 남는 게 없으면 null.
     */
    fun markArea(w: Int, h: Int): IntArray? {
        val g = grow(this.w * MARK_GROW_X, this.h * MARK_GROW_Y)
        val x0 = max(0, g.l.toInt()); val y0 = max(0, g.t.toInt())
        val x1 = min(w, g.r.toInt()); val y1 = min(h, g.b.toInt())
        return if (x1 > x0 && y1 > y0) intArrayOf(x0, y0, x1 - x0, y1 - y0) else null
    }

    companion object {
        /** 원 찾는 곳: 네모 폭의 절반, 높이의 30%만큼 바깥까지 */
        const val MARK_GROW_X = 0.5f
        const val MARK_GROW_Y = 0.3f
    }
}

/**
 * 화면에서 스트라이크 존(가는 흰 선 네 개로 그린 세로로 긴 네모)을 찾는다.
 * 1) 줄마다 위아래보다 밝은 '가는 흰 가로선'을 찾고 2) 폭이 맞는 위·아래 가로선 짝마다
 * 3) 양 끝을 잇는 '가는 흰 세로선'이 대부분 이어지는지 본다. 가장 또렷한 네모를 돌려준다.
 * (넓은 흰 덩어리 = 유니폼 등은 양옆도 밝아서 '가는 선'으로 잡히지 않는다)
 */
object ZoneFinder {
    private const val MIN_LUM = 115
    private const val MAX_SAT = 70
    private const val CONTRAST = 38
    /** 화면이 (빨간 반투명 막 등으로) 물들면 흰 선도 같은 색을 띤다: 채도가 이만큼까지면, R·G·B가 모두 양옆보다 TINT_STEP 넘게 밝을 때 흰 선 */
    private const val MAX_SAT_TINT = 110
    private const val TINT_STEP = 25

    private fun lum(v: Int) = ((v and 255) + 2 * ((v shr 8) and 255) + ((v shr 16) and 255)) shr 2

    /** i가 양쪽(±off)보다 밝은 흰 선 위의 점인지 */
    private fun ridge(px: IntArray, i: Int, off: Int): Boolean {
        val v = px[i]
        val r = v and 255; val g = (v shr 8) and 255; val b = (v shr 16) and 255
        val l = (r + 2 * g + b) shr 2
        if (l < MIN_LUM) return false
        val a = px[i - off]; val c = px[i + off]
        if (l - lum(a) < CONTRAST || l - lum(c) < CONTRAST) return false
        val sat = max(r, max(g, b)) - min(r, min(g, b))
        if (sat <= MAX_SAT) return true
        return sat <= MAX_SAT_TINT && whiter(r, g, b, a) && whiter(r, g, b, c)
    }

    /** (r, g, b)가 o보다 R·G·B 모두 밝은지(흰 선이 색 막 위에 겹친 모양) */
    private fun whiter(r: Int, g: Int, b: Int, o: Int) =
        r - (o and 255) >= TINT_STEP && g - ((o shr 8) and 255) >= TINT_STEP && b - ((o shr 16) and 255) >= TINT_STEP

    private class Line(val y: Int, val x0: Int, val x1: Int, val n: Int)

    /**
     * y0~y1 사이에서 x가 lo~hi 안에 있는 '가는 흰 세로선'을 찾는다(살짝 기울어도 됨).
     * [이어진 비율, 위끝 x, 아래끝 x] 또는 못 찾으면 null.
     */
    private fun side(px: IntArray, stride: Int, w: Int, d: Int, y0: Int, y1: Int, lo0: Int, hi0: Int): FloatArray? {
        val lo = max(d, lo0); val hi = min(w - d - 1, hi0)
        val nb = hi - lo + 1
        val ya = y0 + 2 * d; val yb = y1 - 2 * d
        val rows = yb - ya
        if (nb < 3 || rows < 12) return null
        val hit = BooleanArray(rows * nb)
        for (r in 0 until rows) {
            val base = (ya + r) * stride
            for (k in 0 until nb) hit[r * nb + k] = ridge(px, base + lo + k, d)
        }
        // 위·아래 1/4에서 가장 자주 나오는 x
        val q = rows / 4
        fun mode(r0: Int, r1: Int): Int {
            val hc = IntArray(nb)
            for (r in r0 until r1) for (k in 0 until nb) if (hit[r * nb + k]) hc[k]++
            var bk = -1; var bv = 0
            for (k in 0 until nb) {
                val v = hc[k] + (if (k > 0) hc[k - 1] else 0) + (if (k < nb - 1) hc[k + 1] else 0)
                if (v > bv) { bv = v; bk = k }
            }
            return bk
        }
        val kt = mode(0, q); val kb = mode(rows - q, rows)
        if (kt < 0 || kb < 0) return null
        val rt = q / 2f; val rbm = rows - q / 2f
        val tl = 1 + d / 2
        var n = 0
        for (r in 0 until rows) {
            val xe = Math.round(kt + (kb - kt) * (r - rt) / (rbm - rt))
            for (k in max(0, xe - tl)..min(nb - 1, xe + tl)) if (hit[r * nb + k]) { n++; break }
        }
        // 위·아래 가로선 높이에서의 x
        val xTop = lo + kt + (kb - kt) * (y0 - (ya + rt)) / (rbm - rt)
        val xBot = lo + kt + (kb - kt) * (y1 - (ya + rt)) / (rbm - rt)
        return floatArrayOf(n.toFloat() / rows, xTop, xBot)
    }

    fun find(px: IntArray, stride: Int, w: Int, h: Int, debug: ((String) -> Unit)? = null): Zone? {
        val short = min(w, h)
        val d = max(2, Math.round(short * 0.004f))
        val gap = max(2, Math.round(w * 0.006f))
        val minSeg = max(6, Math.round(w * 0.04f))
        val joinGap = Math.round(w * 0.08f)
        val minLine = w * 0.11f
        // 1) 가로선 후보
        val cand = ArrayList<Line>()
        val segs = ArrayList<IntArray>()
        for (y in max(d, (h * 0.2f).toInt()) until h - d) {
            val row = y * stride
            val off = stride * d
            segs.clear()
            var start = -1; var last = -10
            for (x in 0 until w) {
                if (!ridge(px, row + x, off)) continue
                if (start >= 0 && x - last > gap) {
                    if (last - start + 1 >= minSeg) segs.add(intArrayOf(start, last))
                    start = x
                } else if (start < 0) start = x
                last = x
            }
            if (start >= 0 && last - start + 1 >= minSeg) segs.add(intArrayOf(start, last))
            // 가려진 곳(투수 발, 표시 원)을 건너 이어 붙인다
            var i = 0
            while (i < segs.size) {
                var j = i
                var n = segs[i][1] - segs[i][0] + 1
                while (j + 1 < segs.size && segs[j + 1][0] - segs[j][1] <= joinGap) { j++; n += segs[j][1] - segs[j][0] + 1 }
                val x0 = segs[i][0]; val x1 = segs[j][1]
                if (x1 - x0 + 1 >= minLine && n >= (x1 - x0 + 1) * 0.6f) cand.add(Line(y, x0, x1, n))
                i = j + 1
            }
        }
        debug?.invoke("가로선 후보 ${cand.size}줄")
        if (cand.size < 2) return null
        // 같은 선이 몇 줄 두께로 잡힌 것은 가장 또렷한 줄 하나만
        cand.sortByDescending { it.n }
        val lines = ArrayList<Line>()
        for (c in cand) {
            if (lines.any { abs(it.y - c.y) <= 2 * d + 1 && min(it.x1, c.x1) - max(it.x0, c.x0) > 0 }) continue
            lines.add(c)
            if (lines.size >= 40) break
        }
        debug?.invoke("가로선: " + lines.joinToString(" ") { "y${it.y}[${it.x0}-${it.x1} n${it.n}]" })
        // 2) 위·아래 가로선 짝: 가로로 대부분 겹치고, 세로로 긴 네모가 되는 것
        var best: Zone? = null
        var bestScore = 0f
        for (a in lines) for (b in lines) {
            if (b.y <= a.y) continue
            val wa = (a.x1 - a.x0).toFloat(); val wb = (b.x1 - b.x0).toFloat()
            val ww = max(wa, wb)
            if (ww < w * 0.1f || ww > w * 0.6f) continue
            if (min(a.x1, b.x1) - max(a.x0, b.x0) < 0.75f * ww) continue
            val hh = (b.y - a.y).toFloat()
            if (hh < ww * 0.8f || hh > ww * 2.4f) continue
            // 3) 양옆 세로선(살짝 기울어도 된다)
            val tol = max(3 * d, Math.round(ww * 0.08f))
            val left = side(px, stride, w, d, a.y, b.y, min(a.x0, b.x0) - tol, max(a.x0, b.x0) + tol) ?: continue
            val right = side(px, stride, w, d, a.y, b.y, min(a.x1, b.x1) - tol, max(a.x1, b.x1) + tol) ?: continue
            debug?.invoke("짝 y${a.y}-y${b.y} [${a.x0}-${a.x1}]/[${b.x0}-${b.x1}] 왼쪽 %.2f 오른쪽 %.2f".format(left[0], right[0]))
            if (left[0] < 0.6f || right[0] < 0.6f) continue
            val l = min(left[1], left[2]); val r = max(right[1], right[2])
            if (r - l < ww * 0.8f) continue
            val score = left[0] + right[0] + (a.n + b.n) / (2 * ww)
            if (score <= bestScore) continue
            bestScore = score
            best = Zone(l, a.y.toFloat(), r, b.y.toFloat())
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
    private val areas = ArrayDeque<Double>()

    val size get() = ts.size
    /** 궤적을 처음부터 다시 시작한 횟수 */
    var resets = 0
        private set
    /** 처음 본 때·자리·크기(궤적을 새로 시작하면 다시 잡는다): 공이 어디서 나왔는지 볼 때 쓴다 */
    var bornT = 0.0
        private set
    var bornX = 0.0
        private set
    var bornY = 0.0
        private set
    var bornR = 0.0
        private set

    /** 맨 앞 점을 이미 버렸는지([dropStrayHead]는 궤적마다 한 번만) */
    private var headDropped = false

    fun reset() {
        if (ts.isNotEmpty()) resets++
        ts.clear(); xs.clear(); ys.clear(); rs.clear(); areas.clear()
        headDropped = false
    }

    /**
     * 궤적 맨 앞 점(maxDrop개까지)이 나머지 궤적과 안 맞으면 버린다. 버린 점 수를 돌려준다.
     * 던지기 바로 전 공 옆에서 반짝한 하얀 조각이 공 궤적의 첫 점으로 붙는 일이 있다(따라가기 시작할 땐 움직임을 몰라 멀리까지 이어 붙인다).
     * 그 점이 남아 있으면 궤적이 매끄럽지 않고 크기도 1/r 직선에서 벗어나 보여서, 그 점이 궤적에서 빠질 때까지 공을 늦게 알아챘다.
     * 앞의 점을 넣으면 원근 궤적에서 위치가 lim(px) 넘게 벗어나는데 빼면 lim 안쪽이고, minKeep개 이상 남을 때만 버린다(궤적마다 한 번).
     * 크기로는 판단하지 않는다: 커지는 빠르기가 줄어드는 투수 다리는 앞쪽 점이 빠지면 곧게 다가오는 공처럼 보일 수 있다.
     */
    fun dropStrayHead(curve: Boolean, maxDrop: Int, minKeep: Int, lim: Double): Int {
        if (headDropped) return 0
        val all = persp(curve) ?: return 0
        if (perspPosErr(all) <= lim) return 0
        for (k in 1..maxDrop) {
            if (ts.size - k < minKeep) break
            val p = persp(curve, k) ?: continue
            if (perspPosErr(p, k) > lim) continue
            val fromBirth = ts.first() == bornT
            repeat(k) { ts.removeFirst(); xs.removeFirst(); ys.removeFirst(); rs.removeFirst(); areas.removeFirst() }
            // 버린 점이 처음 본 점이었으면 남은 첫 점을 처음 본 때·자리·크기로 삼는다(잡티는 공이 나온 자리가 아니다)
            if (fromBirth) { bornT = ts.first(); bornX = xs.first(); bornY = ys.first(); bornR = rs.first() }
            headDropped = true
            return k
        }
        return 0
    }

    /** 현재 속력 (px/s). 점이 3개 미만이면 0. */
    fun speed(): Double {
        if (ts.size < 3) return 0.0
        val from = max(0, ts.size - 5)
        return hypot(fit(xs, 1, null, from)[1], fit(ys, 1, null, from)[1])
    }

    fun last(): Ball? =
        if (ts.isEmpty()) null else Ball(xs.last().toFloat(), ys.last().toFloat(), rs.last().toFloat())

    fun add(t: Double, b: Ball?) {
        if (ts.isNotEmpty() && t - ts.last() > maxGap) reset()
        if (b == null) return
        if (ts.size >= 3) {
            // 예측(최근 몇 점으로 이은 직선)에서 너무 벗어나면 다른 물체로 보고 새로 시작한다.
            val from = max(0, ts.size - 4)
            val cx = fit(xs, 1, null, from)
            val cy = fit(ys, 1, null, from)
            val dt = t - ts.last()
            val err = hypot(ev(cx, dt) - b.x, ev(cy, dt) - b.y)
            val step = hypot(xs.last() - xs[xs.size - 2], ys.last() - ys[ys.size - 2])
            if (err > max(5.0 * b.r, 2 * step + 20)) reset()
        }
        if (ts.isEmpty()) { bornT = t; bornX = b.x.toDouble(); bornY = b.y.toDouble(); bornR = b.r.toDouble() }
        ts.addLast(t); xs.addLast(b.x.toDouble()); ys.addLast(b.y.toDouble()); rs.addLast(b.r.toDouble()); areas.addLast(b.a.toDouble())
        if (ts.size > keep) {
            ts.removeFirst(); xs.removeFirst(); ys.removeFirst(); rs.removeFirst(); areas.removeFirst()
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

    /**
     * 원근 궤적 맞춤 결과. 1/r, x/r, y/r 가 시간에 대해 직선(휘는 공은 x/r, y/r 2차)이라고 보고 맞춘다.
     * 시간은 마지막 관측 시각(t0)부터 잰 초(s). from: 이 번째 점부터만 쓴다(앞의 점은 빼고 맞춘다).
     */
    fun persp(curve: Boolean, from: Int = 0): Persp? {
        if (ts.size - from < 4) return null
        val wf = fit(ArrayDeque(rs.map { 1.0 / max(it, 0.5) }), 1, rs.map { it * it * it * it }, from)
        val t0 = ts.last()
        val us = ArrayDeque<Double>()
        val vs = ArrayDeque<Double>()
        for (i in ts.indices) {
            val w = ev(wf, ts[i] - t0)
            if (i >= from && w <= 0) return null
            us.addLast(xs[i] * w)
            vs.addLast(ys[i] * w)
        }
        // x/r 의 오차는 작은 공일수록 커서(위치 오차 ÷ r) 큰 공에 무게(r^2)를 준다.
        val wts = rs.map { it * it }
        // 휘는 공(2차)은 점이 충분하고 오래 봤을 때만: 짧은 궤적의 2차식은 멀리 내다볼 때 크게 빗나간다.
        val deg = if (curve && ts.size - from >= 8 && ts.last() - ts[from] >= 0.15) 2 else 1
        return Persp(t0, wf, fit(us, deg, wts, from), fit(vs, deg, wts, from))
    }

    /** 마지막으로 본 시각 */
    fun lastT(): Double = if (ts.isEmpty()) -1.0 else ts.last()

    /** t초에 공이 있을 것 같은 곳(최근 두 점으로 이어 본다) */
    fun expect(t: Double): Ball? {
        if (ts.isEmpty()) return null
        val n = ts.size
        if (n < 2) return last()
        val dt = ts[n - 1] - ts[n - 2]
        if (dt <= 0) return last()
        val k = (t - ts[n - 1]) / dt
        // 아주 작은 공은 크기 측정이 들쭉날쭉해서 커지는 비율을 믿지 않는다
        val g = if (rs[n - 2] >= 3) (rs[n - 1] / rs[n - 2]).coerceIn(0.7, 1.6) else 1.0
        return Ball(
            (xs[n - 1] + (xs[n - 1] - xs[n - 2]) * k).toFloat(),
            (ys[n - 1] + (ys[n - 1] - ys[n - 2]) * k).toFloat(),
            (rs[n - 1] * Math.pow(g, k.coerceIn(0.0, 3.0))).toFloat(),
        )
    }

    /**
     * 다가오는 정도: 1초에 공이 몇 배씩 커지는지에 해당하는 값(1/r 직선의 기울기 / 지금 값).
     * 0보다 크면 커지는 중. 점이 3개 미만이면 0.
     */
    fun approach(): Double {
        if (ts.size < 3) return 0.0
        val c = fit(ArrayDeque(rs.map { 1.0 / max(it, 0.5) }), 1, rs.map { it * it })
        return if (c[0] > 0) -c[1] / c[0] else 0.0
    }

    /** 1/r 직선에서 벗어난 정도(상대 오차의 평균). 작을수록 '곧게 다가오는 공'답다. */
    fun sizeFitErr(): Double {
        if (ts.size < 3) return 1.0
        val inv = ArrayDeque(rs.map { 1.0 / max(it, 0.5) })
        val wts = rs.map { it * it }
        val c = fit(inv, 1, wts)
        val t0 = ts.last()
        var e = 0.0
        var sw = 0.0
        // 작은 공은 크기 오차가 커서 덜 믿는다(무게 r^2)
        for (i in ts.indices) { e += wts[i] * abs(ev(c, ts[i] - t0) - inv[i]) / inv[i]; sw += wts[i] }
        return e / sw
    }

    /**
     * 최근(약 0.07초)에도 1/r 직선대로 커지고 있는지: 최근 기울기 ÷ 전체 기울기.
     * 진짜 공은 1에 가깝고, 커지다 멈춘 것(투수 몸, 장면 바뀜)은 0에 가깝다. 점이 모자라면 1.
     */
    fun recentGrowthRatio(): Double {
        if (ts.size < 4) return 1.0
        var from = ts.size - 3
        while (from > 0 && ts.last() - ts[from] < 0.07) from--
        val inv = ArrayDeque(rs.map { 1.0 / max(it, 0.5) })
        val all = fit(inv, 1, rs.map { it * it * it * it })
        val rec = fit(inv, 1, null, from)
        if (all[1] >= 0) return 0.0
        return rec[1] / all[1]
    }

    /**
     * 커지는 빠르기가 뒤로 갈수록 얼마나 남아 있는지: 뒤쪽 절반의 1/r 기울기 ÷ 앞쪽 절반의 1/r 기울기
     * (작은 공은 크기 오차가 커서 두 절반 모두 무게 r^2).
     * 곧게 다가오는 공은 1/r이 시간에 대해 직선이라 1 언저리다. 던질 때 드러나 빠르게 커지다 느려지는
     * 투수 다리 같은 것은 0에 가깝다. 점이 5개보다 적으면 1, 앞쪽 절반이 커지지 않았으면 무한대(판단하지 않음).
     */
    fun growthKeep(): Double {
        val n = ts.size
        if (n < 5) return 1.0
        val h = (n + 1) / 2
        val inv = ArrayDeque(rs.map { 1.0 / max(it, 0.5) })
        val wts = rs.map { it * it }
        val early = fit(inv, 1, wts, 0, h)[1]
        val late = fit(inv, 1, wts, n - h)[1]
        return if (early >= 0) Double.POSITIVE_INFINITY else late / early
    }

    /**
     * 원근 궤적에서 관측 위치가 벗어난 정도(px, 큰 공에 무게 r^2). from 번째 점부터 본다.
     * 진짜 공은 매끄럽게 날아와 1~2px 안쪽이고, 이리저리 튀는 잡티는 훨씬 크다.
     */
    fun perspPosErr(p: Persp, from: Int = 0): Double {
        var e = 0.0
        var sw = 0.0
        val t0 = ts.last()
        for (i in from until ts.size) {
            val s = ts[i] - t0
            val wt = rs[i] * rs[i]
            val dx = xs[i] - p.x(s)
            val dy = ys[i] - p.y(s)
            e += wt * (dx * dx + dy * dy)
            sw += wt
        }
        return if (sw > 0) kotlin.math.sqrt(e / sw) else 0.0
    }

    /** 처음 본 뒤로 지난 시간 */
    fun span(): Double = if (ts.size < 2) 0.0 else ts.last() - ts.first()

    fun maxR(): Double = rs.maxOrNull() ?: 0.0

    /**
     * 커진 정도를 잴 기준값: 첫 값. 다만 첫 값이 처음 BASE_N개 값 중 가장 크면 그 셋의 가운데값(점이 모자라면 첫 값).
     * 공은 처음 잡힐 때 투수 손·흰 유니폼이나 옆의 하얀 조각과 붙어 크게 재지기 쉽다. 그런 첫 점을 기준으로 삼으면
     * 공이 커진 정도를 작게 보아 '다가오는 공'으로 늦게 인정해(그 점이 궤적에서 빠질 때까지) 늦게 치거나 못 쳤다.
     * 늘 가운데값을 쓰면 깨끗하게 잡힌 공은 기준이 커져 한 장 늦게 인정하므로(30fps에서 30ms쯤 늦게 침) 첫 값이 튈 때만 바꾼다.
     */
    private fun base(q: ArrayDeque<Double>): Double {
        if (q.size <= BASE_N) return q.first()
        val a = q[0]; val b = q[1]; val c = q[2]
        return min(a, max(min(a, b), min(max(a, b), c)))
    }

    /** 처음(첫 값이 튀면 처음 세 점의 가운데값) 대비 지금 넓이 비율(넓이를 모르면 0) */
    fun areaGrowth(): Double {
        if (areas.size < 2) return 0.0
        val b = base(areas)
        return if (b <= 0 || areas.last() <= 0) 0.0 else areas.last() / b
    }

    override fun toString(): String = ts.indices.joinToString(" ") {
        "t%.3f(%.0f,%.0f r%.1f)".format(ts[it], xs[it], ys[it], rs[it])
    }

    /** 처음(첫 값이 튀면 처음 세 점의 가운데값) 대비 지금 공 크기 비율 */
    fun growth(): Double = if (rs.size < 2) 1.0 else rs.last() / max(base(rs), 0.5)

    /**
     * 공 반지름이 rr이 되는 시각. 반지름이 minR 이상인 마지막 점들(도착 가까이에서 잰 것)만으로 1/r 직선을 맞춘다.
     * 그런 점이 3개보다 적거나 커지지 않는 중이면 null. 두 번째 값은 맞춤 오차(상대값 평균).
     */
    fun timeAtRadius(rr: Double, minR: Double): Pair<Double, Double>? {
        var from = ts.size
        while (from > 0 && rs[from - 1] >= minR) from--
        if (ts.size - from < 3) return null
        val inv = ArrayDeque(rs.map { 1.0 / max(it, 0.5) })
        val c = fit(inv, 1, rs.map { it * it }, from)
        if (c[1] >= 0) return null
        val t0 = ts.last()
        var e = 0.0
        for (i in from until ts.size) e += abs(ev(c, ts[i] - t0) - inv[i]) / inv[i]
        return (t0 + (1.0 / rr - c[0]) / c[1]) to e / (ts.size - from)
    }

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

    /** 마지막 시각을 0으로 둔 다항식 최소제곱 맞춤(점 from ~ to-1). 계수는 낮은 차수부터. */
    private fun fit(v: ArrayDeque<Double>, deg: Int, wts: List<Double>? = null, from: Int = 0, to: Int = ts.size): DoubleArray {
        val m = deg + 1
        val a = Array(m) { DoubleArray(m + 1) }
        val t0 = ts.last()
        for (i in from until to) {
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
            if (abs(a[col][col]) < 1e-12) return if (deg > 1) fit(v, deg - 1, wts, from, to).copyOf(m) else doubleArrayOf(v.last(), 0.0)
            for (r in 0 until m) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..m) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(m) { a[it][m] / a[it][it] }
    }

    companion object {
        /** 첫 값이 튀었는지 볼 처음 점 수(3으로 고정: 가운데값을 바로 구한다) */
        const val BASE_N = 3
    }
}

/** 원근 궤적: 시각 s(마지막 관측부터 초)에서의 공 위치·반지름 */
class Persp(val t0: Double, private val w: DoubleArray, private val u: DoubleArray, private val v: DoubleArray) {
    private fun ev(c: DoubleArray, t: Double): Double {
        var r = 0.0
        var p = 1.0
        for (k in c.indices) { r += c[k] * p; p *= t }
        return r
    }
    fun wAt(s: Double) = ev(w, s)
    fun r(s: Double) = 1.0 / wAt(s)
    fun x(s: Double) = ev(u, s) / wAt(s)
    fun y(s: Double) = ev(v, s) / wAt(s)

    /** 공이 화면 앞(카메라)까지 오는 시각. 그 뒤는 의미가 없다. */
    fun sEnd(horizon: Double): Double {
        if (w[1] >= 0) return horizon
        val s = -w[0] / w[1]
        return if (s < horizon) s - 0.002 else horizon
    }

    /** 반지름이 rr이 되는 시각. 커지지 않는 중이면 null. */
    fun sAtRadius(rr: Double): Double? {
        if (w[1] >= 0 || rr <= 0) return null
        return (1.0 / rr - w[0]) / w[1]
    }

    /** (hx, hy)에 가장 가까워지는 시각과 그때 거리 */
    fun closest(hx: Double, hy: Double, lo: Double, hi: Double): Pair<Double, Double> {
        var bestD = Double.MAX_VALUE
        var bestS = lo
        var s = lo
        while (s <= hi) {
            val wv = wAt(s)
            if (wv <= 1e-9) break
            val d = hypot(ev(u, s) / wv - hx, ev(v, s) / wv - hy)
            if (d < bestD) { bestD = d; bestS = s }
            s += 0.001
        }
        return bestS to bestD
    }

    /** 화면에서 움직이는 빠르기(px/s) */
    fun speed(s: Double): Double {
        val h = 0.002
        return hypot(x(s + h) - x(s - h), y(s + h) - y(s - h)) / (2 * h)
    }

    /** 커지는 빠르기(1초에 ln r 이 얼마나 느는지) */
    fun growth(s: Double): Double = -w[1] / wAt(s)
}
