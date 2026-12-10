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

/**
 * 공이 들어올 자리를 알려 주는 원. 노란 원 = 스트라이크, 초록 원 = 볼(green).
 * solid = 진한 원(공이 도착할 자리에 공 크기로 그린 유령 공), 아니면 자리만 알려 주는 큰 원
 */
data class Marker(val x: Float, val y: Float, val r: Float, val solid: Boolean, val green: Boolean = false, val rgb: Int = 0)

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
     * 초록 계열인가: 연두~초록~청록. g가 가장 크고, 어느 정도 밝고 선명해야 한다.
     * 노랑(r이 g에 가깝다)과 하늘색(b가 g에 가깝다)은 제외한다.
     */
    private fun isGreenHue(r: Int, g: Int, b: Int): Boolean {
        if (g < 110 || g < r || g < b) return false
        val d = g - minOf(r, b)
        if (d < g * 0.3f) return false
        return if (r >= b) (r - b) < 0.8f * d else (b - r) <= 0.9f * d
    }

    /**
     * 공이 들어올 자리를 알려 주는 원을 찾는다. 노란 원 = 스트라이크, 초록 원 = 볼.
     *  - 진한 원(solid): 공이 도착할 자리에 '공 크기 그대로' 그려진 유령 공. 반지름은 진한 부분 넓이로 잰다.
     *  - 반투명한 큰 노란 원(가운데 '4FB' 같은 구종 글자): 자리만 알려 준다.
     * 진한 원이 있으면 그것을, 없으면 가장 큰 원을 돌려준다.
     * 초록은 색조(hue)로 넓게 받는다(연두~청록, 진하거나 연하거나 상관없이 초록 계열이면 된다).
     * 대신 잔디·화면 속 초록 표시와 헷갈리지 않게 모양을 까다롭게 본다:
     * 영역 가장자리에 걸치지 않고, 크기가 maxGreen 이하이며, 동그란 것만(반투명한 큰 원은 minGreenHint 이상일 때만).
     */
    fun findMarkers(
        px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, minD: Float, maxD: Float,
        maxGreen: Float = maxD, greenToo: Boolean = true, minGreenHint: Float = 0f,
    ): Marker? {
        val all = findMarkerBlobs(px, stride, rx, ry, rw, rh, minD, maxD, maxGreen, greenToo, minGreenHint)
        return all.firstOrNull { it.solid } ?: all.firstOrNull()
    }

    /**
     * 원 후보를 모두 돌려준다(큰 것부터, 최대 8개). 화면에 노란 표시나 초록 표시가 여러 개 있어도
     * 가장 큰 것 하나에 가려지지 않게 하나씩 따라가며 따져 볼 수 있다.
     */
    fun findMarkerBlobs(
        px: IntArray, stride: Int, rx: Int, ry: Int, rw: Int, rh: Int, minD: Float, maxD: Float,
        maxGreen: Float = maxD, greenToo: Boolean = true, minGreenHint: Float = 0f,
    ): List<Marker> {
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
                var code = 0
                val grn = greenToo && isGreenHue(r, g, b)
                if (ok && !grn) {
                    // 2 = 진한 노랑(유령 공의 몸통), 1 = 노란 느낌(반투명 원, 테두리 번짐)
                    code = if (r > 200 && g > 160 && b < 100) 2 else 1
                } else if (grn) {
                    // 5 = 진한 초록(몸통), 4 = 초록 느낌
                    code = if (g >= 150 && g - minOf(r, b) >= g * 0.45f) 5 else 4
                }
                mask[m++] = code.toByte()
                if (code != 0) any = true
            }
        }
        if (!any) return emptyList()
        val out = ArrayList<Marker>()
        for (s in 0 until n) {
            val sv = mask[s].toInt()
            if (sv == 0 || sv == 3) continue
            val green = sv >= 4
            var head = 0; var tail = 0
            queue[tail++] = s
            var cores = if (sv == 2 || sv == 5) 1 else 0
            mask[s] = 3
            var minX = Int.MAX_VALUE; var maxX = -1; var minY = Int.MAX_VALUE; var maxY = -1
            var cnt = 0; var sx = 0L; var sy = 0L
            var sr = 0L; var sg = 0L; var sb = 0L
            while (head < tail) {
                val c = queue[head++]
                val cx = c % rw; val cy = c / rw
                cnt++; sx += cx; sy += cy
                val pv = px[(ry + cy) * stride + rx + cx]
                sr += pv and 255; sg += (pv shr 8) and 255; sb += (pv shr 16) and 255
                if (cx < minX) minX = cx; if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy; if (cy > maxY) maxY = cy
                for (k in 0 until 4) {
                    val nx = cx + if (k == 0) -1 else if (k == 1) 1 else 0
                    val ny = cy + if (k == 2) -1 else if (k == 3) 1 else 0
                    if (nx < 0 || ny < 0 || nx >= rw || ny >= rh) continue
                    val j = ny * rw + nx
                    val mv = mask[j].toInt()
                    if (if (green) (mv == 4 || mv == 5) else (mv == 1 || mv == 2)) {
                        if (mv == 2 || mv == 5) cores++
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
            val solid = cores >= cnt * 0.5f && cores >= bw * bh * 0.45f
            if (green) {
                if (d > maxGreen) continue
                // 반투명한 큰 초록 원은 자리만 알려 주는 큰 원일 때만(작은 초록 점·잔디 조각은 제외)
                if (!solid && (bw + bh) / 4f < minGreenHint) continue
                // 영역 가장자리에 걸친 덩어리는 잘린 잔디·표시일 수 있다.
                if (minX == 0 || minY == 0 || maxX == rw - 1 || maxY == rh - 1) continue
            }
            // 동그란 원은 사각형을 약 79% 채운다. 꽉 찬 네모(화면의 표시 칸·배너)는 원이 아니다(노랑·초록 모두).
            if (cnt > bw * bh * 0.93f) continue
            val cx = rx + sx.toFloat() / cnt
            val cy = ry + sy.toFloat() / cnt
            val rgb = (0xFF shl 24) or ((sb / cnt).toInt() shl 16) or ((sg / cnt).toInt() shl 8) or (sr / cnt).toInt()
            out.add(
                if (solid) Marker(cx, cy, kotlin.math.sqrt(cores / Math.PI).toFloat(), true, green, rgb)
                else Marker(cx, cy, (bw + bh) / 4f, false, green, rgb),
            )
        }
        out.sortByDescending { it.r }
        return if (out.size > 8) out.subList(0, 8) else out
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
                            if ((lo >= 175 && hi - lo <= 80) || gold) out = 2
                            else if (hi >= 140) out = 1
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

    fun reset() {
        if (ts.isNotEmpty()) resets++
        ts.clear(); xs.clear(); ys.clear(); rs.clear(); areas.clear()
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

    /** 마지막으로 본 시각 */
    fun lastT(): Double = if (ts.isEmpty()) -1.0 else ts.last()

    /** 지금 기억하는 점들이 차지한 자리(공 반지름까지): [왼, 위, 오른, 아래, 처음 x, 처음 y, 끝 x, 끝 y] */
    fun extent(): DoubleArray? {
        if (ts.isEmpty()) return null
        var l = Double.MAX_VALUE; var t = Double.MAX_VALUE; var r = -Double.MAX_VALUE; var b = -Double.MAX_VALUE
        for (i in 0 until ts.size) {
            l = min(l, xs[i] - rs[i]); t = min(t, ys[i] - rs[i]); r = max(r, xs[i] + rs[i]); b = max(b, ys[i] + rs[i])
        }
        return doubleArrayOf(l, t, r, b, xs.first(), ys.first(), xs.last(), ys.last())
    }

    /** 처음 본 시각(지금 기억하는 것 중) */
    fun firstT(): Double = if (ts.isEmpty()) -1.0 else ts.first()

    /** 휘는 공 계산: 크기로 잰 깊이에 화면 위치를 곡선으로 맞춘 궤적(maxDeg: 화면 위치를 몇 차까지 휘게 볼지). 점이 4개 미만이면 null. */
    fun curveFit(maxDeg: Int): CurveFit? = CurveFitter.fit(ts, xs, ys, rs, maxDeg)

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

    /** 처음 본 뒤로 지난 시간 */
    fun span(): Double = if (ts.size < 2) 0.0 else ts.last() - ts.first()

    fun maxR(): Double = rs.maxOrNull() ?: 0.0

    /** 처음 대비 지금 넓이 비율(넓이를 모르면 0) */
    fun areaGrowth(): Double =
        if (areas.size < 2 || areas.first() <= 0 || areas.last() <= 0) 0.0 else areas.last() / areas.first()

    override fun toString(): String = ts.indices.joinToString(" ") {
        "t%.3f(%.0f,%.0f r%.1f)".format(ts[it], xs[it], ys[it], rs[it])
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
    private fun fit(v: ArrayDeque<Double>, deg: Int, wts: List<Double>? = null, from: Int = 0): DoubleArray {
        val m = deg + 1
        val a = Array(m) { DoubleArray(m + 1) }
        val t0 = ts.last()
        for (i in from until ts.size) {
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
            if (abs(a[col][col]) < 1e-12) return if (deg > 1) fit(v, deg - 1, wts, from).copyOf(m) else doubleArrayOf(v.last(), 0.0)
            for (r in 0 until m) {
                if (r == col) continue
                val f = a[r][col] / a[col][col]
                for (c in col..m) a[r][c] -= f * a[col][c]
            }
        }
        return DoubleArray(m) { a[it][m] / a[it][it] }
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
