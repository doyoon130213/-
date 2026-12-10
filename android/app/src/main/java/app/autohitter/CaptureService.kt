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
    val pitchInfo get() = engine.pitchInfo
    val learnedCount get() = engine.sizes.size
    val takes get() = engine.takes
    val hits get() = engine.hits
    val markerNote get() = engine.markerNote
    val history get() = engine.history
    val unseenStreak get() = engine.unseenStreak
    val callWord get() = engine.callWord
    val callNs get() = engine.callNs
    val lastCall get() = engine.lastCall
    @Volatile var taps = 0; private set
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
    @Volatile var regionLearning = false; private set    // 감지 영역 자동 인식 중(공은 이미 알아낸 뒤)
    val flightCount get() = engine.flightCount           // 영역을 찾으려고 지켜본 공의 수
    private var learnUntil = 0.0
    private var regionUntil = 0.0
    @Volatile private var learnStart = false
    private val learnDet = Detector()
    private var learner = BallLearner(80.0)
    private var learnSeen = 0                            // 자동 인식 중 흰 공을 본 횟수

    private var guide: GuideView? = null
    private var panel: Panel? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        cfg = Cfg(this)
        engine.sizes.decode(cfg.sizeMap)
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
        // 자동 인식 중에는 공이 어디로 날아올지 모르니 화면 전체를 본다.
        val scanAll = learnStart || learning || regionLearning
        val reg = if (scanAll) intArrayOf(0, 0, w, h) else frameRegion(w, h)
        try {
            val pl = img.planes[0]
            stride = pl.rowStride / pl.pixelStride
            val ib = pl.buffer.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
            val n = ib.remaining()
            if (px.size < n) px = IntArray(n)
            if (pickAt != null || scanAll || !cfg.hasRegion()) {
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
        val plan = engine.frame(px, stride, rx, ry, rw, rh, ts, System.nanoTime() / 1e9, ec, active && !learning && !regionLearning)
        rec.add(px, stride, rx, ry, rw, rh, ts, engine, plan)
        lastBall = engine.lastBall?.let { Ball(it.x / s, it.y / s, it.r / s) }
        if (learning) {
            learn(stride, w, h, ts, s, rx, ry, rw, rh)
            return
        }
        if (regionLearning) {
            learnRegion(w, h, ts, s)
            return
        }
        if (plan == null) return
        if (c.practice) return // 연습 모드: 판정만 보고 탭은 하지 않는다
        val x = plan.x / s
        val y = plan.y / s
        val hold = c.hold.toLong()
        val delay = ((plan.at - System.nanoTime() / 1e9) * 1000).toLong().coerceAtLeast(0)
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
        return EngineCfg(
            find = FindParams(mode, c.color, c.tol, c.motionThresh, max(3f, c.minD * s), maxD, moveOnly = c.moveOnly || learnWhite),
            sizeMode = c.sizeMode,
            targetD = if (c.target > 0) c.target * s else unit * Cfg.AUTO_TARGET,
            hitX = hx * s, hitY = hy * s, radius = c.radius * s,
            useMarker = c.useMarker, tapMarker = c.tapMarker, curve = c.curve,
            offset = c.offset / 1000.0, cooldown = c.cooldown / 1000.0,
            unit = unit,
            zone = if (c.hasZone()) Zone(c.zoneL * s, c.zoneT * s, c.zoneR * s, c.zoneB * s) else null,
            skipBall = c.skipBall, skipLow = c.skipLow, zoneMargin = c.zoneMargin * s, colorCall = c.colorCall, unseenBall = c.unseenBall,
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
            beginRegion(ts)
            return
        }
        if (ts > learnUntil) {
            learning = false
            say("공을 못 찾았어요. 공이 화면에 크게 보이게 한 번 더 해 보세요", 5000)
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
        beginRegion(ts)
    }

    /** 공을 알았으니 이어서 감지 영역을 찾는다: 공이 두어 번 날아오는 동안 지나간 자리를 모은다. */
    private fun beginRegion(ts: Double) {
        learning = false
        regionLearning = true
        regionUntil = ts + 60.0
        engine.startFlights()
        resetTrack = true
        say("공을 찾았어요! 이어서 감지 영역을 찾을게요. 공이 두세 번 더 날아오게 해 주세요", 6000)
    }

    /** 모아 둔 공들이 지나간 자리로 감지 영역을 정한다. */
    private fun learnRegion(w: Int, h: Int, ts: Double, s: Float) {
        if (ts > regionUntil) {
            regionLearning = false
            engine.stopFlights()
            say("감지 영역은 못 찾았어요. 공이 날아오는 길이 다 보이게 해서 다시 하거나, '감지 영역'을 직접 그려 주세요", 6000)
            main.post { setEdit(GuideView.NONE); panel?.show() }
            return
        }
        val box = RegionFit.fit(engine.flights, min(w, h).toDouble(), w.toDouble(), h.toDouble()) ?: return
        val c = cfg
        c.regL = (box[0] / s).toInt().coerceIn(0, screenW - 1)
        c.regT = (box[1] / s).toInt().coerceIn(0, screenH - 1)
        c.regR = (box[2] / s).toInt().coerceIn(c.regL + 1, screenW)
        c.regB = (box[3] / s).toInt().coerceIn(c.regT + 1, screenH)
        c.save()
        regionLearning = false
        engine.stopFlights()
        resetTrack = true
        say("감지 영역을 찾았어요!", 4000)
        onRegionChanged()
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
        regionLearning = false
        engine.stopFlights()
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

    /** 마지막 공 기록(프레임 묶음)을 그림 한 장으로 사진첩에 저장한다. */
    fun saveRecord() {
        capHandler.post {
            val shots = rec.forSave(System.nanoTime() / 1e9)
            if (shots.isEmpty()) {
                say("아직 기록이 없어요. 공을 한 번 던지게 한 뒤 눌러 주세요", 4000)
                return@post
            }
            val head = recordHeader()
            say("기록 저장 중…")
            Thread {
                try {
                    val bmp = RecordSheet.render(shots, head)
                    val where = RecordSheet.save(this, bmp)
                    bmp.recycle()
                    say("기록을 저장했어요 ($where)", 5000)
                } catch (e: Throwable) {
                    say("기록 저장 실패: ${e.message}", 5000)
                }
            }.start()
        }
    }

    private fun recordHeader(): List<String> {
        val c = cfg
        val ver = try { packageManager.getPackageInfo(packageName, 0).versionName } catch (_: Exception) { "?" }
        val date = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val k = engine.sizes.ratio()?.let { String.format(java.util.Locale.US, "%.2f", it) } ?: "-"
        return listOf(
            "공 자동 타격기 v$ver · $date",
            "${fps.toInt()}fps · 타이밍 ${c.offset}ms · 쉬는 시간 ${c.cooldown}ms · 마지막 탭 기준: ${engine.lastHow.ifEmpty { "-" }}",
            "볼 거르기: ${if (c.skipBall) "볼 전부" else if (c.skipLow) "낮은 볼만" else "끔"} · 존 ${if (c.hasZone()) "있음(여유 ${c.zoneMargin}px)" else "없음"} · 판정: ${engine.lastCall.ifEmpty { "-" }} · 거른 볼 ${engine.takes}개",
            "마지막 공: ${engine.pitchInfo.ifEmpty { "-" }}",
            "계산: ${engine.lastDbg.ifEmpty { "-" }}",
            "배운 도착 크기 ${engine.sizes.size}개 · 노란원 대비 ${k}배 · 화면 ${screenW}x$screenH · 캡처 ${fw}x$fh",
            "초록=공으로 본 것  회색=공 후보  노랑=노란 원  주황+=목표  보라=스트라이크 존  하늘색=예측 궤적  빨간 테두리=탭 순간",
        )
    }

    /** 코스별 도착 크기 기록 지우기 */
    fun clearLearned() {
        engine.sizes.clear()
        say("배운 도착 크기를 지웠어요")
    }

    /** 새로 배운 도착 크기를 저장한다(앱을 다시 켜도 이어서 쓴다). */
    private fun saveLearned() {
        val m = engine.sizes
        if (!m.dirty) return
        m.dirty = false
        cfg.sizeMap = m.encode()
        cfg.save()
    }

    private val uiTick = object : Runnable {
        override fun run() {
            saveLearned()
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
