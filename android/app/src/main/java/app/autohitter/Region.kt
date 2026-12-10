package app.autohitter

import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 감지 영역 자동 인식.
 * 날아온 공들(Engine.flights)이 지나간 자리를 합쳐서, 투수 손부터 공이 도착하는 곳까지 들어가는 네모를 만든다.
 */
object RegionFit {
    /** 영역을 정하는 데 필요한 공의 수 */
    const val NEED = 2

    /**
     * flights: 공마다 [왼, 위, 오른, 아래, 처음 x, 처음 y, 끝 x, 끝 y] (프레임 좌표).
     * 돌려주는 값: [왼, 위, 오른, 아래] (같은 좌표). 공이 모자라거나 출발점이 제각각이면 null.
     */
    fun fit(flights: List<DoubleArray>, unit: Double, w: Double, h: Double, need: Int = NEED): IntArray? {
        if (flights.size < need) return null
        // 투수 손(출발점)이 비슷한 공끼리만 쓴다: 엉뚱한 곳에서 날아온 물체는 거른다.
        var group: List<DoubleArray> = emptyList()
        for (a in flights) {
            val g = flights.filter { hypot(it[4] - a[4], it[5] - a[5]) <= unit * 0.25 }
            if (g.size > group.size) group = g
        }
        if (group.size < need) return null
        var l = Double.MAX_VALUE; var t = Double.MAX_VALUE; var r = -Double.MAX_VALUE; var b = -Double.MAX_VALUE
        for (f in group) {
            l = min(l, f[0]); t = min(t, f[1]); r = max(r, f[2]); b = max(b, f[3])
            // 처음 본 점은 공이 이미 손을 떠난 뒤다: 날아온 방향을 거슬러 조금 더 넓힌다.
            val bx = f[4] - (f[6] - f[4]) * 0.3
            val by = f[5] - (f[7] - f[5]) * 0.3
            l = min(l, bx); t = min(t, by); r = max(r, bx); b = max(b, by)
        }
        val m = unit * 0.05 + 0.1 * max(r - l, b - t)
        l -= m; t -= m; r += m; b += m
        // 너무 좁으면 가운데를 기준으로 넓힌다
        val minS = unit * 0.3
        if (r - l < minS) { val c = (l + r) / 2; l = c - minS / 2; r = c + minS / 2 }
        if (b - t < minS) { val c = (t + b) / 2; t = c - minS / 2; b = c + minS / 2 }
        val L = l.coerceIn(0.0, w - 1); val T = t.coerceIn(0.0, h - 1)
        val R = r.coerceIn(L + 1, w); val B = b.coerceIn(T + 1, h)
        return intArrayOf(L.toInt(), T.toInt(), R.toInt(), B.toInt())
    }
}
