package com.themoon.y1.views

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Layout
import android.text.Spanned
import android.text.TextUtils
import android.util.AttributeSet
import android.util.LruCache
import android.widget.TextView
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.nio.ByteBuffer
import java.util.concurrent.Executors

/**
 * The TextView of the app: the letters at their true places, as on a Mac.
 *
 * Android 4.2/4.4 hints the glyphs (each advance is rounded to a whole pixel, and round letters lose their overshoot)
 * and the GPU renderer puts each glyph at a whole pixel. With no hinting alone the advances keep their fractions, but
 * the whole-pixel glyph places then make uneven gaps. So the text is drawn in software (Skia) with SUBPIXEL_TEXT_FLAG and
 * HINTING_OFF, and the GPU draws the result as a bitmap:
 * - Text that a view shows for the first time goes into a shared cache (the key is all that changes the pixels): one
 *   ALPHA_8 bitmap, only the columns with ink; the GPU adds the colour. A new screen with known texts draws no text.
 *   A full-width ARGB bitmap for each view (a software layer) needed a large free block in the fragmented Dalvik heap:
 *   each screen change then had a ~90 ms GC_FOR_ALLOC.
 * - New text on a view that showed text before (a reused list row, a Cover Flow card, a time) goes into the view's own
 *   ALPHA_8 bitmap, made one time.
 * - A marquee that moves: its line is drawn one time; each frame only moves it.
 * - Text with spans, a shadow or a compound drawable (which has its own colour): one full-colour bitmap for each view.
 * - No text (for example the focused-row arrow, a drawable on an empty view), or a view larger than one screen: drawn
 *   as usual.
 */
open class ClassyTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyle: Int = android.R.attr.textViewStyle,
) : TextView(context, attrs, defStyle) {

    /** Full-colour bitmap of this view (moving text with no line bitmap, spans, shadow, a drawable). */
    private var argb: Bitmap? = null

    /** ALPHA_8 bitmap of this view for new text after its first draw. */
    private var own: Bitmap? = null
    private var drewBefore = false

    /**
     * For a view whose text changes at each step (a Cover Flow card): it makes its own bitmap at its layout and draws
     * each text into it. Then a text that shows one time gets no bitmap in the shared cache, and no bitmap is made
     * while the user moves. A text bitmap is ~10 KB: the Dalvik heap of Android 4.4 does not move objects and often
     * has no free block of that size, so each new one needed a blocking GC (~95 ms on the Y2), or two.
     */
    protected var ownBitmapOnly = false

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (ownBitmapOnly && w > 0 && h > 0 && w.toLong() * h <= MAX_PIXELS) ownBitmap(w, h)
    }

    private fun ownBitmap(w: Int, h: Int): Bitmap =
        own?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ALPHA_8).also { own = it }

    init {
        paint.flags = paint.flags or Paint.SUBPIXEL_TEXT_FLAG
        paint.hinting = Paint.HINTING_OFF
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        val t = text
        // A view larger than one screen (for example the synced lyrics in their ScrollView) draws as usual: its bitmap
        // would be large for the Dalvik heap and can pass the GPU's texture limit
        if (!canvas.isHardwareAccelerated || w <= 0 || h <= 0 || (t.isEmpty() && hint.isNullOrEmpty()) ||
            w.toLong() * h > MAX_PIXELS || w > canvas.maximumBitmapWidth || h > canvas.maximumBitmapHeight
        ) {
            super.onDraw(canvas)
            return
        }
        val sx = scrollX.toFloat()
        val sy = scrollY.toFloat()
        val l = layout
        val d = compoundDrawables
        val drawable = d[0] != null || d[1] != null || d[2] != null || d[3] != null
        val plain = !drawable && t !is Spanned && shadowRadius == 0f && t.isNotEmpty()
        // The marquee moves only when the text is wider than the view
        val moving = ellipsize == TextUtils.TruncateAt.MARQUEE && (isSelected || isFocused) && l != null &&
            l.getLineWidth(0) > w - compoundPaddingLeft - compoundPaddingRight
        if (moving && plain && drawMarquee(canvas, l!!, t)) return
        if (moving || !plain) {
            val b = argb?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { argb = it }
            render(b, sx, sy)
            canvas.drawBitmap(b, sx, sy, null)
            return
        }
        argb = null
        tint.color = currentTextColor or OPAQUE
        val key = keyFor(t.toString(), w, h)
        val hit = cache.get(key)
        if (hit != null) {
            drewBefore = true
            canvas.drawBitmap(hit.bitmap, sx + hit.x0, sy, tint)
            return
        }
        if (drewBefore || ownBitmapOnly) {
            val o = ownBitmap(w, h)
            render(o, sx, sy)
            canvas.drawBitmap(o, sx, sy, tint)
            return
        }
        drewBefore = true
        val cached = renderToCache(w, h, sx, sy)
        cache.put(key, cached)
        canvas.drawBitmap(cached.bitmap, sx + cached.x0, sy, tint)
    }

    private fun keyFor(s: String, w: Int, h: Int) = Key(
        s, currentTextColor, textSize, typeface, paint.flags, w, h, gravity,
        paddingLeft, paddingTop, paddingRight, paddingBottom, maxLines, ellipsize, includeFontPadding,
        lineSpacingExtra, lineSpacingMultiplier, textScaleX,
    )

    /** Draws the view's text into the shared scratch bitmap and keeps the columns with ink. */
    private fun renderToCache(w: Int, h: Int, sx: Float, sy: Float): CachedText {
        val sc = scratch(w, h)
        render(sc, sx, sy)
        val rb = sc.rowBytes
        scratchBuf.clear()
        sc.copyPixelsToBuffer(scratchBuf)
        val ink = TextInk.columns(scratchBuf.array(), rb, w, h) ?: intArrayOf(0, 1)
        val b = Bitmap.createBitmap(ink[1] - ink[0], h, Bitmap.Config.ALPHA_8)
        src.set(ink[0], 0, ink[1], h)
        dst.set(0, 0, ink[1] - ink[0], h)
        copy.setBitmap(b)
        copy.drawBitmap(sc, src, dst, null)
        copy.setBitmap(null)
        return CachedText(b, ink[0])
    }

    /** Draws the view's text (TextView.onDraw) into [b] in software, as the view at its scroll position. */
    @SuppressLint("WrongCall") // onDraw on purpose: only the text, not the background and the fading edges of draw()
    private fun render(b: Bitmap, sx: Float, sy: Float) {
        warm(paint, currentTextColor)
        b.eraseColor(0)
        sw.setBitmap(b)
        val n = sw.save()
        sw.clipRect(0, 0, width, height)
        sw.translate(-sx, -sy)
        super.onDraw(sw)
        sw.restoreToCount(n)
        sw.setBitmap(null)
    }

    /**
     * A moving marquee: the full line is drawn one time (cache) and each frame only moves it, as TextView.onDraw does
     * (Android 4.2/4.4: clip, translate to the layout, minus the scroll, and the ghost copy). False when the marquee
     * state cannot be read: then the caller draws in software at each frame.
     */
    private fun drawMarquee(canvas: Canvas, l: Layout, t: CharSequence): Boolean {
        val m = Marquee.of(this) ?: return false
        if (!Marquee.running(m) || l.lineCount != 1 || l.getParagraphDirection(0) != Layout.DIR_LEFT_TO_RIGHT) return false
        val voff = Marquee.verticalOffset(this) ?: return false
        // Centred text has room at its left in the very wide layout of a single line; the view is scrolled over it
        val lineLeft = l.getLineLeft(0)
        val lw = Math.ceil(l.getLineWidth(0).toDouble()).toInt()
        val lh = l.height
        if (lw <= 0 || lh <= 0 || lw + 2 * PAD > canvas.maximumBitmapWidth || lh > canvas.maximumBitmapHeight) return false
        val key = keyFor(t.toString(), -lw, lh)
        val line = cache.get(key) ?: run {
            val b = Bitmap.createBitmap(lw + 2 * PAD, lh, Bitmap.Config.ALPHA_8)
            warm(paint, currentTextColor)
            paint.color = currentTextColor
            sw.setBitmap(b)
            val n = sw.save()
            sw.translate(PAD - lineLeft, 0f)
            l.draw(sw)
            sw.restoreToCount(n)
            sw.setBitmap(null)
            CachedText(b, -PAD).also { cache.put(key, it) }
        }
        val sx = scrollX
        val sy = scrollY
        val vspace = bottom - top - extendedPaddingBottom - extendedPaddingTop
        val clipLeft = (compoundPaddingLeft + sx).toFloat()
        val clipTop = (if (sy == 0) 0 else extendedPaddingTop + sy).toFloat()
        val clipRight = (right - left - compoundPaddingRight + sx).toFloat()
        val clipBottom = (bottom - top + sy - (if (sy == l.height - vspace) 0 else extendedPaddingBottom)).toFloat()
        tint.color = currentTextColor or OPAQUE
        val n = canvas.save()
        canvas.clipRect(clipLeft, clipTop, clipRight, clipBottom)
        canvas.translate(compoundPaddingLeft + lineLeft, (extendedPaddingTop + voff).toFloat())
        val dx = -Marquee.scroll(m)
        canvas.drawBitmap(line.bitmap, dx + line.x0, 0f, tint)
        if (Marquee.ghost(m)) canvas.drawBitmap(line.bitmap, dx + Marquee.ghostOffset(m).toInt() + line.x0, 0f, tint)
        canvas.restoreToCount(n)
        return true
    }

    private class CachedText(val bitmap: Bitmap, val x0: Int)

    private data class Key(
        val text: String, val color: Int, val size: Float, val typeface: Typeface?, val flags: Int,
        val w: Int, val h: Int, val gravity: Int, val pl: Int, val pt: Int, val pr: Int, val pb: Int,
        val maxLines: Int, val ellipsize: TextUtils.TruncateAt?, val fontPadding: Boolean,
        val spacingExtra: Float, val spacingMult: Float, val scaleX: Float,
    )

    /** TextView's marquee state (private in Android 4.2 and 4.4; read with reflection, null when not there). */
    private object Marquee {
        private val field: Field? = runCatching {
            TextView::class.java.getDeclaredField("mMarquee").apply { isAccessible = true }
        }.getOrNull()
        private val cls: Class<*>? = runCatching { Class.forName("android.widget.TextView\$Marquee") }.getOrNull()
        private fun method(name: String): Method? =
            runCatching { cls!!.getDeclaredMethod(name).apply { isAccessible = true } }.getOrNull()
        private val isRunning = method("isRunning")
        private val getScroll = method("getScroll")
        private val shouldDrawGhost = method("shouldDrawGhost")
        private val getGhostOffset = method("getGhostOffset")
        private val voffset: Method? = runCatching {
            TextView::class.java.getDeclaredMethod("getVerticalOffset", Boolean::class.javaPrimitiveType)
                .apply { isAccessible = true }
        }.getOrNull()
        private val ok = field != null && isRunning != null && getScroll != null && shouldDrawGhost != null &&
            getGhostOffset != null && voffset != null

        fun of(v: TextView): Any? = if (ok) runCatching { field!!.get(v) }.getOrNull() else null
        fun running(m: Any) = isRunning!!.invoke(m) as Boolean
        fun scroll(m: Any) = getScroll!!.invoke(m) as Float
        fun ghost(m: Any) = shouldDrawGhost!!.invoke(m) as Boolean
        fun ghostOffset(m: Any) = getGhostOffset!!.invoke(m) as Float
        fun verticalOffset(v: TextView): Int? = runCatching { voffset!!.invoke(v, false) as Int }.getOrNull()
    }

    companion object {
        private const val OPAQUE = 0xFF000000.toInt()
        private const val PAD = 4
        /** The largest view that draws in software: one screen of the Y2 (480 × 360). */
        private const val MAX_PIXELS = 480L * 360
        /** The menus need ~200 KB. */
        private const val CACHE_BYTES = 2 * 1024 * 1024

        private val cache = object : LruCache<Key, CachedText>(CACHE_BYTES) {
            override fun sizeOf(key: Key, value: CachedText) = value.bitmap.rowBytes * value.bitmap.height
        }
        private val sw = Canvas()
        private val copy = Canvas()
        private val tint = Paint()
        private val src = Rect()
        private val dst = Rect()

        /**
         * One ALPHA_8 bitmap for the first draw of new text: the largest width and height so far, but not more than
         * [MAX_PIXELS] (then only the size of this view).
         */
        private var scratchBmp: Bitmap? = null
        private var scratchBuf: ByteBuffer = ByteBuffer.allocate(0)

        private fun scratch(w: Int, h: Int): Bitmap {
            val c = scratchBmp
            if (c != null && c.width >= w && c.height >= h) return c
            var bw = maxOf(w, c?.width ?: 0)
            var bh = maxOf(h, c?.height ?: 0)
            if (bw.toLong() * bh > MAX_PIXELS) { bw = w; bh = h }
            val b = Bitmap.createBitmap(bw, bh, Bitmap.Config.ALPHA_8)
            scratchBmp = b
            scratchBuf = ByteBuffer.allocate(b.rowBytes * b.height)
            return b
        }

        /**
         * Skia makes each glyph for each of its 4 subpixel places the first time it draws it. A low-priority thread
         * draws all Latin glyphs one time for each font, size and colour, so that the main thread finds them in
         * Skia's glyph cache (a first pass through new albums in Cover Flow was slower without it).
         */
        private val warmed = HashSet<String>()
        private val warmer = Executors.newSingleThreadExecutor { r -> Thread(r, "TextWarm").apply { priority = Thread.MIN_PRIORITY } }
        private val GLYPHS: String = buildString {
            for (c in 0x20..0x7E) append(c.toChar())
            for (c in 0xA0..0xFF) append(c.toChar())
            append("‘’“”–—…•")
        }

        private fun warm(p: Paint, color: Int) {
            if (!warmed.add("${System.identityHashCode(p.typeface)}/${p.textSize}/${p.flags}/$color")) return
            val q = Paint(p).apply { this.color = color }
            warmer.execute {
                val size = q.textSize
                val c = Canvas(Bitmap.createBitmap((size * 3).toInt() + 8, (size * 2).toInt() + 4, Bitmap.Config.ALPHA_8))
                val one = CharArray(1)
                for (ch in GLYPHS) {
                    one[0] = ch
                    for (phase in 0 until 4) c.drawText(one, 0, 1, 4f + phase * 0.25f, size * 1.4f, q)
                }
            }
        }
    }
}
