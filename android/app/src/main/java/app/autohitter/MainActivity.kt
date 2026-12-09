package app.autohitter

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** 첫 화면: 권한 3가지를 안내하고 실행한다. */
class MainActivity : Activity() {
    private val reqCapture = 1
    private val dp by lazy { resources.displayMetrics.density }
    private fun p(v: Int) = (v * dp).toInt()

    private lateinit var overlayState: TextView
    private lateinit var a11yState: TextView
    private lateinit var runBtn: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = 0xFF0F1A14.toInt()
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p(20), p(28), p(20), p(28))
        }
        col.addView(text("공 자동 타격기", 28f, Color.WHITE, true))
        col.addView(text("게임 화면에서 날아오는 공을 인식해서, 정한 지점을 타이밍에 맞춰 대신 탭해 줘요.", 15f, 0xFFB7C7BC.toInt()))
        col.addView(space(18))

        overlayState = text("", 14f, 0xFFB7C7BC.toInt())
        col.addView(step("1. 다른 앱 위에 표시", "게임 위에 설정 창을 띄우는 데 필요해요.", overlayState, "권한 설정 열기") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        a11yState = text("", 14f, 0xFFB7C7BC.toInt())
        col.addView(step(
            "2. 접근성 서비스 켜기",
            "탭을 대신 보내는 데 필요해요. 설정 > 접근성 > 설치된 앱 > '공 자동 타격기 (자동 탭)'을 켜세요.\n" +
                "Android 13 이상에서 '제한된 설정' 때문에 켜지지 않으면: 설정 > 애플리케이션 > 공 자동 타격기 > 오른쪽 위 ⋮ > '제한된 설정 허용' 후 다시 켜세요.",
            a11yState, "접근성 설정 열기",
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })

        col.addView(text("3. 실행", 17f, Color.WHITE, true))
        col.addView(text("화면 녹화 허용 창이 뜨면 '전체 화면'을 고르고 시작하세요. 그다음 게임을 켜면 옆에 설정 창이 떠 있어요.", 14f, 0xFFB7C7BC.toInt()))
        col.addView(space(8))
        runBtn = button("▶ 실행하기", 0xFFE3392B.toInt()) { run() }
        col.addView(runBtn)
        col.addView(space(24))
        col.addView(text(
            "사용 순서\n" +
                "① 설정 창의 '감지 영역'으로 공이 날아오는 부분을 그려요.\n" +
                "② '타격 지점'으로 공을 칠 위치를 눌러요.\n" +
                "③ 공이 보일 때 '공 색 찍기'로 공을 눌러요. 색이 자주 바뀌면 '움직임으로'를 고르세요.\n" +
                "④ 공이 지나갈 때 초록 원이 공을 따라다니는지 확인하고, ▶ 시작을 눌러요.\n" +
                "⑤ 늘 늦게 치면 '타이밍 보정'을 + 쪽으로, 빨리 치면 − 쪽으로 옮겨요.\n\n" +
                "온라인 대전 게임에서 자동 입력을 쓰면 게임 규정에 따라 제재를 받을 수 있어요.",
            14f, 0xFFB7C7BC.toInt(),
        ))
        setContentView(ScrollView(this).apply {
            setBackgroundColor(0xFF0F1A14.toInt())
            addView(col)
        })
    }

    override fun onResume() {
        super.onResume()
        val ov = Settings.canDrawOverlays(this)
        overlayState.text = if (ov) "✓ 허용됨" else "아직 허용되지 않음"
        overlayState.setTextColor(if (ov) 0xFF6BE39A.toInt() else 0xFFFFB4A8.toInt())
        val a11y = a11yEnabled()
        a11yState.text = if (a11y) "✓ 켜짐" else "아직 꺼져 있음"
        a11yState.setTextColor(if (a11y) 0xFF6BE39A.toInt() else 0xFFFFB4A8.toInt())
        runBtn.text = if (CaptureService.instance != null) "■ 실행 중지" else "▶ 실행하기"
    }

    private fun a11yEnabled(): Boolean {
        val s = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return s.split(':').any { it.startsWith("$packageName/") }
    }

    private fun run() {
        if (CaptureService.instance != null) {
            startService(Intent(this, CaptureService::class.java).setAction(CaptureService.ACTION_STOP))
            runBtn.postDelayed({ onResume() }, 300)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "먼저 1번 '다른 앱 위에 표시'를 허용해 주세요.", Toast.LENGTH_LONG).show()
            return
        }
        if (!a11yEnabled()) {
            Toast.makeText(this, "2번 접근성 서비스를 켜야 탭할 수 있어요. 설정 창은 먼저 띄울게요.", Toast.LENGTH_LONG).show()
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 2)
        }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Activity result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != reqCapture) return
        if (resultCode != RESULT_OK || data == null) {
            Toast.makeText(this, "화면 녹화를 허용해야 공을 인식할 수 있어요.", Toast.LENGTH_LONG).show()
            return
        }
        val i = Intent(this, CaptureService::class.java)
            .setAction(CaptureService.ACTION_START)
            .putExtra(CaptureService.EXTRA_CODE, resultCode)
            .putExtra(CaptureService.EXTRA_DATA, data)
        startForegroundService(i)
        moveTaskToBack(true) // 게임으로 넘어가도록 이 화면은 뒤로 보낸다
    }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = s
        textSize = size
        setTextColor(color)
        setLineSpacing(0f, 1.25f)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        setPadding(0, p(2), 0, p(2))
    }

    private fun space(h: Int) = android.view.View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, p(h))
    }

    private fun button(s: String, fill: Int, onClick: () -> Unit) = TextView(this).apply {
        text = s
        textSize = 17f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        minHeight = p(52)
        background = GradientDrawable().apply { setColor(fill); cornerRadius = 12 * dp }
        setOnClickListener { onClick() }
    }

    private fun step(title: String, desc: String, state: TextView, action: String, onClick: () -> Unit) =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(p(16), p(14), p(16), p(14))
            background = GradientDrawable().apply {
                setColor(0xFF16251C.toInt()); cornerRadius = 14 * dp; setStroke(p(1), 0xFF2A3D31.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { bottomMargin = p(12) }
            addView(text(title, 17f, Color.WHITE, true))
            addView(text(desc, 14f, 0xFFB7C7BC.toInt()))
            addView(state)
            addView(space(6))
            addView(button(action, 0xFF2FA35F.toInt(), onClick))
        }
}
