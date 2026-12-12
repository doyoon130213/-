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
        /** 켤 때마다 자동으로 저장할 '못 친 공' 기록 수 */
        const val AUTO_SAVE_MAX = 5
        /** 접근성 서비스(자동 탭)가 꺼져 있을 때 게임 화면에 띄우는 안내 */
        const val A11Y_OFF_MSG = "⚠ 자동 탭(접근성 서비스)이 꺼져 있어서 못 쳐요 · 앱 첫 화면 2번에서 켜 주세요"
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

    private val engine = Engine()
    private val rec = Recorder()
    private var px = IntArray(0)
    @Volatile private var fw = 0
    @Volatile private var fh = 0
    @Volatile var screenW = 1; private set
    @Volatile var screenH = 1; private set

    @Volatile var active = false; private set
    val fps get() = 1 / engine.frameDt
    val seen get() = engine.seen
    val markerSeen get() = engine.markerSeen
    val markerGreen get() = engine.markerGreen
    val pitchInfo get() = engine.pitchInfo
    val learnedCount get() = engine.sizes.size
    val speedInfo get() = engine.speedInfo
    val speedLearned get() = engine.speeds.describe()
    val rulesInfo get() = engine.rulesInfo()
    @Volatile var taps = 0; private set
    @Volatile var tapsCancelled = 0; private set         // 보냈는데 시스템이 중간에 취소한 탭 수(게임에 안 들어감)
    private var autoSaved = 0       // 이번에 켠 뒤 자동으로 저장한 '못 친 공' 기록 수
    @Volatile var tapFailed = false; private set
    @Volatile var lastBall: Ball? = null; private set   // 화면 좌표
    @Volatile var pickAt: FloatArray? = null             // 색을 찍을 화면 좌표
    @Volatile private var resetTrack = false
    @Volatile var lastTapNs = 0L; private set            // 마지막으로 탭한 시각 (화면 표시용)
    @Volatile var lastTapX = 0f; private set
    @Volatile var lastTapY = 0f; private set
    @Volatile var notice: String? = null; private set    // 잠깐 보여 줄 안내
    @Volatile var noticeUntilNs = 0L; private set
    @Volatile var learning = false; private set          // 공 자동 인식 중
    private var learnUntil = 0.0
    @Volatile private var learnStart = false
    private val learnDet = Detector()
    private var learner = BallLearner(80.0)
    private var learnSeen = 0                            // 자동 인식 중 흰 공을 본 횟수
    // 흰 네모(스트라이크 존) 찾기: 쉬는 동안(공·원이 안 보일 때) 가끔 화면 전체를 보고 찾는다.
    @Volatile private var nextScanNs = 0L
    private var zoneCand: Zone? = null                   // 한 번 찾았지만 아직 확인 안 된 네모(프레임 좌표)
    private var zoneHits = 0

    private var guide: GuideView? = null
    private var panel: Panel? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        cfg = Cfg(this)
        engine.sizes.decode(cfg.sizeMap)
        engine.speeds.decode(cfg.speedMap)
        engine.rulesOffMask = cfg.rulesOff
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
        // 감지 영역을 정했으면(흰 네모를 찾았거나 직접 그렸으면) 작은 공도 놓치지 않게 원본에 가까운 해상도로 본다.
        val s = min(1f, (if (region() != null) 1440f else 540f) / min(w, h))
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

    /** 찾아 둔 흰 네모(스트라이크 존, 화면 좌표). 자동이 꺼져 있거나 이 화면 크기에서 아직 못 찾았으면 null. */
    fun zone(): Zone? = if (cfg.autoZone) cfg.zoneFor(screenW, screenH) else null

    /** 흰 네모를 찾는 중인지(자동인데 아직 못 찾음) */
    fun scanningZone() = cfg.autoZone && zone() == null

    /**
     * 지금 쓰는 감지 영역(화면 좌표 l, t, r, b). 흰 네모를 찾았으면 그 둘레(네모에 걸치는 공까지 다 들어오게),
     * 아니면 직접 그린 영역. 둘 다 없으면 null(화면 전체).
     */
    fun region(): IntArray? {
        zone()?.let { z ->
            val m = min(screenW, screenH) * Cfg.ZONE_MARGIN
            return intArrayOf(
                max(0f, z.l - m).toInt(), max(0f, z.t - m).toInt(),
                min(screenW.toFloat(), z.r + m).toInt(), min(screenH.toFloat(), z.b + m).toInt(),
            )
        }
        val c = cfg
        return if (c.hasRegion()) intArrayOf(c.regL, c.regT, c.regR, c.regB) else null
    }

    /** 감지 영역을 캡처 프레임 좌표로 (x, y, 폭, 높이). 영역이 없으면 화면 전체. */
    private fun frameRegion(w: Int, h: Int): IntArray {
        val r = region() ?: return intArrayOf(0, 0, w, h)
        val s = w.toFloat() / screenW
        val rx = (r[0] * s).toInt().coerceIn(0, w - 1)
        val ry = (r[1] * s).toInt().coerceIn(0, h - 1)
        val rw = (r[2] * s).toInt().coerceIn(rx + 1, w) - rx
        val rh = (r[3] * s).toInt().coerceIn(ry + 1, h) - ry
        return intArrayOf(rx, ry, rw, rh)
    }

    /** 흰 네모를 캡처 프레임 좌표로 */
    private fun frameZone(w: Int): Zone? = zone()?.scale(w.toFloat() / screenW)

    /** 화면 전체를 볼 차례인지: 흰 네모를 찾을 때가 됐고, 지금 공도 원도 안 보인다(투구 중에는 안 본다). */
    private fun scanDue() = cfg.autoZone && !learning && System.nanoTime() >= nextScanNs && !engine.seen && !engine.markerSeen

    /** 화면 전체에서 흰 네모(스트라이크 존)를 찾는다. 두 번 잇달아 같은 자리에서 찾으면 감지 영역으로 정한다. */
    private fun scanZone(stride: Int, w: Int, h: Int) {
        val now = System.nanoTime()
        val z = ZoneFinder.find(px, stride, w, h)
        val s = w.toFloat() / screenW
        val cur = cfg.zoneFor(screenW, screenH)?.scale(s)
        val tol = w * 0.015f
        when {
            // 못 찾음(다른 화면이거나 가려짐): 찾아 둔 게 있으면 그대로 쓴다.
            z == null -> { zoneCand = null; zoneHits = 0; nextScanNs = now + (if (cur == null) 500L else 5_000L) * 1_000_000L }
            cur != null && z.same(cur, tol) -> { zoneCand = null; zoneHits = 0; nextScanNs = now + 10_000L * 1_000_000L }
            else -> {
                if (zoneCand?.same(z, tol) == true) zoneHits++ else { zoneCand = z; zoneHits = 1 }
                if (zoneHits < 2) { nextScanNs = now + 300L * 1_000_000L; return }
                zoneCand = null; zoneHits = 0
                nextScanNs = now + 10_000L * 1_000_000L
                cfg.setZone(z.scale(1 / s), screenW, screenH)
                cfg.save()
                say("흰 네모(스트라이크 존)를 찾았어요 · 그 둘레를 감지 영역으로 정했어요", 4000)
                onRegionChanged()
            }
        }
    }

    /** 흰 네모를 처음부터 다시 찾는다(자동으로 돌아간다). */
    fun rescanZone() {
        cfg.autoZone = true
        cfg.setZone(null, 0, 0)
        cfg.save()
        zoneCand = null
        zoneHits = 0
        nextScanNs = 0L
        onRegionChanged()
    }

    private fun onFrame(r: ImageReader) {
        val img = try { r.acquireLatestImage() } catch (e: Exception) { null } ?: return
        val w = img.width
        val h = img.height
        val stride: Int
        val ts: Double
        val reg = frameRegion(w, h)
        val ma = frameZone(w)?.markArea(w, h)
        val scan = scanDue()
        try {
            val pl = img.planes[0]
            stride = pl.rowStride / pl.pixelStride
            val ib = pl.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val n = ib.remaining()
            if (px.size < n) px = IntArray(n)
            if (pickAt != null || scan || region() == null) {
                ib.get(px, 0, n)
            } else {
                // 감지 영역(+ 원 찾는 곳) 줄만 복사한다(전체를 복사하는 것보다 훨씬 빨라서 초당 처리 장수가 늘어난다).
                val (rx, ry, rw, rh) = reg
                val x0 = if (ma != null) min(rx, ma[0]) else rx
                val y0 = if (ma != null) min(ry, ma[1]) else ry
                val x1 = if (ma != null) max(rx + rw, ma[0] + ma[2]) else rx + rw
                val y1 = if (ma != null) max(ry + rh, ma[1] + ma[3]) else ry + rh
                for (y in y0 until y1) {
                    val o = y * stride + x0
                    if (o + (x1 - x0) > n) break
                    ib.position(o)
                    ib.get(px, o, x1 - x0)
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
        if (scan) scanZone(stride, w, h)
        process(stride, w, h, ts, reg)
    }

    private fun process(stride: Int, w: Int, h: Int, ts: Double, reg: IntArray) {
        val c = cfg
        val s = w.toFloat() / screenW
        if (resetTrack) {
            resetTrack = false
            engine.reset()
        }

        pickAt?.let { p ->
            pickAt = null
            val x = (p[0] * s).toInt().coerceIn(0, w - 1)
            val y = (p[1] * s).toInt().coerceIn(0, h - 1)
            c.color = Px.avgColor(px, stride, w, h, x, y)
            c.motion = false
            val blob = Px.measureBlob(px, stride, w, h, x, y, 40, (min(w, h) * 0.2f).toInt())
            c.ballSet = true
            c.save()
            say(if (blob != null) "공 색을 기억했어요 (지름 ${(blob.r * 2 / s).toInt()}px)" else "공 색을 기억했어요")
            main.post { panel?.refresh() }
        }

        val (rx, ry, rw, rh) = reg
        if (learnStart) {
            learnStart = false
            learnDet.reset()
            learner = BallLearner(80.0 * s)
            learnUntil = ts + 20.0
            learnSeen = 0
            learning = true
        }
        val ec = engineCfg(s, w, h, learning)
        val plan = engine.frame(px, stride, rx, ry, rw, rh, ts, System.nanoTime() / 1e9, ec, active && !learning)
        rec.add(px, stride, rx, ry, rw, rh, ts, engine, plan, ec.targetD / 2f)
        rec.takeMissed()?.let {
            // 공이나 투구 원을 봤는데 치지도 거르지도 않았다: 까닭을 게임 화면에 띄운다(기록으로 저장하면 그 안내까지 함께).
            if (active && !learning && !autoSaveMissed(it)) say("이번 공: ${it.result}", 5000)
        }
        lastBall = engine.lastBall?.let { Ball(it.x / s, it.y / s, it.r / s) }
        if (learning) {
            learn(stride, w, h, ts, s, rx, ry, rw, rh)
            return
        }
        if (plan == null) return
        val x = plan.x / s
        val y = plan.y / s
        val hold = c.hold.toLong()
        val delay = ((plan.at - System.nanoTime() / 1e9) * 1000).toLong().coerceAtLeast(0)
        tapHandler.postDelayed({
            val tapper = TapService.instance
            val ok = tapper?.tap(x, y, hold) { done -> if (!done) onTapCancelled() } == true
            if (ok) {
                taps++
                lastTapNs = System.nanoTime()
                lastTapX = x
                lastTapY = y
            } else {
                tapFailed = true
                // 칠 때가 됐는데 탭을 못 보냈다: 게임 화면에서 바로 보이게 알린다(설정 창은 접혀 있을 때가 많다).
                say(if (tapper == null) A11Y_OFF_MSG else "탭을 못 보냈어요 · 접근성 서비스(자동 탭)를 껐다가 다시 켜 주세요", 6000)
            }
        }, delay)
    }

    /** 지금 설정을 엔진이 쓰는 값(캡처 프레임 픽셀·초)으로 바꾼다. 0은 '자동'. */
    private fun engineCfg(s: Float, w: Int, h: Int, learnWhite: Boolean): EngineCfg {
        val c = cfg
        val unit = min(w, h).toFloat()
        val bright = ((c.color shr 16) and 255) > 200 && ((c.color shr 8) and 255) > 200 && (c.color and 255) > 200
        val mode = when {
            learnWhite -> FindParams.WHITE
            c.motion -> FindParams.MOTION
            bright -> FindParams.WHITE
            else -> FindParams.COLOR
        }
        val maxD = if (c.maxD > 0) c.maxD * s else unit * 0.13f
        val (hx, hy) = hitPoint()
        val z = frameZone(w)
        return EngineCfg(
            find = FindParams(mode, c.color, c.tol, c.motionThresh, max(3f, c.minD * s), maxD, moveOnly = c.moveOnly || learnWhite),
            sizeMode = c.sizeMode,
            targetD = if (c.target > 0) c.target * s else unit * Cfg.AUTO_TARGET,
            hitX = hx * s, hitY = hy * s, radius = c.radius * s,
            useMarker = c.useMarker, tapMarker = c.tapMarker, curve = c.curve,
            offset = c.offset / 1000.0, cooldown = c.cooldown / 1000.0,
            unit = unit, takeBalls = c.takeBalls,
            zone = z, markArea = z?.markArea(w, h),
        )
    }

    /**
     * 공 자동 인식. 먼저 흰 공으로 지켜보고(대부분의 야구 게임), 다가오는 흰 공을 몇 번 보면 끝.
     * 동시에 '움직이는 동그란 것'의 색도 배워서, 흰 공이 아니면 그 색으로 맞춘다.
     */
    private fun learn(stride: Int, w: Int, h: Int, ts: Double, s: Float, rx: Int, ry: Int, rw: Int, rh: Int) {
        if (engine.seen) learnSeen++
        if (learnSeen >= 3) {
            learning = false
            cfg.color = 0xFFFFFF
            cfg.motion = false
            cfg.moveOnly = true
            cfg.ballSet = true
            cfg.save()
            say("흰 공을 찾았어요! (${engine.pitchInfo})", 4000)
            resetTrack = true
            main.post { setEdit(GuideView.NONE); panel?.show() }
            return
        }
        if (ts > learnUntil) {
            learning = false
            say("공을 못 찾았어요. '감지 영역'에 공이 날아오는 길이 다 들어가게 그려 보세요", 5000)
            main.post { setEdit(GuideView.NONE); panel?.show() }
            return
        }
        val small = min(w, h)
        val p = DetectParams(true, 0, 0, 30, 3f, small * 0.15f, preferRound = true, brightOnly = true)
        val b = learnDet.detect(px, stride, rx, ry, rw, rh, p, learner.last())
        val color = if (b != null) Px.avgColor(px, stride, w, h, b.x.toInt(), b.y.toInt()) else 0
        val res = learner.add(ts, b, color) ?: return
        val bright = ((res.first shr 16) and 255) > 200 && ((res.first shr 8) and 255) > 200 && (res.first and 255) > 200
        if (bright) return // 흰 공이면 위의 흰 공 인식이 마무리한다
        learning = false
        cfg.color = res.first
        cfg.motion = false
        cfg.moveOnly = true
        cfg.tol = 40
        cfg.ballSet = true
        cfg.save()
        say("공 색을 찾았어요!", 4000)
        resetTrack = true
        main.post { setEdit(GuideView.NONE); panel?.show() }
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

    /** 접근성 설정 화면을 연다(자동 탭이 꺼져 있을 때). 게임 위에 떠 있는 창이 있어서 서비스에서도 열 수 있다. */
    fun openA11ySettings() {
        try {
            startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            say("설정 > 접근성 > 설치된 앱 > '공 자동 타격기 (자동 탭)'을 켜 주세요", 6000)
        }
    }

    /** 보낸 탭을 시스템이 중간에 취소했다(게임에 탭이 안 들어감). 메인 스레드에서 불린다. */
    private fun onTapCancelled() {
        tapsCancelled++
        say("탭이 중간에 취소됐어요(${tapsCancelled}번) · 화면을 만지고 있었다면 손을 떼 주세요", 5000)
    }

    /** 탭할 곳. 따로 정하지 않았으면 화면 가운데. */
    fun hitPoint(): Pair<Float, Float> =
        if (cfg.hasHit()) cfg.hitX to cfg.hitY else screenW / 2f to screenH / 2f

    /** 감지 영역이 바뀌면 캡처 해상도를 다시 맞춘다. */
    fun onRegionChanged() {
        main.post {
            if (projection != null) setupDisplay()
            panel?.refresh()
        }
    }

    fun setActive(on: Boolean) {
        active = on
        tapFailed = false
        resetTrack = true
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

    /**
     * 최근 공(2분 안, 최대 3개)을 공마다 그림 한 장씩 사진첩에 저장한다. 늦게·빨리 친 공을 보고 몇 초 뒤에 눌러도 남아 있다.
     * 공 기록이 아직 없으면 지금까지 모은 프레임을 한 장으로 저장한다.
     */
    fun saveRecord() {
        capHandler.post {
            val now = System.nanoTime() / 1e9
            val recent = rec.recent(now)
            val jobs = ArrayList<Pair<List<Recorder.Shot>, List<String>>>()
            if (recent.isNotEmpty()) {
                val n = recent.size
                // 가장 최근 공이 1번
                for ((i, p) in recent.asReversed().withIndex()) {
                    val ago = (now - p.at).toInt()
                    jobs.add(p.shots to recordHeader("최근 공 ${i + 1}/$n (${ago}초 전) · 이 공: ${p.result}"))
                }
            } else {
                val shots = rec.forSave(now)
                if (shots.isEmpty()) {
                    say("아직 기록이 없어요. 공을 한 번 던지게 한 뒤 눌러 주세요", 4000)
                    return@post
                }
                jobs.add(shots to recordHeader(null))
            }
            say("기록 저장 중…")
            Thread {
                try {
                    var where = ""
                    for ((i, j) in jobs.withIndex()) {
                        val bmp = RecordSheet.render(j.first, j.second)
                        where = RecordSheet.save(this, bmp, if (jobs.size > 1) "_${i + 1}" else "")
                        bmp.recycle()
                    }
                    say("기록 ${jobs.size}장을 저장했어요 ($where) · 1번이 가장 최근 공", 6000)
                } catch (e: Throwable) {
                    say("기록 저장 실패: ${e.message}", 5000)
                }
            }.start()
        }
    }

    /**
     * 공이나 투구 원을 봤는데 치지도 볼로 거르지도 않은 공을 자동으로 사진첩에 저장한다(켤 때마다 AUTO_SAVE_MAX장까지).
     * 저장하기로 했으면 true(저장이 끝나면 그 공의 결과와 함께 알린다).
     */
    private fun autoSaveMissed(p: Recorder.Pitch): Boolean {
        if (!cfg.autoRecord || autoSaved >= AUTO_SAVE_MAX) return false
        autoSaved++
        val k = autoSaved
        val head = recordHeader("못 친 공 자동 기록 $k/$AUTO_SAVE_MAX · 이 공: ${p.result}")
        say("이번 공: ${p.result}", 5000)
        Thread {
            try {
                android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
                val bmp = RecordSheet.render(p.shots, head)
                val where = RecordSheet.save(this, bmp, "_miss$k")
                bmp.recycle()
                say("이번 공: ${p.result}\n사진첩에 기록했어요 ($where, $k/$AUTO_SAVE_MAX)", 6000)
            } catch (e: Throwable) {
                say("기록 저장 실패: ${e.message}", 5000)
            }
        }.start()
        return true
    }

    private fun recordHeader(pitchLine: String?): List<String> {
        val c = cfg
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val k = engine.sizes.ratio()?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "-"
        val z = zone()
        val area = when {
            z != null -> "흰 네모 자동 (${z.l.toInt()},${z.t.toInt()})-(${z.r.toInt()},${z.b.toInt()})"
            c.autoZone && c.hasRegion() -> "흰 네모 찾는 중 · 그동안 직접 그린 영역"
            c.autoZone -> "흰 네모 찾는 중 · 그동안 화면 전체"
            c.hasRegion() -> "직접 그린 영역"
            else -> "화면 전체"
        }
        return listOfNotNull(
            "공 자동 타격기 v$ver · $date",
            pitchLine,
            "${fps.toInt()}fps · 타이밍 ${c.offset}ms · 쉬는 시간 ${c.cooldown}ms · 볼 거르기 ${if (c.takeBalls) "켬" else "끔"} · 마지막 탭 기준: ${engine.lastHow.ifEmpty { "-" }}",
            "저장할 때 엔진: ${engine.pitchInfo.ifEmpty { "-" }}",
            "구속: ${engine.speedInfo.ifEmpty { "-" }} · 구속별 보정: ${engine.speeds.describe()}",
            "새 기준: ${engine.rulesInfo()}",
            "배운 도착 크기 ${engine.sizes.size}개 · 노란원 대비 ${k}배 · 화면 ${screenW}x$screenH · 캡처 ${fw}x$fh",
            "감지 영역: $area",
            "초록=공으로 본 것  빨간 주황=새 기준에 막혀 안 친 공  회색=공 후보  노랑=노란 원  보라=초록 원(볼)  주황+=목표  빨간 테두리=탭 순간",
        )
    }

    /** 코스별 도착 크기와 구속별 보정 기록 지우기 */
    fun clearLearned() {
        engine.sizes.clear()
        engine.speeds.clear()
        engine.resetStrikes()
        say("배운 도착 크기와 구속별 보정을 지웠어요")
    }

    /** 새 기준(1.11~1.13의 투수 다리 거르기 등)을 모두 켜거나 끈다. 1.14부터 기본은 끔. */
    fun setNewRules(on: Boolean) {
        cfg.rulesOff = if (on) 0 else NewRule.ALL
        cfg.save()
        engine.rulesOffMask = cfg.rulesOff
        engine.resetStrikes()
        say(if (on) "투수 다리 거르기를 켰어요 · 공을 안 치면 다시 끄세요" else "투수 다리 거르기를 껐어요", 4000)
    }

    /** 새 기준 가운데 하나라도 켜져 있는지 */
    val newRulesOn get() = cfg.rulesOff != NewRule.ALL

    /** 안전장치가 새 기준을 껐으면 저장하고(다시 켜도 꺼진 채로) 알린다. */
    private fun saveRules() {
        if (!engine.rulesChanged) return
        engine.rulesChanged = false
        cfg.rulesOff = engine.rulesOffMask
        cfg.save()
        say(engine.notice, 6000)
    }

    /** 새로 배운 도착 크기·구속별 보정을 저장한다(앱을 다시 켜도 이어서 쓴다). */
    private fun saveLearned() {
        val m = engine.sizes
        val sp = engine.speeds
        if (!m.dirty && !sp.dirty) return
        if (m.dirty) { m.dirty = false; cfg.sizeMap = m.encode() }
        if (sp.dirty) { sp.dirty = false; cfg.speedMap = sp.encode() }
        cfg.save()
    }

    private val uiTick = object : Runnable {
        override fun run() {
            saveLearned()
            saveRules()
            panel?.status()
            guide?.invalidate()
            main.postDelayed(this, 100)
        }
    }

    override fun onDestroy() {
        saveLearned()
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
