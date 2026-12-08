package com.example.screentranslator

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

/** ข้อความแปล 1 กล่อง: ตำแหน่งบนหน้าจอ + ข้อความ + สีพื้น/สีตัวอักษร */
data class TBlock(val rect: Rect, val text: String, val bg: Int, val fg: Int)

/**
 * วาดคำแปลทับตำแหน่งข้อความเดิมทุกกล่องในหน้าต่างเดียว
 * (หน้าต่างนี้ไม่รับการสัมผัส จึงแตะทะลุไปเล่นเกมได้)
 */
class TranslationOverlayView(ctx: Context) : View(ctx) {

    private class Item(val box: RectF, val layout: StaticLayout, val bg: Int, val textLeft: Float)

    @Volatile
    private var items: List<Item> = emptyList()

    @Volatile
    var rects: List<Rect> = emptyList()
        private set

    private val density = resources.displayMetrics.density
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setBlocks(blocks: List<TBlock>) {
        items = blocks.map { build(it) }
        rects = blocks.map { Rect(it.rect) }
        invalidate()
    }

    private fun build(b: TBlock): Item {
        // กรอบ OCR มักแคบกว่าตัวอักษรจริง (โดยเฉพาะด้านขวา) จึงขยายกล่องคลุมให้กว้างกว่ากรอบ
        val box = RectF(b.rect)
        box.left -= 4f * density
        box.right += 14f * density
        box.top -= 4f * density
        box.bottom += 4f * density
        val textPad = 4f * density
        val w = maxOf(10, (box.width() - 2 * textPad).toInt())
        val paint = TextPaint(Paint.ANTI_ALIAS_FLAG)
        paint.color = b.fg
        val minSize = 7f * density
        var size = minOf(box.height(), 26f * density)
        var layout: StaticLayout
        do {
            paint.textSize = size
            layout = StaticLayout.Builder.obtain(b.text, 0, b.text.length, paint, w).build()
            val fits = layout.height <= box.height() || size <= minSize
            if (!fits) size = maxOf(minSize, size * 0.92f)
        } while (!fits)
        return Item(box, layout, b.bg, box.left + textPad)
    }

    override fun onDraw(c: Canvas) {
        for (item in items) {
            bgPaint.color = item.bg or 0xFF000000.toInt()
            c.drawRoundRect(item.box, 4f * density, 4f * density, bgPaint)
            c.save()
            c.clipRect(item.box)
            val dy = maxOf(0f, (item.box.height() - item.layout.height) / 2f)
            c.translate(item.textLeft, item.box.top + dy)
            item.layout.draw(c)
            c.restore()
        }
    }
}
