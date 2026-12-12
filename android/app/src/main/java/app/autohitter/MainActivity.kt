package app.autohitter

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
        val a11yCard = step(
            "2. 접근성 서비스 켜기",
            "자동으로 탭하는 데 필요해요. 설정 > 접근성 > 설치된 앱 > '공 자동 타격기 (자동 탭)'을 켜세요.",
            a11yState, "접근성 설정 열기",
        ) { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        a11yCard.addView(text(
            "'앱의 액세스가 거부됨'이 뜨면: 아래 버튼 > 오른쪽 위 ⋮ > '제한된 설정 허용'을 누른 뒤 다시 켜세요.",
            13f, 0xFFB7C7BC.toInt(),
        ))
        a11yCard.addView(space(6))
        a11yCard.addView(button("앱 정보 열기 (제한된 설정 허용)", 0xFF34463B.toInt()) {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        col.addView(a11yCard)

        col.addView(text("3. 실행", 17f, Color.WHITE, true))
        col.addView(text("화면 녹화 창이 뜨면 '전체 화면'을 고르세요. 그다음 게임을 켜면 옆에 작은 설정 창이 떠 있어요.", 14f, 0xFFB7C7BC.toInt()))
        col.addView(space(8))
        runBtn = button("▶ 실행하기", 0xFFE3392B.toInt()) { run() }
        col.addView(runBtn)
        col.addView(space(24))
        col.addView(text(
            "사용 방법 (게임 화면에서)\n" +
                "① 옆 설정 창의 '공 자동 인식'을 누르고 공이 한 번 날아오게 하세요. 공 색과 크기를 알아서 맞춰요.\n" +
                "② ▶ 시작을 누르면 공이 화면 가운데에 올 때 탭해요. 다른 곳을 치려면 '타격 지점'으로 바꾸세요.\n" +
                "③ 늦게 치면 타이밍을 +, 빨리 치면 − 쪽으로 조금씩 옮기세요.\n" +
                "④ 멈추려면 동그란 버튼을 누르세요. 버튼과 설정 창은 끌어서 옮길 수 있어요.\n\n" +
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
        a11yState.text = if (a11y) "✓ 켜짐" else "꺼져 있음 · 꺼져 있으면 공을 봐도 못 쳐요 (앱을 다시 깔면 꺼져요)"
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
            // 앱을 지우고 다시 깔면 접근성 서비스가 꺼진다. 꺼진 채로 실행하면 공을 봐도 못 치므로 먼저 켜게 한다.
            AlertDialog.Builder(this)
                .setTitle("자동 탭이 꺼져 있어요")
                .setMessage(
                    "접근성 서비스 '공 자동 타격기 (자동 탭)'이 꺼져 있으면 공을 봐도 탭하지 못해요. " +
                        "앱을 지우고 다시 깔면 꺼져요.\n\n" +
                        "설정 > 접근성 > 설치된 앱 > 공 자동 타격기 (자동 탭)을 켜 주세요.\n" +
                        "스위치가 안 켜지면 '앱 정보' > 오른쪽 위 ⋮ > '제한된 설정 허용'을 먼저 누르세요.",
                )
                .setPositiveButton("접근성 설정 열기") { _, _ -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
                .setNeutralButton("앱 정보") { _, _ ->
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
                .setNegativeButton("그래도 실행") { _, _ -> startCapture() }
                .show()
            return
        }
        startCapture()
    }

    /** 화면 녹화 허락을 받아 실행한다. */
    private fun startCapture() {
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
