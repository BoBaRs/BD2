package com.example.screentranslator

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private val reqCapture = 1001
    private val reqNotif = 1002
    private val langCodes = arrayOf("en", "ja", "zh", "ko")
    private lateinit var spinner: Spinner

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(28), dp(20), dp(20))
        }

        fun label(t: String, size: Float, bold: Boolean = false, top: Int = 12) =
            TextView(this).apply {
                text = t
                textSize = size
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(top), 0, dp(4))
            }

        root.addView(label("ตัวแปลหน้าจอ → ภาษาไทย", 24f, bold = true, top = 0))
        root.addView(
            label(
                "แปลข้อความบนหน้าจอเป็นภาษาไทย แล้วแสดงกล่องคำแปลทับตำแหน่งเดิม\n" +
                        "ใช้ได้กับเกม/แอปอื่น ผ่านปุ่มลอย", 14f
            )
        )

        root.addView(label("ภาษาต้นฉบับ", 16f, bold = true))
        spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                arrayOf("English", "日本語 (Japanese)", "中文 (Chinese)", "한국어 (Korean)")
            )
        }
        root.addView(spinner)

        root.addView(label("ขั้นตอน", 16f, bold = true, top = 20))

        root.addView(Button(this).apply {
            text = "1) อนุญาต \"แสดงทับแอปอื่น\""
            setOnClickListener { openOverlaySettings() }
        })
        root.addView(Button(this).apply {
            text = "2) เริ่มบริการแปล"
            setOnClickListener { startFlow() }
        })
        root.addView(Button(this).apply {
            text = "หยุดบริการ"
            setOnClickListener {
                stopService(Intent(this@MainActivity, CaptureService::class.java))
                toast("หยุดแล้ว")
            }
        })

        root.addView(
            label(
                "วิธีใช้\n" +
                        "• กด 2) แล้วเลือก \"ทั้งหน้าจอ\" ในหน้าต่างขออนุญาตแคสต์หน้าจอ " +
                        "(Android 14+ ห้ามเลือก \"แอปเดียว\")\n" +
                        "• ไปที่เกม/แอป จะมีแถบปุ่มลอย: แปล | ออโต้ | พื้นที่ | ปิด | หยุด\n" +
                        "• \"ออโต้\" = แปลทั้งหน้าจออัตโนมัติ ข้อความต้นฉบับจะถูกแทนที่ด้วยภาษาไทยตรงตำแหน่งเดิม " +
                        "และแตะทะลุกล่องคำแปลเพื่อเล่นเกมได้ตามปกติ\n" +
                        "• \"แปล\" = แปลครั้งเดียว  \"พื้นที่\" = จำกัดเฉพาะกรอบที่ลาก (หรือกด \"ทั้งจอ\" เพื่อกลับไปทั้งหน้าจอ)\n" +
                        "• \"ปิด\" = ลบคำแปลและปิดโหมดออโต้  \"หยุด\" = ปิดบริการ\n" +
                        "• การแปลครั้งแรกต้องต่ออินเทอร์เน็ตเพื่อโหลดโมเดลภาษา หลังจากนั้นใช้ออฟไลน์ได้",
                13f, top = 20
            )
        )

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()

    private fun openOverlaySettings() {
        if (Settings.canDrawOverlays(this)) {
            toast("อนุญาตแล้ว ไปขั้นตอนที่ 2 ได้เลย")
        } else {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))
            )
        }
    }

    private fun startFlow() {
        if (!Settings.canDrawOverlays(this)) {
            toast("ต้องอนุญาต \"แสดงทับแอปอื่น\" ก่อน (ปุ่มที่ 1)")
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), reqNotif)
            return
        }
        requestCapture()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == reqNotif) requestCapture()
    }

    private fun requestCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        @Suppress("DEPRECATION")
        startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture) {
            if (resultCode == RESULT_OK && data != null) {
                val i = Intent(this, CaptureService::class.java)
                    .putExtra(CaptureService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(CaptureService.EXTRA_DATA, data)
                    .putExtra(CaptureService.EXTRA_LANG, langCodes[spinner.selectedItemPosition])
                startForegroundService(i)
                toast("เริ่มแล้ว ไปที่เกม/แอปแล้วใช้แถบปุ่มลอยได้เลย")
                moveTaskToBack(true)
            } else {
                toast("ไม่ได้รับอนุญาตให้จับภาพหน้าจอ")
            }
        }
    }
}
