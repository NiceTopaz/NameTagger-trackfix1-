package com.nametaghelper

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Icon
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast

/**
 * Captures the screen, finds name tags and draws red boxes on a transparent overlay.
 *
 * Two threads work together:
 *  - the capture thread handles EVERY frame: it follows each tag by its own pixels, so boxes stay glued to the tags;
 *  - the detector thread runs the (slower) AI model on a recent frame and hands the result back,
 *    which adds new tags, removes wrong ones and corrects drift.
 * It only looks at the screen image; it never touches the game itself.
 */
class CaptureService : Service() {

    companion object {
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        const val ACTION_STOP = "stop"
        private const val CHANNEL = "capture"
        private const val NOTIF_ID = 1

        @Volatile
        var running = false
    }

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var vDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var overlay: OverlayView? = null
    private var detector: TagDetector? = null
    private val tracker = TemplateTracker()

    private lateinit var capThread: HandlerThread
    private lateinit var capHandler: Handler
    private lateinit var detThread: HandlerThread
    private lateinit var detHandler: Handler

    private var detBmp: Bitmap? = null
    @Volatile private var detBusy = false
    @Volatile private var pending: DetResult? = null
    @Volatile private var nextDetAt = 0L
    @Volatile private var gen = 0
    @Volatile private var failures = 0

    private var capW = 0
    private var capH = 0
    private var dpi = 0
    private var dispW = 0
    private var dispH = 0

    private val sizeCheck = object : Runnable {
        override fun run() {
            if (!running) return
            try {
                val (w, h) = displaySize()
                if (w != dispW || h != dispH) applySize()
            } catch (e: Throwable) {
            }
            capHandler.postDelayed(this, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    @Suppress("DEPRECATION")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_NOT_STICKY
        startAsForeground()
        val code = intent.getIntExtra(EXTRA_CODE, Activity.RESULT_CANCELED)
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else
            intent.getParcelableExtra(EXTRA_DATA)
        if (data == null || code != Activity.RESULT_OK) {
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            start(code, data)
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not start: " + t.message, Toast.LENGTH_LONG).show()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Name tag highlight", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("Name tag highlight is running")
            .setContentText("Tap Stop to turn it off")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_delete), "Stop", stop
                ).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else
            startForeground(NOTIF_ID, n)
    }

    private fun start(code: Int, data: Intent) {
        capThread = HandlerThread("tag-capture")
        capThread.start()
        capHandler = Handler(capThread.looper)
        detThread = HandlerThread("tag-detect")
        detThread.start()
        detHandler = Handler(detThread.looper)
        wm = getSystemService(WINDOW_SERVICE) as WindowManager

        detector = TagDetector(this)
        addOverlay()

        val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val p = mpm.getMediaProjection(code, data)
        projection = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, capHandler)

        computeSize()
        val r = newReader()
        vDisplay = p.createVirtualDisplay(
            "tag-capture", capW, capH, dpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, capHandler
        )
        running = true
        capHandler.postDelayed(sizeCheck, 500)
    }

    private fun addOverlay() {
        val v = OverlayView(this)
        v.debug = getSharedPreferences("nametag", MODE_PRIVATE).getBoolean("debug", false)
        overlay = v
        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28)
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        wm.addView(v, lp)
    }

    /** Real size of the screen in its current rotation. */
    private fun displaySize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.maximumWindowMetrics.bounds
            Pair(b.width(), b.height())
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            Pair(dm.widthPixels, dm.heightPixels)
        }
    }

    private fun computeSize() {
        val (sw, sh) = displaySize()
        dispW = sw
        dispH = sh
        val longSide = maxOf(sw, sh).toFloat()
        val s = minOf(1f, Cfg.CAPTURE_LONG_SIDE / longSide)
        capW = maxOf(2, (sw * s).toInt() and 1.inv())
        capH = maxOf(2, (sh * s).toInt() and 1.inv())
        dpi = resources.displayMetrics.densityDpi
    }

    private fun newReader(): ImageReader {
        val r = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)
        r.setOnImageAvailableListener({ rd -> onFrame(rd) }, capHandler)
        reader = r
        return r
    }

    /** The screen turned (or changed size): rebuild the capture at the new size. */
    private fun applySize() {
        gen++
        tracker.clear()
        pending = null
        computeSize()
        val old = reader
        val r = newReader()
        vDisplay?.resize(capW, capH, dpi)
        vDisplay?.surface = r.surface
        old?.close()
        overlay?.setBoxes(emptyList())
    }

    private fun onFrame(rd: ImageReader) {
        val img = try {
            rd.acquireLatestImage()
        } catch (e: Exception) {
            null
        }
        if (img == null) return
        try {
            if (img.width != capW || img.height != capH) return
            val plane = img.planes[0]
            val fv = FrameView(plane.buffer, plane.rowStride, img.width, img.height)

            // 1) move every known tag to where it is in this frame
            tracker.step(fv)

            // 2) bring in a finished detection (made from an older frame)
            val res = pending
            if (res != null) {
                pending = null
                if (res.gen == gen) tracker.integrate(res, fv)
            }

            // 3) give the model a fresh frame whenever it is free
            if (!detBusy && SystemClock.uptimeMillis() >= nextDetAt) {
                startDetection(plane, fv, img)
            }

            // 4) draw
            publish()
        } finally {
            img.close()
        }
    }

    private fun startDetection(plane: Image.Plane, fv: FrameView, img: Image) {
        val det = detector ?: return
        val w = img.width
        val h = img.height
        val bw = plane.rowStride / plane.pixelStride
        var b = detBmp
        if (b == null || b.width != bw || b.height != h) {
            b?.recycle()
            b = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888)
            detBmp = b
        }
        plane.buffer.rewind()
        b.copyPixelsFromBuffer(plane.buffer)
        val gray = grayCrop(fv, 0, 0, w / DS, h / DS)
        val g = gen
        val bmp: Bitmap = b
        detBusy = true
        detHandler.post { runDetection(det, bmp, w, h, gray, g) }
    }

    private fun runDetection(det: TagDetector, bmp: Bitmap, w: Int, h: Int, gray: ByteArray, g: Int) {
        val t0 = SystemClock.uptimeMillis()
        try {
            val dets = det.detect(bmp, w, h, Cfg.BASE_CONF)
            val kept = ArrayList<Det>()
            for (d in dets) {
                val bw = d.box.width()
                val bh = d.box.height()
                if (bw < Cfg.MIN_W || bh < Cfg.MIN_H) continue
                val asp = bw / bh
                if (asp < Cfg.MIN_ASPECT || asp > Cfg.MAX_ASPECT) continue
                val cx = d.box.centerX() / w
                val cy = d.box.centerY() / h
                if (d.conf >= Cfg.needConf(cx, cy)) kept.add(d)
            }
            pending = DetResult(kept, gray, w / DS, h / DS, g)
            failures = 0
        } catch (t: Throwable) {
            failures++
            if (failures >= 5) {
                Handler(Looper.getMainLooper()).post {
                    Toast.makeText(this, "Detection keeps failing: " + t.message, Toast.LENGTH_LONG).show()
                    stopSelf()
                }
            }
        }
        val cost = SystemClock.uptimeMillis() - t0
        nextDetAt = SystemClock.uptimeMillis() + maxOf(Cfg.MIN_DETECT_GAP_MS, (cost * Cfg.REST_FACTOR).toLong())
        detBusy = false
    }

    /** Converts boxes from captured-image pixels to overlay pixels and shows them. */
    private fun publish() {
        val ov = overlay ?: return
        val loc = IntArray(2)
        ov.getLocationOnScreen(loc)
        val kx = dispW.toFloat() / capW
        val ky = dispH.toFloat() / capH
        val list = tracker.shown().map {
            Shown(
                RectF(
                    it.rect.left * kx - loc[0], it.rect.top * ky - loc[1],
                    it.rect.right * kx - loc[0], it.rect.bottom * ky - loc[1]
                ),
                it.conf
            )
        }
        ov.setBoxes(list)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (!running) return
        capHandler.post {
            try {
                applySize()
            } catch (e: Throwable) {
                // the periodic size check will try again
            }
        }
    }

    override fun onDestroy() {
        running = false
        try { capHandler.removeCallbacksAndMessages(null) } catch (e: Throwable) {}
        try { vDisplay?.release() } catch (e: Throwable) {}
        try { reader?.close() } catch (e: Throwable) {}
        try { projection?.stop() } catch (e: Throwable) {}
        try { overlay?.let { wm.removeView(it) } } catch (e: Throwable) {}
        try { detThread.quitSafely() } catch (e: Throwable) {}
        try { capThread.quitSafely() } catch (e: Throwable) {}
        try { detector?.close() } catch (e: Throwable) {}
        super.onDestroy()
    }
}
