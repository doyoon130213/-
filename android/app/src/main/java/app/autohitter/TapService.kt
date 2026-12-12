package app.autohitter

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent

/** 다른 앱 화면을 탭하기 위한 접근성 서비스. 이벤트는 읽지 않고 탭만 한다. */
class TapService : AccessibilityService() {
    companion object {
        @Volatile var instance: TapService? = null
    }

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    /**
     * (x, y)를 holdMs 동안 누른다. 보냈으면 true. done은 시스템이 그 탭을 끝까지 눌렀는지(false = 중간에 취소됨)를
     * 메인 스레드에서 알려 준다(취소되면 게임에 탭이 안 들어간 것이라 화면에 알리려고).
     */
    fun tap(x: Float, y: Float, holdMs: Long, done: ((Boolean) -> Unit)? = null): Boolean {
        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0, holdMs.coerceIn(1, 500))
        val cb = done?.let { d ->
            object : GestureResultCallback() {
                override fun onCompleted(g: GestureDescription?) = d(true)
                override fun onCancelled(g: GestureDescription?) = d(false)
            }
        }
        return dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), cb, null)
    }
}
