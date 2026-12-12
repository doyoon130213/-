package app.autohitter

import android.content.Context

/** 설정값. 좌표·크기는 실제 화면 픽셀 기준. */
class Cfg(ctx: Context) {
    companion object {
        /** 노란 원도 없고 배운 것도 없을 때 '공이 도착한 크기' = 화면 짧은 변의 6% (게임 사진에서 도착 직전 공 5.6%) */
        const val AUTO_TARGET = 0.06f
        /** 기본 타이밍: 공이 도착하기 150ms 전에 누른다(게임은 스윙 시간만큼 미리 눌러야 맞는다. 사용자 확인 값) */
        const val DEFAULT_OFFSET = 150
        /** 흰 네모(스트라이크 존) 둘레로 감지 영역을 잡을 때 여유 = 화면 짧은 변의 7% (네모에 걸치는 공이 다 들어오게) */
        const val ZONE_MARGIN = 0.07f
    }

    private val sp = ctx.getSharedPreferences("cfg", Context.MODE_PRIVATE)

    @Volatile var regL = sp.getInt("regL", -1)
    @Volatile var regT = sp.getInt("regT", -1)
    @Volatile var regR = sp.getInt("regR", -1)
    @Volatile var regB = sp.getInt("regB", -1)
    /** 감지 영역을 게임의 흰 네모(스트라이크 존)로 자동으로 정할지. 직접 그리면 꺼진다. */
    @Volatile var autoZone = sp.getBoolean("autoZone", true)
    // 찾은 흰 네모(화면 좌표)와 그때 화면 크기(화면 크기가 바뀌면 다시 찾는다)
    @Volatile var zoneL = sp.getInt("zoneL", -1)
    @Volatile var zoneT = sp.getInt("zoneT", -1)
    @Volatile var zoneR = sp.getInt("zoneR", -1)
    @Volatile var zoneB = sp.getInt("zoneB", -1)
    @Volatile var zoneSW = sp.getInt("zoneSW", 0)
    @Volatile var zoneSH = sp.getInt("zoneSH", 0)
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
    @Volatile var takeBalls = sp.getBoolean("takeBalls", true) // 볼 거르기(초록 원이 뜬 공은 안 침)
    @Volatile var autoRecord = sp.getBoolean("autoRecord", true) // 못 친 공을 자동으로 사진첩에 기록
    @Volatile var ballSet = sp.getBoolean("ballSet", true)    // 공을 알려 줬는지(기본: 흰 공)
    /** 코스별로 배운 '도착할 때 공 크기' (SizeMap.encode) */
    @Volatile var sizeMap: String = sp.getString("sizeMap", "") ?: ""
    /** 구속별 타이밍 보정에 쓰는 기록(SpeedMap.encode) */
    @Volatile var speedMap: String = sp.getString("speedMap", "") ?: ""
    /**
     * 꺼 둔 새 기준(Engine.rulesOffMask, 1.11~1.13의 투수 다리 거르기 등). 1.14부터 기본은 모두 꺼짐이고
     * 고급 설정에서 켤 수 있다(켜면 진짜 공을 막을 때 안전장치가 다시 끈다).
     */
    @Volatile var rulesOff = sp.getInt("rulesOff", NewRule.ALL)
    var panelX = sp.getInt("panelX", -1)
    var panelY = sp.getInt("panelY", -1)
    var bubX = sp.getInt("bubX", -1)
    var bubY = sp.getInt("bubY", -1)

    /** 위치 말고 인식·타이밍 설정만 기본값으로 */
    fun resetTuning() {
        motion = false; moveOnly = true; useMarker = true; tapMarker = true; takeBalls = true; tol = 40; motionThresh = 30; minD = 3; maxD = 0; sizeMode = true
        radius = 150; target = 0; curve = true; offset = DEFAULT_OFFSET; cooldown = 800; hold = 20; guide = true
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
        // 1.9 업데이트: 감지 영역은 흰 네모(스트라이크 존)로 자동으로 정한다(직접 그린 영역은 네모를 못 찾을 때 쓴다).
        if (sp.getInt("ver", 0) < 8) {
            autoZone = true
            sp.edit().putInt("ver", 8).apply()
            save()
        }
        // 1.14 업데이트: 1.11~1.13의 새 기준(투수 다리 거르기 등)을 끈다. 1.12·1.13이 실제 게임에서 공을 아예 못 쳤다.
        if (sp.getInt("ver", 0) < 9) {
            rulesOff = NewRule.ALL
            sp.edit().putInt("ver", 9).apply()
            save()
        }
    }

    fun hasRegion() = regL >= 0 && regR > regL && regB > regT
    fun hasHit() = hitX >= 0f && hitY >= 0f

    /** 이 화면 크기에서 찾아 둔 흰 네모(화면 좌표). 없으면 null. */
    fun zoneFor(sw: Int, sh: Int): Zone? =
        if (zoneL >= 0 && zoneR > zoneL && zoneB > zoneT && zoneSW == sw && zoneSH == sh)
            Zone(zoneL.toFloat(), zoneT.toFloat(), zoneR.toFloat(), zoneB.toFloat()) else null

    fun setZone(z: Zone?, sw: Int, sh: Int) {
        zoneL = z?.l?.toInt() ?: -1; zoneT = z?.t?.toInt() ?: -1
        zoneR = z?.r?.let { kotlin.math.ceil(it).toInt() } ?: -1; zoneB = z?.b?.let { kotlin.math.ceil(it).toInt() } ?: -1
        zoneSW = sw; zoneSH = sh
    }

    fun save() {
        sp.edit()
            .putInt("regL", regL).putInt("regT", regT).putInt("regR", regR).putInt("regB", regB)
            .putBoolean("autoZone", autoZone).putInt("zoneL", zoneL).putInt("zoneT", zoneT).putInt("zoneR", zoneR).putInt("zoneB", zoneB)
            .putInt("zoneSW", zoneSW).putInt("zoneSH", zoneSH)
            .putFloat("hitX", hitX).putFloat("hitY", hitY)
            .putBoolean("motion", motion).putInt("color", color).putInt("tol", tol)
            .putInt("motionThresh", motionThresh).putInt("minD", minD).putInt("maxD", maxD)
            .putBoolean("sizeMode", sizeMode).putInt("radius", radius).putInt("target", target)
            .putBoolean("curve", curve).putInt("offset", offset).putInt("cooldown", cooldown)
            .putInt("hold", hold).putBoolean("guide", guide).putBoolean("ballSet", ballSet).putBoolean("moveOnly", moveOnly)
            .putBoolean("useMarker", useMarker).putBoolean("tapMarker", tapMarker).putBoolean("takeBalls", takeBalls).putBoolean("autoRecord", autoRecord)
            .putString("sizeMap", sizeMap).putString("speedMap", speedMap).putInt("rulesOff", rulesOff)
            .putInt("panelX", panelX).putInt("panelY", panelY).putInt("bubX", bubX).putInt("bubY", bubY)
            .apply()
    }
}
