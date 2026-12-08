package com.example.screentranslator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

/**
 * หน้าจอเลือกพื้นที่: แสดงภาพหน้าจอที่ "ค้างไว้" แล้วให้ลากกรอบ
 * onDone ส่ง Rect เป็นพิกัดพิกเซลของภาพที่จับมา (null = ยกเลิก)
 * ปุ่ม "ทั้งจอ" ส่ง Rect ที่เท่ากับขนาดภาพทั้งภาพ
 */
class SelectView(
    ctx: Context,
    private val frozen: Bitmap,
    private val onDone: (Rect?) -> Unit
) : View(ctx) {

    private val density = resources.displayMetrics.density
    private val dim = Paint().apply { color = 0x99000000.toInt() }
    private val stroke = Paint().apply {
        color = 0xFFFF4040.toInt(); style = Paint.Style.STROKE; strokeWidth = 3f * density
    }
    private val hint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 18f * density; textAlign = Paint.Align.CENTER
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val btnBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC000000.toInt() }
    private val btnText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 16f * density; textAlign = Paint.Align.CENTER
    }

    private var sx = 0f
    private var sy = 0f
    private var ex = 0f
    private var ey = 0f
    private var hasSel = false
    private var finished = false
    private val cancelBox = RectF()
    private val fullBox = RectF()

    private fun selRect() = RectF(minOf(sx, ex), minOf(sy, ey), maxOf(sx, ex), maxOf(sy, ey))

    private fun drawButton(c: Canvas, box: RectF, label: String) {
        c.drawRoundRect(box, 12f * density, 12f * density, btnBg)
        c.drawText(label, box.centerX(), box.centerY() + 6f * density, btnText)
    }

    override fun onDraw(c: Canvas) {
        val dst = Rect(0, 0, width, height)
        c.drawBitmap(frozen, null, dst, null)
        c.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dim)

        if (hasSel) {
            val r = selRect()
            c.save()
            c.clipRect(r)
            c.drawBitmap(frozen, null, dst, null)
            c.restore()
            c.drawRect(r, stroke)
        }

        c.drawText("ลากเลือกพื้นที่ที่ต้องการแปล", width / 2f, 85f * density, hint)

        val bw = 90f * density
        val bh = 40f * density
        val top = 40f * density
        cancelBox.set(width - bw - 16f * density, top, width - 16f * density, top + bh)
        fullBox.set(cancelBox.left - bw - 12f * density, top, cancelBox.left - 12f * density, top + bh)
        drawButton(c, fullBox, "ทั้งจอ")
        drawButton(c, cancelBox, "ยกเลิก")
    }

    private fun finish(r: Rect?) {
        if (finished) return
        finished = true
        onDone(r)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (cancelBox.contains(e.x, e.y)) {
                    finish(null)
                } else if (fullBox.contains(e.x, e.y)) {
                    finish(Rect(0, 0, frozen.width, frozen.height))
                } else {
                    sx = e.x; sy = e.y; ex = e.x; ey = e.y
                    hasSel = true
                    invalidate()
                }
            }
            MotionEvent.ACTION_MOVE -> {
                ex = e.x; ey = e.y
                invalidate()
            }
            MotionEvent.ACTION_UP -> {
                ex = e.x; ey = e.y
                if (finished || !hasSel) return true
                val r = selRect()
                val scaleX = frozen.width.toFloat() / width
                val scaleY = frozen.height.toFloat() / height
                val out = Rect(
                    (r.left * scaleX).toInt(), (r.top * scaleY).toInt(),
                    (r.right * scaleX).toInt(), (r.bottom * scaleY).toInt()
                )
                finish(if (out.width() < 30 || out.height() < 30) null else out)
            }
            MotionEvent.ACTION_CANCEL -> finish(null)
        }
        return true
    }
}
