package app.autohitter

import android.content.Context

/** 설정값. 좌표·크기는 실제 화면 픽셀 기준. */
class Cfg(ctx: Context) {
    companion object {
        /** 노란 원도 없고 배운 것도 없을 때 '공이 도착한 크기' = 화면 짧은 변의 6% (게임 사진에서 도착 직전 공 5.6%) */
        const val AUTO_TARGET = 0.06f
        /** 기본 타이밍: 공이 도착하기 150ms 전에 누른다(게임은 스윙 시간만큼 미리 눌러야 맞는다. 사용자 확인 값) */
        const val DEFAULT_OFFSET = 150
    }

    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    @Volatile var regL = sp.getInt("regL", -1)
    @Volatile var regT = sp.getInt("regT", -1)
    @Volatile var regR = sp.getInt("regR", -1)
    @Volatile var regB = sp.getInt("regB", -1)
    @Volatile var hitX = sp.getFloat("hitX", -1f)
    @Volatile var hitY = sp.getFloat("hitY", -1f)
    @Volatile var motion = sp.getBoolean("motion", false)
    @Volatile var color = sp.getInt("color", 0xFFFFFF)
    @Volatile var tol = sp.getInt("tol", 40)
    @Volatile var motionThresh = sp.getInt("motionThresh", 30)
    @Volatile var minD = sp.getInt("minD", 3)
    @Volatile var maxD = sp.getInt("maxD", 0)        // 0 = 자동
    @Volatile var sizeMode = sp.getBoolean("sizeMode", true) // 공이 커지면(다가오는 공)
    @Volatile var radius = sp.getInt("radius", 150)
    @Volatile var target = sp.getInt("target", 0)    // 0 = 자동
    @Volatile var curve = sp.getBoolean("curve", true)
    @Volatile var offset = sp.getInt("offset", DEFAULT_OFFSET)
    @Volatile var cooldown = sp.getInt("cooldown", 800)
    @Volatile var hold = sp.getInt("hold", 20)
    @Volatile var guide = sp.getBoolean("guide", true)
    @Volatile var moveOnly = sp.getBoolean("moveOnly", true)   // 움직이는 것만 공으로
    @Volatile var useMarker = sp.getBoolean("useMarker", true) // 노란 원(공 올 자리) 쓰기
    @Volatile var tapMarker = sp.getBoolean("tapMarker", true) // 노란 원 자리를 탭
    @Volatile var ballSet = sp.getBoolean("ballSet", true)    // 공을 알려 줬는지(기본: 흰 공)
    /** 코스별로 배운 '도착할 때 공 크기' (SizeMap.encode) */
    @Volatile var sizeMap: String = sp.getString("sizeMap", "") ?: ""
    /** 스트라이크 존(게임 화면의 흰 네모). 화면 좌표, 없으면 -1 */
    @Volatile var zoneL = sp.getInt("zoneL", -1)
    @Volatile var zoneT = sp.getInt("zoneT", -1)
    @Volatile var zoneR = sp.getInt("zoneR", -1)
    @Volatile var zoneB = sp.getInt("zoneB", -1)
    @Volatile var skipBall = sp.getBoolean("skipBall", true)   // 볼(초록 원·존 밖)은 안 치기
    @Volatile var skipLow = sp.getBoolean("skipLow", false)    // 낮은 볼(존 아래)은 안 치기
    @Volatile var zoneMargin = sp.getInt("zoneMargin", 0)      // 존 여유(px, +면 넓게)
    @Volatile var colorCall = sp.getBoolean("colorCall", true) // 원 색으로 볼 알기: 노란 원 = 스트라이크, 초록 원 = 볼
    @Volatile var unseenBall = sp.getBoolean("unseenBall", true) // 원도 존도 못 봤으면 볼로 본다(노란 원은 잘 보이니 안 보이면 초록일 가능성이 크다)
    /** 연습 모드: 탭은 안 하고 판정만 본다(저장하지 않는다: 켜 둔 채로 잊지 않게) */
    @Volatile var practice = false
    var panelX = sp.getInt("panelX", -1)
    var panelY = sp.getInt("panelY", -1)
    var bubX = sp.getInt("bubX", -1)
    var bubY = sp.getInt("bubY", -1)

    /** 위치 말고 인식·타이밍 설정만 기본값으로 */
    fun resetTuning() {
        motion = false; moveOnly = true; useMarker = true; tapMarker = true; tol = 40; motionThresh = 30; minD = 3; maxD = 0; sizeMode = true
        radius = 150; target = 0; curve = true; offset = DEFAULT_OFFSET; cooldown = 800; hold = 20; guide = true
        zoneMargin = 0; colorCall = true; unseenBall = true; skipBall = true
        color = 0xFFFFFF; ballSet = true
        save()
    }

    init {
        // 1.4 업데이트: 공 인식 방식이 바뀌어 인식·타이밍 값을 새로 시작한다(영역·지점은 그대로).
        if (sp.getInt("ver", 0) < 5) {
            motion = false; moveOnly = true; color = 0xFFFFFF; tol = 40; motionThresh = 30
            minD = 3; maxD = 0; sizeMode = true; target = 0; offset = 45; cooldown = 800
            useMarker = true; tapMarker = true; ballSet = true
            sp.edit().putInt("ver", 5).apply()
            save()
        }
        // 1.5 업데이트: 타이밍을 노란 원 자리 + 코스별 도착 크기로 잡는다. 타이밍 값은 새로 맞춘다.
        if (sp.getInt("ver", 0) < 6) {
            offset = 45; target = 0; useMarker = true; tapMarker = true; sizeMode = true
            sizeMap = ""
            sp.edit().putInt("ver", 6).apply()
            save()
        }
        // 1.6 업데이트: 기본 타이밍을 +150ms로. 직접 바꾼 값은 그대로 둔다.
        if (sp.getInt("ver", 0) < 7) {
            if (offset == 45) offset = DEFAULT_OFFSET
            sp.edit().putInt("ver", 7).apply()
            save()
        }
        // 1.12 업데이트: '볼은 안 치기'를 기본으로 켠다(볼을 거르는 것이 이 기능을 쓰는 이유라서). 끄고 싶으면 설정에서 끈다.
        if (sp.getInt("ver", 0) < 8) {
            skipBall = true; colorCall = true; unseenBall = true
            sp.edit().putInt("ver", 8).apply()
            save()
        }
    }

    fun hasRegion() = regL >= 0 && regR > regL && regB > regT
    fun hasHit() = hitX >= 0f && hitY >= 0f
    fun hasZone() = zoneL >= 0 && zoneR > zoneL && zoneB > zoneT
    /**
     * 볼을 거르려는데 존이 꼭 필요한 경우.
     * 원 색으로 알면(colorCall) '볼은 안 치기'는 존 없이 되고, '낮은 볼만'은 어느 쪽으로 빠지는지 알아야 해서 존이 필요하다.
     */
    fun needsZone() = !hasZone() && ((skipBall && !colorCall) || (skipLow && !skipBall))

    fun save() {
        sp.edit()
            .putInt("regL", regL).putInt("regT", regT).putInt("regR", regR).putInt("regB", regB)
            .putFloat("hitX", hitX).putFloat("hitY", hitY)
            .putBoolean("motion", motion).putInt("color", color).putInt("tol", tol)
            .putInt("motionThresh", motionThresh).putInt("minD", minD).putInt("maxD", maxD)
            .putBoolean("sizeMode", sizeMode).putInt("radius", radius).putInt("target", target)
            .putBoolean("curve", curve).putInt("offset", offset).putInt("cooldown", cooldown)
            .putInt("hold", hold).putBoolean("guide", guide).putBoolean("ballSet", ballSet).putBoolean("moveOnly", moveOnly)
            .putBoolean("useMarker", useMarker).putBoolean("tapMarker", tapMarker).putString("sizeMap", sizeMap)
            .putInt("zoneL", zoneL).putInt("zoneT", zoneT).putInt("zoneR", zoneR).putInt("zoneB", zoneB)
            .putBoolean("skipBall", skipBall).putBoolean("skipLow", skipLow).putInt("zoneMargin", zoneMargin).putBoolean("colorCall", colorCall).putBoolean("unseenBall", unseenBall)
            .putInt("panelX", panelX).putInt("panelY", panelY).putInt("bubX", bubX).putInt("bubY", bubY)
            .apply()
    }
}
