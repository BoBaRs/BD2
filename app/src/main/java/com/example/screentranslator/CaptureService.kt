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
import android.util.TypedValue
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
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

class CaptureService : Service() {

    companion object {
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"
        const val EXTRA_LANG = "lang"
        const val ACTION_STOP = "com.example.screentranslator.STOP"
        private const val CHANNEL_ID = "capture"
        private const val NOTIF_ID = 1
    }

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
    private var capW = 0
    private var capH = 0

    private var lang = "en"
    private var recognizer: TextRecognizer? = null
    private var translator: Translator? = null

    private var barView: View? = null
    private var overlayView: View? = null
    private var selectView: View? = null
    private var lastRegion: Rect? = null
    private var busy = false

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
                    }
                    val bmp = grabBitmap()
                    main.post { cb(bmp) }
                } catch (e: Exception) {
                    main.post { cb(null) }
                }
            }
        }, delayMs)
    }

    // ------------------------------------------------------------ floating bar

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

        bar.addView(handle)
        bar.addView(item("เลือก") { startSelect() })
        bar.addView(item("ซ้ำ") { retranslate() })
        bar.addView(item("ปิด") { hideResult() })
        bar.addView(item("หยุด") { stopSelf() })

        wm.addView(bar, lp)
        barView = bar
    }

    // ------------------------------------------------------------ select / retranslate

    private fun startSelect() {
        if (busy) return
        hideResult()
        barView?.visibility = View.GONE
        captureFresh(300) { bmp ->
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
                val r = Rect(rect)
                r.intersect(0, 0, frozen.width, frozen.height)
                lastRegion = r
                process(frozen, r)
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

    private fun retranslate() {
        val region = lastRegion
        if (region == null) {
            toast("ยังไม่ได้เลือกพื้นที่ แตะ \"เลือก\" ก่อน")
            return
        }
        if (busy) return
        hideResult()
        barView?.visibility = View.GONE
        captureFresh(350) { bmp ->
            barView?.visibility = View.VISIBLE
            if (bmp == null) toast("จับภาพหน้าจอไม่ได้") else process(bmp, Rect(region))
        }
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

    private fun process(bmp: Bitmap, region: Rect) {
        val rect = Rect(region)
        rect.intersect(0, 0, bmp.width, bmp.height)
        if (rect.width() < 20 || rect.height() < 20) {
            toast("พื้นที่เล็กเกินไป")
            return
        }
        busy = true
        toast("กำลังอ่านและแปล... (ครั้งแรกอาจต้องโหลดโมเดลภาษา)")
        val crop = Bitmap.createBitmap(bmp, rect.left, rect.top, rect.width(), rect.height())
        val cjk = lang != "en"

        getRecognizer().process(InputImage.fromBitmap(crop, 0))
            .addOnSuccessListener { text ->
                val src = text.textBlocks
                    .sortedBy { it.boundingBox?.top ?: 0 }
                    .map { b -> b.lines.joinToString(if (cjk) "" else " ") { it.text } }
                    .filter { it.isNotBlank() }
                if (src.isEmpty()) {
                    busy = false
                    toast("ไม่พบข้อความในพื้นที่ที่เลือก")
                } else {
                    translateAll(src, rect, crop)
                }
            }
            .addOnFailureListener {
                busy = false
                toast("อ่านข้อความไม่สำเร็จ: ${it.message}")
            }
    }

    private fun translateAll(src: List<String>, rect: Rect, crop: Bitmap) {
        val tr = getTranslator()
        tr.downloadModelIfNeeded(DownloadConditions.Builder().build())
            .addOnSuccessListener {
                val tasks = src.map { tr.translate(it) }
                Tasks.whenAllSuccess<String>(tasks)
                    .addOnSuccessListener { list ->
                        busy = false
                        showResult(rect, list.map { it.toString() }, dominantColor(crop))
                    }
                    .addOnFailureListener {
                        busy = false
                        toast("แปลไม่สำเร็จ: ${it.message}")
                    }
            }
            .addOnFailureListener {
                busy = false
                toast("โหลดโมเดลแปลไม่สำเร็จ (ต้องต่ออินเทอร์เน็ตครั้งแรก)")
            }
    }

    // ------------------------------------------------------------ result overlay

    /** สีที่พบมากที่สุดในกรอบ = สีพื้นของกล่องข้อความ */
    private fun dominantColor(bmp: Bitmap): Int {
        val buckets = HashMap<Int, IntArray>()
        val stepX = maxOf(1, bmp.width / 60)
        val stepY = maxOf(1, bmp.height / 60)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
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

    private fun showResult(rect: Rect, texts: List<String>, bg: Int) {
        hideResult()
        val lum = 0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)
        val fg = if (lum < 140) 0xFFF2F2F2.toInt() else 0xFF111111.toInt()

        val root = FrameLayout(this)
        root.setBackgroundColor(bg or 0xFF000000.toInt())
        val tv = TextView(this).apply {
            text = texts.joinToString("\n")
            setTextColor(fg)
            gravity = Gravity.TOP or Gravity.START
            setPadding(dp(10), dp(8), dp(10), dp(8))
            setLineSpacing(0f, 1.05f)
            setAutoSizeTextTypeUniformWithConfiguration(8, 22, 1, TypedValue.COMPLEX_UNIT_SP)
        }
        root.addView(
            tv, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        root.setOnClickListener { hideResult() }

        val lp = overlayParams(rect.width(), rect.height(), fullScreenFlags())
        lp.x = rect.left
        lp.y = rect.top
        wm.addView(root, lp)
        overlayView = root
    }

    private fun hideResult() {
        removeView(overlayView)
        overlayView = null
    }
}
