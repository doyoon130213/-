package app.autohitter

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.util.DisplayMetrics
import android.view.WindowManager
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 화면을 캡처해 공을 찾고, 타이밍이 되면 TapService로 탭한다.
 * 설정 창(Panel)과 표시용 오버레이(GuideView)도 이 서비스가 띄운다.
 */
class CaptureService : Service() {
    companion object {
        const val ACTION_START = "start"
        const val ACTION_STOP = "stop"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        @Volatile var instance: CaptureService? = null
    }

    lateinit var cfg: Cfg
    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null

    private val capThread = HandlerThread("capture", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val capHandler = Handler(capThread.looper)
    private val tapThread = HandlerThread("tap", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val tapHandler = Handler(tapThread.looper)
    private val main = Handler(Looper.getMainLooper())

    private val detector = Detector()
    private val tracker = Tracker(keep = 10)
    private var px = IntArray(0)
    @Volatile private var fw = 0
    @Volatile private var fh = 0
    @Volatile var screenW = 1; private set
    @Volatile var screenH = 1; private set

    @Volatile var active = false; private set
    @Volatile var fps = 0.0; private set
    @Volatile var seen = false; private set
    @Volatile var taps = 0; private set
    @Volatile var tapFailed = false; private set
    @Volatile var lastBall: Ball? = null; private set   // 화면 좌표
    @Volatile var pickAt: FloatArray? = null             // 색을 찍을 화면 좌표
    @Volatile private var resetTrack = false
    @Volatile var lastTapNs = 0L; private set            // 마지막으로 탭한 시각 (화면 표시용)
    @Volatile var lastTapX = 0f; private set
    @Volatile var lastTapY = 0f; private set
    @Volatile var markerSeen = false; private set        // 노란 원을 기억하고 있는지
    private var marker: Ball? = null
    private var markerTs = -10.0
    @Volatile var notice: String? = null; private set    // 잠깐 보여 줄 안내
    @Volatile var noticeUntilNs = 0L; private set
    @Volatile var learning = false; private set          // 공 자동 인식 중
    private var learnUntil = 0.0
    @Volatile private var learnStart = false
    private val learnDet = Detector()
    private var learner = BallLearner(80.0)
    private var frameDt = 1 / 30.0
    private var lastTs = 0.0
    private var coolUntil = 0.0

    private var guide: GuideView? = null
    private var panel: Panel? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        cfg = Cfg(this)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY
        startFg()
        val code = intent?.getIntExtra(EXTRA_CODE, 0) ?: 0
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
        }
        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = data?.let { mpm.getMediaProjection(code, it) }
        if (p == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                main.post { stopSelf() }
            }
        }, main)
        setupDisplay()
        showOverlays()
        main.post(uiTick)
        return START_NOT_STICKY
    }

    private fun startFg() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("run", "실행 중", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(
            this, 1, Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, "run")
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("공 자동 타격기 실행 중")
            .setContentText("눌러서 종료")
            .setContentIntent(stop)
            .addAction(Notification.Action.Builder(null as Icon?, "종료", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, n)
        }
    }

    private fun realSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            b.width() to b.height()
        } else {
            val m = DisplayMetrics()
            @Suppress("DEPRECATION") wm.defaultDisplay.getRealMetrics(m)
            m.widthPixels to m.heightPixels
        }
    }

    /** 캡처 크기를 화면에 맞춘다. 짧은 변을 540px 정도로 줄여 처리 속도를 높인다. */
    private fun setupDisplay() {
        val proj = projection ?: return
        val (w, h) = realSize()
        screenW = w
        screenH = h
        // 감지 영역을 정했으면 작은 공도 놓치지 않게 원본에 가까운 해상도로 본다.
        val s = min(1f, (if (cfg.hasRegion()) 1440f else 540f) / min(w, h))
        val nfw = max(2, (w * s).toInt() / 2 * 2)
        val nfh = max(2, (h * s).toInt() / 2 * 2)
        val r = ImageReader.newInstance(nfw, nfh, PixelFormat.RGBA_8888, 3)
        r.setOnImageAvailableListener({ onFrame(it) }, capHandler)
        val dpi = resources.displayMetrics.densityDpi
        val old = reader
        fw = nfw
        fh = nfh
        reader = r
        val v = vd
        if (v == null) {
            vd = proj.createVirtualDisplay(
                "autohitter", nfw, nfh, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, capHandler,
            )
        } else {
            v.resize(nfw, nfh, dpi)
            v.surface = r.surface
        }
        resetTrack = true
        old?.let { o -> capHandler.post { o.close() } }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 화면이 회전하면 캡처 크기를 다시 맞춘다.
        main.postDelayed({
            if (projection != null) {
                val (w, h) = realSize()
                if (w != screenW || h != screenH) setupDisplay()
            }
        }, 300)
    }

    /** 감지 영역을 캡처 프레임 좌표로 (x, y, 폭, 높이). 영역이 없으면 화면 전체. */
    private fun frameRegion(w: Int, h: Int): IntArray {
        val c = cfg
        if (!c.hasRegion()) return intArrayOf(0, 0, w, h)
        val s = w.toFloat() / screenW
        val rx = (c.regL * s).toInt().coerceIn(0, w - 1)
        val ry = (c.regT * s).toInt().coerceIn(0, h - 1)
        val rw = (c.regR * s).toInt().coerceIn(rx + 1, w) - rx
        val rh = (c.regB * s).toInt().coerceIn(ry + 1, h) - ry
        return intArrayOf(rx, ry, rw, rh)
    }

    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        val w = img.width
        val h = img.height
        val stride: Int
        val ts: Double
        val reg = frameRegion(w, h)
        try {
            val pl = img.planes[0]
            stride = pl.rowStride / pl.pixelStride
            val ib = pl.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val n = ib.remaining()
            if (px.size < n) px = IntArray(n)
            if (pickAt != null || !cfg.hasRegion()) {
                ib.get(px, 0, n)
            } else {
                // 감지 영역 줄만 복사한다(전체를 복사하는 것보다 훨씬 빨라서 초당 처리 장수가 늘어난다).
                val (rx, ry, rw, rh) = reg
                for (y in ry until ry + rh) {
                    val o = y * stride + rx
                    if (o + rw > n) break
                    ib.position(o)
                    ib.get(px, o, rw)
                }
            }
            val now = System.nanoTime()
            val stamp = img.timestamp
            ts = (if (stamp > 0 && abs(now - stamp) < 1_000_000_000L) stamp else now) / 1e9
        } catch (e: Exception) {
            return
        } finally {
            img.close()
        }
        if (w != fw || h != fh) return
        process(stride, w, h, ts, reg)
    }

    private fun process(stride: Int, w: Int, h: Int, ts: Double, reg: IntArray) {
        val c = cfg
        val s = w.toFloat() / screenW
        if (resetTrack) {
            resetTrack = false
            tracker.reset()
            detector.reset()
            lastTs = 0.0
        }

        pickAt?.let { p ->
            pickAt = null
            val x = (p[0] * s).toInt().coerceIn(0, w - 1)
            val y = (p[1] * s).toInt().coerceIn(0, h - 1)
            c.color = Px.avgColor(px, stride, w, h, x, y)
            c.motion = false
            val blob = Px.measureBlob(px, stride, w, h, x, y, 40, (min(w, h) * 0.2f).toInt())
            if (blob != null) setSizeFrom(blob.r * 2 / s)
            c.ballSet = true
            c.save()
            say(if (blob != null) "공 색과 크기를 기억했어요" else "공 색을 기억했어요")
            main.post { panel?.refresh() }
        }

        val (rx, ry, rw, rh) = reg
        if (learnStart) {
            learnStart = false
            learnDet.reset()
            learner = BallLearner(80.0 * s)
            learnColor = -1
            learnUntil = ts + 20.0
            learning = true
        }
        if (learning) {
            learn(stride, w, h, ts, s, rx, ry, rw, rh)
            return
        }

        // 노란 원: 공이 들어올 자리. 보이면 위치를 기억해 둔다(공이 날아오는 동안 사라져도 쓴다).
        if (c.useMarker) {
            val mk = detector.findMarker(px, stride, rx, ry, rw, rh, 10f * s, max(rw, rh).toFloat())
            if (mk != null) {
                marker = mk
                markerTs = ts
            }
        }
        val mk = if (c.useMarker && ts - markerTs < 4.0) marker else null
        markerSeen = mk != null

        val bright = ((c.color shr 16) and 255) > 200 && ((c.color shr 8) and 255) > 200 && (c.color and 255) > 200
        val params = DetectParams(
            c.motion, c.color, c.tol, c.motionThresh, c.minD * s, c.maxD * s,
            moveOnly = c.moveOnly, preferRound = true, brightOnly = bright && !c.motion,
        )
        val ball = detector.detect(px, stride, rx, ry, rw, rh, params, tracker.last())
        tracker.add(ts, ball)

        if (lastTs > 0) {
            val d = ts - lastTs
            if (d > 0 && d < 0.5) frameDt = frameDt * 0.9 + d * 0.1
        }
        lastTs = ts
        fps = 1 / frameDt
        seen = ball != null
        lastBall = ball?.let { Ball(it.x / s, it.y / s, it.r / s) }

        if (!active) return
        // 탭할 곳: 노란 원이 있으면 그 자리, 없으면 타격 지점(기본: 화면 가운데)
        val (hx, hy) = if (mk != null && c.tapMarker) (mk.x / s) to (mk.y / s) else hitPoint()
        val t = when {
            // 노란 원 자리에 공이 도착하는 순간(원근 고려)
            mk != null -> tracker.predictHitPersp(mk.x.toDouble(), mk.y.toDouble(), max(mk.r * 1.5f, 40f * s).toDouble(), c.curve)
            c.sizeMode -> tracker.predictSize(c.target * s.toDouble())
            else -> tracker.predictHitPersp(hx * s.toDouble(), hy * s.toDouble(), c.radius * s.toDouble(), c.curve)
        } ?: return
        val now = System.nanoTime() / 1e9
        if (now < coolUntil) return
        val at = t - c.offset / 1000.0
        // 다음 프레임을 기다리면 늦을 때 예약한다. 이미 80ms 넘게 지났으면 포기.
        if (at - now > frameDt * 1.5 || now - at > 0.08) return
        val delay = ((at - now) * 1000).toLong().coerceAtLeast(0)
        val x = hx
        val y = hy
        val hold = c.hold.toLong()
        tapHandler.postDelayed({
            val ok = TapService.instance?.tap(x, y, hold) == true
            if (ok) {
                taps++
                lastTapNs = System.nanoTime()
                lastTapX = x
                lastTapY = y
            } else {
                tapFailed = true
            }
        }, delay)
        coolUntil = max(at, now) + c.cooldown / 1000.0
        markerTs = -10.0 // 이 공은 끝. 다음 공은 새 노란 원을 기다린다.
    }

    // 2단계(공 한 번 끝까지 지켜보기)용 기록
    private var learnColor = -1
    private var obsT = ArrayList<Double>()
    private var obsR = ArrayList<Float>()
    private var obsX = ArrayList<Float>()
    private var obsY = ArrayList<Float>()
    private var obsLastSeen = 0.0

    /**
     * 1단계: 움직이는 것 중 밝고 동그란 것을 찾아 공의 색을 배운다.
     * 2단계: 그 공이 사라질 때까지 지켜보며 크기 변화를 재서, 다가오는 공이면 '공이 커지면' 모드로 맞춘다.
     */
    private fun learn(stride: Int, w: Int, h: Int, ts: Double, s: Float, rx: Int, ry: Int, rw: Int, rh: Int) {
        if (ts > learnUntil) {
            if (learnColor >= 0) return finishLearn(s)
            learning = false
            say("공을 못 찾았어요. '공 직접 누르기'를 써 보세요")
            main.post { setEdit(GuideView.NONE); panel?.show() }
            return
        }
        val small = min(w, h)
        if (learnColor < 0) {
            val p = DetectParams(true, 0, 0, 30, 3f, small * 0.15f, preferRound = true, brightOnly = true)
            val b = learnDet.detect(px, stride, rx, ry, rw, rh, p, learner.last())
            val color = if (b != null) Px.avgColor(px, stride, w, h, b.x.toInt(), b.y.toInt()) else 0
            val res = learner.add(ts, b, color) ?: return
            learnColor = res.first
            obsT.clear(); obsR.clear(); obsX.clear(); obsY.clear()
            obsLastSeen = ts
            learnUntil = ts + 3.0 // 공 하나가 끝날 때까지만 더 본다
            return
        }
        val p = DetectParams(false, learnColor, 30, 30, 2f, small * 0.25f, moveOnly = true)
        val hint = if (obsX.isEmpty()) null else Ball(obsX.last(), obsY.last(), obsR.last())
        val b = learnDet.detect(px, stride, rx, ry, rw, rh, p, hint)
        if (b != null && (hint == null || kotlin.math.hypot(b.x - hint.x, b.y - hint.y) < max(60f * s, hint.r * 6))) {
            obsT.add(ts); obsR.add(b.r); obsX.add(b.x); obsY.add(b.y)
            obsLastSeen = ts
        } else if (ts - obsLastSeen > 0.25) {
            finishLearn(s) // 공이 사라졌다
        }
    }

    private fun finishLearn(s: Float) {
        learning = false
        val color = learnColor
        learnColor = -1
        cfg.color = color
        cfg.motion = false
        cfg.moveOnly = true
        // 흰 공은 흰 유니폼과 섞이지 않게 허용 범위를 좁힌다.
        val bright = ((color shr 16) and 255) > 200 && ((color shr 8) and 255) > 200 && (color and 255) > 200
        cfg.tol = if (bright) 24 else 40
        var msg = "공을 찾았어요! 초록 원이 따라가나 보세요"
        if (obsR.size >= 4) {
            val dFirst = obsR.take(3).minOrNull()!! * 2 / s
            val dMax = obsR.maxOrNull()!! * 2 / s
            val disp = kotlin.math.hypot(obsX.last() - obsX.first(), obsY.last() - obsY.first()) / s
            cfg.minD = (dFirst * 0.5f).toInt().coerceAtLeast(4)
            cfg.maxD = (dMax * 1.6f).toInt().coerceAtLeast(cfg.minD + 10)
            if (dMax / dFirst >= 1.7f && disp < dMax * 8) {
                cfg.sizeMode = true
                cfg.target = (dMax * 0.92f).toInt().coerceAtLeast(4)
                msg = "공을 찾았어요! 다가오는 공이라 크기 기준으로 칠게요"
            } else {
                cfg.sizeMode = false
            }
        } else {
            setSizeFrom(learnerDiam / s)
        }
        cfg.ballSet = true
        cfg.save()
        say(msg, 4000)
        resetTrack = true
        main.post { setEdit(GuideView.NONE); panel?.show() }
    }

    private val learnerDiam get() = (learner.last()?.r ?: 6f) * 2

    /** 공 지름(화면 px)에 맞춰 공 크기 범위를 넓게 잡는다(공이 커지거나 작아져도 놓치지 않게). */
    private fun setSizeFrom(d: Float) {
        cfg.minD = (d * 0.4f).toInt().coerceAtLeast(4)
        cfg.maxD = (d * 3f).toInt().coerceAtLeast(cfg.minD + 10)
    }

    fun startLearn() {
        setActive(false)
        learnStart = true
        setEdit(GuideView.LEARN)
    }

    fun cancelLearn() {
        learnStart = false
        learning = false
        setEdit(GuideView.NONE)
    }

    fun say(msg: String, ms: Long = 3000) {
        notice = msg
        noticeUntilNs = System.nanoTime() + ms * 1_000_000
    }

    /** 탭할 곳. 따로 정하지 않았으면 화면 가운데. */
    fun hitPoint(): Pair<Float, Float> =
        if (cfg.hasHit()) cfg.hitX to cfg.hitY else screenW / 2f to screenH / 2f

    /** 감지 영역이 바뀌면 캡처 해상도를 다시 맞춘다. */
    fun onRegionChanged() {
        main.post { if (projection != null) setupDisplay() }
    }

    fun setActive(on: Boolean) {
        active = on
        tapFailed = false
        resetTrack = true
        coolUntil = 0.0
        guide?.invalidate()
    }

    fun setEdit(mode: Int) {
        guide?.setMode(mode, wm)
        panel?.refresh()
    }

    fun editMode() = guide?.mode ?: GuideView.NONE

    private fun showOverlays() {
        val g = GuideView(this)
        guide = g
        wm.addView(g, g.params(false))
        val p = Panel(this, wm)
        panel = p
        p.show()
    }

    private val uiTick = object : Runnable {
        override fun run() {
            panel?.status()
            guide?.invalidate()
            main.postDelayed(this, 100)
        }
    }

    override fun onDestroy() {
        instance = null
        active = false
        main.removeCallbacksAndMessages(null)
        tapHandler.removeCallbacksAndMessages(null)
        try { guide?.let { wm.removeView(it) } } catch (_: Exception) {}
        panel?.hide()
        try { vd?.release() } catch (_: Exception) {}
        try { projection?.stop() } catch (_: Exception) {}
        projection = null
        capHandler.post { reader?.close() }
        capThread.quitSafely()
        tapThread.quitSafely()
        super.onDestroy()
    }
}
