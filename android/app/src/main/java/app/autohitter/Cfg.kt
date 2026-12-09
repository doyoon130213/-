package app.autohitter

import android.content.Context

/** 설정값. 좌표·크기는 실제 화면 픽셀 기준. */
class Cfg(ctx: Context) {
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
    @Volatile var minD = sp.getInt("minD", 4)
    @Volatile var maxD = sp.getInt("maxD", 160)
    @Volatile var sizeMode = sp.getBoolean("sizeMode", false)
    @Volatile var radius = sp.getInt("radius", 150)
    @Volatile var target = sp.getInt("target", 120)
    @Volatile var curve = sp.getBoolean("curve", true)
    @Volatile var offset = sp.getInt("offset", 30)
    @Volatile var cooldown = sp.getInt("cooldown", 300)
    @Volatile var hold = sp.getInt("hold", 20)
    @Volatile var guide = sp.getBoolean("guide", true)
    @Volatile var moveOnly = sp.getBoolean("moveOnly", true)   // 움직이는 것만 공으로
    @Volatile var useMarker = sp.getBoolean("useMarker", true) // 노란 원(공 올 자리) 쓰기
    @Volatile var tapMarker = sp.getBoolean("tapMarker", true) // 노란 원 자리를 탭
    @Volatile var ballSet = sp.getBoolean("ballSet", false)   // 공을 알려 줬는지
    var panelX = sp.getInt("panelX", -1)
    var panelY = sp.getInt("panelY", -1)
    var bubX = sp.getInt("bubX", -1)
    var bubY = sp.getInt("bubY", -1)

    /** 위치 말고 인식·타이밍 설정만 기본값으로 */
    fun resetTuning() {
        motion = false; moveOnly = true; useMarker = true; tapMarker = true; tol = 40; motionThresh = 30; minD = 4; maxD = 160; sizeMode = false
        radius = 150; target = 120; curve = true; offset = 30; cooldown = 300; hold = 20; guide = true
        save()
    }

    init {
        // 1.3 업데이트: 예전 버전에서 맞춰 둔 타이밍 보정은 새 예측 방식과 맞지 않아 다시 시작한다.
        if (sp.getInt("ver", 0) < 4) {
            offset = 30; useMarker = true; tapMarker = true
            sp.edit().putInt("ver", 4).apply()
            save()
        }
    }

    fun hasRegion() = regL >= 0 && regR > regL && regB > regT
    fun hasHit() = hitX >= 0f && hitY >= 0f

    fun save() {
        sp.edit()
            .putInt("regL", regL).putInt("regT", regT).putInt("regR", regR).putInt("regB", regB)
            .putFloat("hitX", hitX).putFloat("hitY", hitY)
            .putBoolean("motion", motion).putInt("color", color).putInt("tol", tol)
            .putInt("motionThresh", motionThresh).putInt("minD", minD).putInt("maxD", maxD)
            .putBoolean("sizeMode", sizeMode).putInt("radius", radius).putInt("target", target)
            .putBoolean("curve", curve).putInt("offset", offset).putInt("cooldown", cooldown)
            .putInt("hold", hold).putBoolean("guide", guide).putBoolean("ballSet", ballSet).putBoolean("moveOnly", moveOnly)
            .putBoolean("useMarker", useMarker).putBoolean("tapMarker", tapMarker)
            .putInt("panelX", panelX).putInt("panelY", panelY).putInt("bubX", bubX).putInt("bubY", bubY)
            .apply()
    }
}
