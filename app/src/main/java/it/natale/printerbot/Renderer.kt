package it.natale.printerbot

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Trasforma i messaggi in immagini monocromatiche per la testina termica. */
class Renderer(private val prefs: Prefs) {

    private val width get() = prefs.widthDots

    private fun textPaint(size: Float, bold: Boolean) = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = size
        typeface = Typeface.create(Typeface.SANS_SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun layout(text: String, paint: TextPaint, w: Int, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL) =
        StaticLayout.Builder.obtain(text, 0, text.length, paint, w)
            .setAlignment(align)
            .setLineSpacing(0f, 1.05f)
            .setIncludePad(false)
            .build()

    /**
     * Compone un messaggio: intestazione (autore + ora), foto opzionale, testo opzionale.
     */
    fun renderMessage(author: String, time: String, text: String?, photo: File?): MonoImage {
        val pad = 6
        val inner = width - pad * 2
        val parts = ArrayList<Bitmap>()

        // intestazione
        val hp = textPaint(prefs.fontSizePx * 0.75f, true)
        parts.add(drawLayout(layout("$author · $time", hp, inner), pad, 4))

        photo?.let { f -> loadPhoto(f)?.let { parts.add(it) } }

        if (!text.isNullOrBlank()) {
            val tp = textPaint(prefs.fontSizePx.toFloat(), false)
            parts.add(drawLayout(layout(text.take(2000), tp, inner), pad, 6))
        }
        parts.add(separator())

        val total = parts.sumOf { it.height }
        val out = Bitmap.createBitmap(width, total, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        var y = 0
        for (b in parts) {
            c.drawBitmap(b, ((width - b.width) / 2).toFloat(), y.toFloat(), null)
            y += b.height
            b.recycle()
        }
        return toMono(out).also { out.recycle() }
    }

    /** Testo libero centrato (test, banner). */
    fun renderBanner(title: String, body: String): MonoImage {
        val inner = width - 12
        val t = drawLayout(layout(title, textPaint(prefs.fontSizePx * 1.4f, true), inner, Layout.Alignment.ALIGN_CENTER), 6, 6)
        val b = drawLayout(layout(body, textPaint(prefs.fontSizePx.toFloat(), false), inner, Layout.Alignment.ALIGN_CENTER), 6, 6)
        val s = separator()
        val out = Bitmap.createBitmap(width, t.height + b.height + s.height, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE)
        c.drawBitmap(t, 0f, 0f, null)
        c.drawBitmap(b, 0f, t.height.toFloat(), null)
        c.drawBitmap(s, 0f, (t.height + b.height).toFloat(), null)
        return toMono(out).also { out.recycle(); t.recycle(); b.recycle(); s.recycle() }
    }

    private fun drawLayout(l: StaticLayout, padX: Int, padY: Int): Bitmap {
        val bmp = Bitmap.createBitmap(width, l.height + padY * 2, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        c.translate(padX.toFloat(), padY.toFloat())
        l.draw(c)
        return bmp
    }

    private fun separator(): Bitmap {
        val bmp = Bitmap.createBitmap(width, 24, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val p = Paint().apply {
            color = Color.BLACK; strokeWidth = 2f
            pathEffect = DashPathEffect(floatArrayOf(8f, 6f), 0f)
        }
        c.drawLine(0f, 12f, width.toFloat(), 12f, p)
        return bmp
    }

    private fun loadPhoto(f: File): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(f.path, opts)
        if (opts.outWidth <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= width) sample *= 2
        val src = BitmapFactory.decodeFile(f.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        var w = width
        var h = (src.height.toFloat() * w / src.width).roundToInt()
        val maxH = prefs.maxPhotoHeight
        if (h > maxH) { w = (w.toFloat() * maxH / h).roundToInt(); h = maxH }
        val out = Bitmap.createBitmap(w, max(1, h), Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.WHITE) // sfondo bianco per PNG/sticker trasparenti
        c.drawBitmap(src, Rect(0, 0, src.width, src.height), Rect(0, 0, w, h), Paint(Paint.FILTER_BITMAP_FLAG))
        src.recycle()
        // padding sopra/sotto
        val framed = Bitmap.createBitmap(width, h + 8, Bitmap.Config.ARGB_8888)
        Canvas(framed).apply {
            drawColor(Color.WHITE)
            drawBitmap(out, ((width - w) / 2).toFloat(), 4f, null)
        }
        out.recycle()
        enhancePhoto(framed)
        return framed
    }

    /** Stira il contrasto e schiarisce i mezzitoni: le stampanti termiche tendono a impastare. */
    private fun enhancePhoto(b: Bitmap) {
        val n = b.width * b.height
        val px = IntArray(n)
        b.getPixels(px, 0, b.width, 0, 0, b.width, b.height)
        val hist = IntArray(256)
        val g = IntArray(n)
        for (i in 0 until n) {
            val p = px[i]
            val v = ((Color.red(p) * 299 + Color.green(p) * 587 + Color.blue(p) * 114) / 1000)
            g[i] = v; hist[v]++
        }
        var lo = 0; var hi = 255; var acc = 0
        for (i in 0..255) { acc += hist[i]; if (acc > n * 0.01) { lo = i; break } }
        acc = 0
        for (i in 255 downTo 0) { acc += hist[i]; if (acc > n * 0.01) { hi = i; break } }
        if (hi - lo < 40) { lo = 0; hi = 255 }
        val lut = IntArray(256) { v ->
            val t = ((v - lo).toFloat() / (hi - lo)).coerceIn(0f, 1f)
            (255 * t.pow(0.8f)).roundToInt()
        }
        for (i in 0 until n) { val v = lut[g[i]]; px[i] = Color.rgb(v, v, v) }
        b.setPixels(px, 0, b.width, 0, 0, b.width, b.height)
    }

    /** Floyd-Steinberg -> righe impacchettate LSB-first. */
    fun toMono(b: Bitmap): MonoImage {
        val w = b.width
        val h = b.height
        val px = IntArray(w * h)
        b.getPixels(px, 0, w, 0, 0, w, h)
        val lum = FloatArray(w * h) { i ->
            val p = px[i]
            val a = Color.alpha(p) / 255f
            val v = (Color.red(p) * 0.299f + Color.green(p) * 0.587f + Color.blue(p) * 0.114f)
            v * a + 255f * (1 - a)
        }
        val bpr = (w + 7) / 8
        val rows = ArrayList<ByteArray>(h)
        for (y in 0 until h) {
            val row = ByteArray(bpr)
            for (x in 0 until w) {
                val i = y * w + x
                val old = lum[i]
                val black = old < 128f
                val err = old - if (black) 0f else 255f
                if (black) row[x shr 3] = (row[x shr 3].toInt() or (1 shl (x and 7))).toByte()
                if (x + 1 < w) lum[i + 1] += err * 7 / 16
                if (y + 1 < h) {
                    if (x > 0) lum[i + w - 1] += err * 3 / 16
                    lum[i + w] += err * 5 / 16
                    if (x + 1 < w) lum[i + w + 1] += err * 1 / 16
                }
            }
            rows.add(row)
        }
        // elimina righe bianche finali in eccesso (lo spazio lo da' l'avanzamento carta)
        var last = rows.size
        while (last > 1 && rows[last - 1].all { it.toInt() == 0 }) last--
        return MonoImage(bpr * 8, rows.subList(0, min(rows.size, last + 4)).toList())
    }
}
