package com.example.screentranslator

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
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
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.Executors
import kotlin.math.abs

class CaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_LANG = "lang"
        const val ACTION_STOP = "com.example.screentranslator.STOP"
        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 1

        // ---- ค่าที่ปรับได้ของโหมดออโต้ ----
        private const val AUTO_INTERVAL_MS = 500L      // ตรวจหน้าจอทุกกี่ ms
        private const val MIN_REFRESH_GAP_MS = 1200L   // เว้นระยะขั้นต่ำระหว่างการแปลใหม่
        private const val FORCE_REFRESH_MS = 5000L     // แปลใหม่เองทุกกี่ ms แม้หน้าจอดูไม่เปลี่ยน (0 = ปิด)
        private const val HIDE_DELAY_MS = 220L         // เวลารอให้กล่องคำแปลหายไปก่อนจับภาพ
        private const val GRID_W = 48
        private const val GRID_H = 27
        private const val CHANGE_LUM = 24              // ความสว่างที่ต่างกันเท่าไรถือว่าเปลี่ยน
        private const val CHANGE_RATIO = 0.02          // สัดส่วนช่องที่เปลี่ยนจึงนับว่าหน้าจอเปลี่ยน
    }

    private class Sig(val w: Int, val h: Int, val v: IntArray)
    private class Raw(val screen: Rect, val local: Rect, val src: String)

    private val main = Handler(Looper.getMainLooper())
    private val imageThread = HandlerThread("image-reader").also { it.start() }
    private val imageHandler = Handler(imageThread.looper)
    private val worker = Executors.newSingleThreadExecutor()
    private val lock = Any()

    private lateinit var wm: WindowManager
    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null
    @Volatile private var capW = 0
    @Volatile private var capH = 0

    private var lang = "en"
    private var recognizer: TextRecognizer? = null
    private var translator: Translator? = null
    private val cache = HashMap<String, String>()

    private var barView: View? = null
    private var autoBtn: TextView? = null
    private var overlayView: TranslationOverlayView? = null
    private var selectView: View? = null

    private var lastRegion: Rect? = null          // null = ทั้งหน้าจอ
    @Volatile private var busy = false
    @Volatile private var autoOn = false
    @Volatile private var forceNext = false
    @Volatile private var prevSig: Sig? = null
    private var lastRefreshAt = 0L
    private var lastSignature = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    // ------------------------------------------------------------ start / stop

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || intent.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (projection != null) return START_NOT_STICKY

        startAsForeground()

        val code = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        @Suppress("DEPRECATION")
        val data: Intent? = if (Build.VERSION.SDK_INT >= 33)
            intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        else
            intent.getParcelableExtra(EXTRA_DATA)
        lang = intent.getStringExtra(EXTRA_LANG) ?: "en"

        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        try {
            val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val p = mpm.getMediaProjection(code, data)
            // Android 14+ ต้องลงทะเบียน callback ก่อนสร้าง VirtualDisplay
            p.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    main.post { stopSelf() }
                }
            }, main)
            projection = p
            val size = realSize()
            setupDisplay(size.x, size.y)
            ensureOverlay()   // สร้างก่อนแถบปุ่ม เพื่อให้แถบปุ่มอยู่ชั้นบนสุด
            showBar()
        } catch (e: Exception) {
            toast("เริ่มจับภาพหน้าจอไม่สำเร็จ: ${e.message}")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startAsForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "ตัวแปลหน้าจอ", NotificationManager.IMPORTANCE_LOW)
        )
        val stopPi = PendingIntent.getService(
            this, 0,
            Intent(this, CaptureService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("ตัวแปลหน้าจอกำลังทำงาน")
            .setContentText("ใช้แถบปุ่มลอยเพื่อแปล")
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, android.R.drawable.ic_menu_close_clear_cancel),
                    "หยุด", stopPi
                ).build()
            )
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    override fun onDestroy() {
        autoOn = false
        main.removeCallbacksAndMessages(null)
        removeView(barView); barView = null
        removeView(overlayView); overlayView = null
        removeView(selectView); selectView = null
        try { virtualDisplay?.release() } catch (_: Exception) {}
        synchronized(lock) {
            try { held?.close() } catch (_: Exception) {}
            held = null
            try { reader?.close() } catch (_: Exception) {}
            reader = null
        }
        try { projection?.stop() } catch (_: Exception) {}
        try { recognizer?.close() } catch (_: Exception) {}
        try { translator?.close() } catch (_: Exception) {}
        worker.shutdownNow()
        imageThread.quitSafely()
        super.onDestroy()
    }

    // ------------------------------------------------------------ screen capture

    @Suppress("DEPRECATION")
    private fun realSize(): Point {
        val dm = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val p = Point()
        dm.getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
        return p
    }

    private fun setupDisplay(w: Int, h: Int) {
        val dpi = resources.displayMetrics.densityDpi
        val newReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        newReader.setOnImageAvailableListener({ rd ->
            val img = try { rd.acquireLatestImage() } catch (_: Exception) { null }
            if (img != null) {
                synchronized(lock) {
                    try { held?.close() } catch (_: Exception) {}
                    held = img
                }
            }
        }, imageHandler)

        val vd = virtualDisplay
        if (vd == null) {
            // Android 14+: เรียก createVirtualDisplay ได้ครั้งเดียวต่อ token จึงสร้างครั้งเดียวแล้วปรับขนาดภายหลัง
            virtualDisplay = projection!!.createVirtualDisplay(
                "screen-translator", w, h, dpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                newReader.surface, null, imageHandler
            )
        } else {
            vd.resize(w, h, dpi)
            vd.surface = newReader.surface
        }

        synchronized(lock) {
            try { held?.close() } catch (_: Exception) {}
            held = null
            try { reader?.close() } catch (_: Exception) {}
            reader = newReader
        }
        capW = w
        capH = h
    }

    private fun grabBitmap(): Bitmap? = synchronized(lock) {
        val img = held ?: return null
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowW = plane.rowStride / plane.pixelStride
            val bmp = Bitmap.createBitmap(rowW, img.height, Bitmap.Config.ARGB_8888)
            buf.rewind()
            bmp.copyPixelsFromBuffer(buf)
            if (rowW != img.width) Bitmap.createBitmap(bmp, 0, 0, img.width, img.height) else bmp
        } catch (e: Exception) {
            null
        }
    }

    /** รอ [delayMs] (ให้ UI ที่ซ่อนหายไปจากภาพ) แล้วจับภาพล่าสุด */
    private fun captureFresh(delayMs: Long, cb: (Bitmap?) -> Unit) {
        main.postDelayed({
            worker.execute {
                try {
                    val size = realSize()
                    if (size.x != capW || size.y != capH) { // หมุนจอ
                        setupDisplay(size.x, size.y)
                        Thread.sleep(600)
                        main.post {
                            overlayView?.setBlocks(emptyList())
                            lastSignature = ""
                            lastRegion = null
                        }
                    }
                    val bmp = grabBitmap()
                    main.post { cb(bmp) }
                } catch (e: Exception) {
                    main.post { cb(null) }
                }
            }
        }, delayMs)
    }

    // ------------------------------------------------------------ windows

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun removeView(v: View?) {
        if (v != null) try { wm.removeView(v) } catch (_: Exception) {}
    }

    private fun fullScreenFlags() =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

    private fun overlayParams(w: Int, h: Int, flags: Int): WindowManager.LayoutParams {
        val lp = WindowManager.LayoutParams(
            w, h, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, flags, PixelFormat.TRANSLUCENT
        )
        lp.gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 30) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        } else if (Build.VERSION.SDK_INT >= 28) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        return lp
    }

    /** หน้าต่างวาดคำแปลทั้งหน้าจอ: แตะทะลุได้ */
    private fun ensureOverlay() {
        val v = TranslationOverlayView(this)
        wm.addView(
            v,
            overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                fullScreenFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            )
        )
        overlayView = v
    }

    private fun showBar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = GradientDrawable().apply {
                setColor(0xDD1B2430.toInt())
                cornerRadius = dp(22).toFloat()
            }
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        val lp = overlayParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        )
        lp.x = dp(12)
        lp.y = dp(140)

        fun item(t: String, onClick: (() -> Unit)?) = TextView(this).apply {
            text = t
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(11), dp(9), dp(11), dp(9))
            if (onClick != null) setOnClickListener { onClick() }
        }

        val handle = item("⋮⋮", null)
        handle.setOnTouchListener(object : View.OnTouchListener {
            var startX = 0
            var startY = 0
            var touchX = 0f
            var touchY = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startX = lp.x; startY = lp.y; touchX = e.rawX; touchY = e.rawY
                    }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = startX + (e.rawX - touchX).toInt()
                        lp.y = startY + (e.rawY - touchY).toInt()
                        try { wm.updateViewLayout(bar, lp) } catch (_: Exception) {}
                    }
                }
                return true
            }
        })

        val auto = item("ออโต้") { toggleAuto() }
        autoBtn = auto

        bar.addView(handle)
        bar.addView(item("แปล") { refresh(true) })
        bar.addView(auto)
        bar.addView(item("พื้นที่") { startSelect() })
        bar.addView(item("ปิด") { clearAll() })
        bar.addView(item("หยุด") { stopSelf() })

        wm.addView(bar, lp)
        barView = bar
    }

    private fun barRect(): Rect? {
        val b = barView ?: return null
        if (b.width == 0 || b.visibility != View.VISIBLE) return null
        val loc = IntArray(2)
        b.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + b.width, loc[1] + b.height)
    }

    // ------------------------------------------------------------ modes

    private fun clearAll() {
        setAuto(false)
        overlayView?.setBlocks(emptyList())
        lastSignature = ""
    }

    private fun toggleAuto() = setAuto(!autoOn)

    private fun setAuto(on: Boolean) {
        autoOn = on
        autoBtn?.text = if (on) "ออโต้ ●" else "ออโต้"
        autoBtn?.setTextColor(if (on) 0xFF7CFC9A.toInt() else Color.WHITE)
        main.removeCallbacks(autoRunnable)
        if (on) {
            forceNext = true
            prevSig = null
            main.post(autoRunnable)
            toast("เปิดโหมดแปลอัตโนมัติ")
        }
    }

    private val autoRunnable = object : Runnable {
        override fun run() {
            if (!autoOn) return
            autoTick()
            main.postDelayed(this, AUTO_INTERVAL_MS)
        }
    }

    /** ย่อภาพเป็นตารางความสว่าง (ข้ามบริเวณที่มีกล่องคำแปลทับอยู่) ไว้เทียบว่าหน้าจอเปลี่ยนไหม */
    private fun computeSig(): Sig? = synchronized(lock) {
        val img = held ?: return null
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val w = img.width
            val h = img.height
            val masks = overlayView?.rects ?: emptyList()
            val v = IntArray(GRID_W * GRID_H)
            for (gy in 0 until GRID_H) {
                val y = gy * h / GRID_H + h / (2 * GRID_H)
                for (gx in 0 until GRID_W) {
                    val x = gx * w / GRID_W + w / (2 * GRID_W)
                    val idx = gy * GRID_W + gx
                    if (masks.any { it.contains(x, y) }) {
                        v[idx] = -1
                    } else {
                        val o = y * rs + x * ps
                        val r = buf.get(o).toInt() and 0xFF
                        val g = buf.get(o + 1).toInt() and 0xFF
                        val b = buf.get(o + 2).toInt() and 0xFF
                        v[idx] = (r * 3 + g * 6 + b) / 10
                    }
                }
            }
            Sig(w, h, v)
        } catch (e: Exception) {
            null
        }
    }

    private fun changed(a: Sig, b: Sig): Boolean {
        if (a.w != b.w || a.h != b.h) return true
        var n = 0
        var c = 0
        for (i in a.v.indices) {
            val x = a.v[i]
            val y = b.v[i]
            if (x < 0 || y < 0) continue
            n++
            if (abs(x - y) > CHANGE_LUM) c++
        }
        return n > 0 && c.toDouble() / n > CHANGE_RATIO
    }

    private fun autoTick() {
        if (!autoOn || busy || selectView != null) return
        worker.execute {
            try {
                val sig = computeSig() ?: return@execute
                val size = realSize()
                val now = SystemClock.uptimeMillis()
                var trigger = forceNext
                if (!trigger && (size.x != capW || size.y != capH)) trigger = true
                val prev = prevSig
                if (!trigger && prev != null && now - lastRefreshAt >= MIN_REFRESH_GAP_MS && changed(prev, sig)) {
                    trigger = true
                }
                if (!trigger && FORCE_REFRESH_MS > 0 && now - lastRefreshAt >= FORCE_REFRESH_MS) trigger = true
                if (trigger) {
                    main.post { if (autoOn && !busy) refresh(false) }
                } else {
                    prevSig = sig
                }
            } catch (_: Exception) {
            }
        }
    }

    /** จับภาพสะอาด (ซ่อนกล่องคำแปลชั่วครู่) แล้วอ่าน+แปลใหม่ */
    private fun refresh(manual: Boolean) {
        if (busy) return
        busy = true
        forceNext = false
        prevSig = null
        lastRefreshAt = SystemClock.uptimeMillis()
        if (manual) toast("กำลังอ่านและแปล... (ครั้งแรกอาจต้องโหลดโมเดลภาษา)")
        overlayView?.visibility = View.INVISIBLE
        captureFresh(HIDE_DELAY_MS) { bmp ->
            overlayView?.visibility = View.VISIBLE
            if (bmp == null) {
                busy = false
                if (manual) toast("จับภาพหน้าจอไม่ได้ ลองใหม่อีกครั้ง")
            } else {
                runTranslate(bmp, manual, true)
            }
        }
    }

    // ------------------------------------------------------------ select area

    private fun startSelect() {
        if (busy) return
        busy = true
        overlayView?.visibility = View.INVISIBLE
        barView?.visibility = View.GONE
        captureFresh(HIDE_DELAY_MS) { bmp ->
            busy = false
            overlayView?.visibility = View.VISIBLE
            if (bmp == null) {
                barView?.visibility = View.VISIBLE
                toast("จับภาพหน้าจอไม่ได้ ลองใหม่อีกครั้ง")
            } else {
                showSelector(bmp)
            }
        }
    }

    private fun showSelector(frozen: Bitmap) {
        val view = SelectView(this, frozen) { rect ->
            removeView(selectView)
            selectView = null
            barView?.visibility = View.VISIBLE
            if (rect != null) {
                val isFull = rect.width() >= frozen.width - 2 && rect.height() >= frozen.height - 2
                if (isFull) {
                    lastRegion = null
                } else {
                    val r = Rect(rect)
                    r.intersect(0, 0, frozen.width, frozen.height)
                    lastRegion = r
                }
                overlayView?.setBlocks(emptyList())
                lastSignature = ""
                if (!busy) {
                    busy = true
                    toast("กำลังอ่านและแปล...")
                    runTranslate(frozen, true, false)
                }
            }
        }
        wm.addView(
            view,
            overlayParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                fullScreenFlags()
            )
        )
        selectView = view
    }

    // ------------------------------------------------------------ OCR + translate

    private fun getRecognizer(): TextRecognizer {
        recognizer?.let { return it }
        val r = when (lang) {
            "ja" -> TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            "zh" -> TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            "ko" -> TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            else -> TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        }
        recognizer = r
        return r
    }

    private fun getTranslator(): Translator {
        translator?.let { return it }
        val src = when (lang) {
            "ja" -> TranslateLanguage.JAPANESE
            "zh" -> TranslateLanguage.CHINESE
            "ko" -> TranslateLanguage.KOREAN
            else -> TranslateLanguage.ENGLISH
        }
        val t = Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(src)
                .setTargetLanguage(TranslateLanguage.THAI)
                .build()
        )
        translator = t
        return t
    }

    /** ข้อความนี้ควรแปลไหม: ต้องมีตัวอักษร และไม่ใช่ภาษาไทยอยู่แล้ว */
    private fun worth(s: String): Boolean {
        if (s.length < 2 && lang == "en") return false
        if (s.none { it.isLetter() }) return false
        val thai = s.count { it in '\u0E00'..'\u0E7F' }
        return thai <= s.length * 0.3
    }

    /** เรียกเมื่อ busy = true แล้ว จะคืน busy = false เมื่อจบเสมอ */
    private fun runTranslate(bmp: Bitmap, manual: Boolean, filterBar: Boolean) {
        val full = Rect(0, 0, bmp.width, bmp.height)
        val region = Rect(lastRegion ?: full)
        if (!region.intersect(full) || region.width() < 20 || region.height() < 20) {
            busy = false
            return
        }
        val crop = Bitmap.createBitmap(bmp, region.left, region.top, region.width(), region.height())
        val bar = if (filterBar) barRect() else null
        val cjk = lang != "en"

        getRecognizer().process(InputImage.fromBitmap(crop, 0))
            .addOnSuccessListener { text ->
                val raws = ArrayList<Raw>()
                for (b in text.textBlocks) {
                    val bb = b.boundingBox ?: continue
                    val s = b.lines.joinToString(if (cjk) "" else " ") { it.text }.trim()
                    if (!worth(s)) continue
                    val screen = Rect(bb)
                    screen.offset(region.left, region.top)
                    if (bar != null && Rect.intersects(bar, screen)) continue
                    raws.add(Raw(screen, Rect(bb), s))
                }
                onRaw(raws, crop, manual)
            }
            .addOnFailureListener {
                busy = false
                if (manual) toast("อ่านข้อความไม่สำเร็จ: ${it.message}")
            }
    }

    private fun onRaw(raws: List<Raw>, crop: Bitmap, manual: Boolean) {
        if (raws.isEmpty()) {
            busy = false
            overlayView?.setBlocks(emptyList())
            lastSignature = ""
            if (manual) toast("ไม่พบข้อความในพื้นที่ที่เลือก")
            return
        }
        val sig = raws.joinToString("|") { "${it.src}@${it.screen.left / 10},${it.screen.top / 10}" }
        if (sig == lastSignature) { // ข้อความเดิมตำแหน่งเดิม ไม่ต้องสร้างใหม่
            busy = false
            return
        }

        fun finish() {
            val blocks = ArrayList<TBlock>()
            for (r in raws) {
                val t = cache[r.src]?.trim() ?: continue
                if (t.isEmpty() || t.equals(r.src, ignoreCase = true)) continue
                val bg = dominantColor(crop, r.local)
                val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
                val fg = if (lum < 140) 0xFFF2F2F2.toInt() else 0xFF111111.toInt()
                blocks.add(TBlock(r.screen, t, bg, fg))
            }
            overlayView?.setBlocks(blocks)
            lastSignature = sig
            prevSig = null
            busy = false
        }

        val todo = raws.map { it.src }.distinct().filter { !cache.containsKey(it) }
        if (todo.isEmpty()) {
            finish()
            return
        }

        val tr = getTranslator()
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                val tasks = todo.map { tr.translate(it) }
                Tasks.whenAllSuccess<String>(tasks)
                    .addOnSuccessListener { list ->
                        todo.forEachIndexed { i, s -> cache[s] = list[i].toString() }
                        finish()
                    }
                    .addOnFailureListener {
                        busy = false
                        if (manual) toast("แปลไม่สำเร็จ: ${it.message}")
                    }
            }
            .addOnFailureListener {
                busy = false
                toast("โหลดโมเดลแปลไม่สำเร็จ (ต้องต่ออินเทอร์เน็ตครั้งแรก)")
            }
    }

    /** สีที่พบมากที่สุดรอบ ๆ กล่องข้อความ = สีพื้นของกล่องเดิม */
    private fun dominantColor(bmp: Bitmap, area: Rect): Int {
        val r = Rect(area)
        r.inset(-6, -6)
        if (!r.intersect(0, 0, bmp.width, bmp.height) || r.isEmpty) return Color.rgb(20, 26, 36)
        val buckets = HashMap<Int, IntArray>()
        val stepX = maxOf(1, r.width() / 40)
        val stepY = maxOf(1, r.height() / 40)
        var y = r.top
        while (y < r.bottom) {
            var x = r.left
            while (x < r.right) {
                val p = bmp.getPixel(x, y)
                val rr = Color.red(p)
                val gg = Color.green(p)
                val bb = Color.blue(p)
                val key = ((rr shr 4) shl 8) or ((gg shr 4) shl 4) or (bb shr 4)
                val a = buckets.getOrPut(key) { IntArray(4) }
                a[0]++; a[1] += rr; a[2] += gg; a[3] += bb
                x += stepX
            }
            y += stepY
        }
        val best = buckets.values.maxByOrNull { it[0] } ?: return Color.rgb(20, 26, 36)
        return Color.rgb(best[1] / best[0], best[2] / best[0], best[3] / best[0])
    }
}
