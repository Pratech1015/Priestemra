package com.priestemra.processing

import android.graphics.Bitmap
import kotlin.math.abs

/** Full-resolution burst fusion and finishing. Works in bands to stay within small heaps. */
object BurstFusion {
    private const val BAND = 128

    private fun luma(p: Int) = (77 * (p shr 16 and 255) + 150 * (p shr 8 and 255) + 29 * (p and 255)) shr 8

    private fun gray(b: Bitmap, x: Int, y: Int, w: Int, h: Int): IntArray {
        val a = IntArray(w * h)
        b.getPixels(a, 0, w, x, y, w, h)
        for (i in a.indices) a[i] = luma(a[i])
        return a
    }

    /** Best (dx, dy, meanError) such that b(x+dx, y+dy) matches a(x, y). */
    private fun search(a: IntArray, b: IntArray, w: Int, h: Int, cx: Int, cy: Int, r: Int): Triple<Int, Int, Float> {
        var best = Triple(cx, cy, Float.MAX_VALUE)
        for (dy in cy - r..cy + r) for (dx in cx - r..cx + r) {
            var sum = 0L
            var n = 0
            for (y in maxOf(0, -dy) until minOf(h, h - dy) step 2)
                for (x in maxOf(0, -dx) until minOf(w, w - dx) step 2) {
                    sum += abs(a[y * w + x] - b[(y + dy) * w + x + dx])
                    n++
                }
            if (n > 0 && sum.toFloat() / n < best.third) best = Triple(dx, dy, sum.toFloat() / n)
        }
        return best
    }

    /** Coarse search on a thumbnail, then refinement on a full-res centre patch. */
    private fun align(ref: Bitmap, sec: Bitmap): Triple<Int, Int, Float> {
        val sw = 256
        val sh = maxOf(1, ref.height * sw / ref.width)
        fun small(b: Bitmap): IntArray {
            val s = Bitmap.createScaledBitmap(b, sw, sh, true)
            return gray(s, 0, 0, sw, sh).also { if (s !== b) s.recycle() }
        }
        val c = search(small(ref), small(sec), sw, sh, 0, 0, 10)
        val scale = ref.width.toFloat() / sw
        val side = minOf(384, ref.width, ref.height)
        val x = (ref.width - side) / 2
        val y = (ref.height - side) / 2
        return search(
            gray(ref, x, y, side, side), gray(sec, x, y, side, side), side, side,
            (c.first * scale).toInt(), (c.second * scale).toInt(), (scale / 2).toInt() + 1
        )
    }

    /** Averages aligned frames, rejecting pixels that moved. Returns the image and frames used. */
    fun fuse(ref: Bitmap, frames: List<Bitmap>, night: Boolean): Pair<Bitmap, Int> {
        val w = ref.width
        val h = ref.height
        val usable = frames.filter { it.width == w && it.height == h }
            .map { it to align(ref, it) }
            .filter { it.second.third < 24f }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val limit = if (night) 40 else 24
        val base = IntArray(w * BAND)
        val other = IntArray(w * BAND)
        for (top in 0 until h step BAND) {
            val rows = minOf(BAND, h - top)
            ref.getPixels(base, 0, w, 0, top, w, rows)
            val n = w * rows
            val r = IntArray(n) { (base[it] shr 16 and 255) * 256 }
            val g = IntArray(n) { (base[it] shr 8 and 255) * 256 }
            val b = IntArray(n) { (base[it] and 255) * 256 }
            val total = IntArray(n) { 256 }
            for ((sec, shift) in usable) {
                val (dx, dy, _) = shift
                val y0 = maxOf(top, -dy)
                val y1 = minOf(top + rows, h - dy)
                val x0 = maxOf(0, -dx)
                val cw = minOf(w, w - dx) - x0
                if (y1 <= y0 || cw <= 0) continue
                sec.getPixels(other, 0, w, x0 + dx, y0 + dy, cw, y1 - y0)
                for (y in y0 until y1) for (x in 0 until cw) {
                    val i = (y - top) * w + x + x0
                    val p = other[(y - y0) * w + x]
                    val diff = abs(luma(p) - luma(base[i]))
                    if (diff >= limit) continue
                    val k = 256 * (limit - diff) / limit
                    r[i] += (p shr 16 and 255) * k
                    g[i] += (p shr 8 and 255) * k
                    b[i] += (p and 255) * k
                    total[i] += k
                }
            }
            for (i in 0 until n) base[i] = (255 shl 24) or
                (r[i] / total[i] shl 16) or (g[i] / total[i] shl 8) or (b[i] / total[i])
            out.setPixels(base, 0, w, 0, top, w, rows)
        }
        return out to (usable.size + 1)
    }

    /** Local shadow lift, highlight softening and mild luma-only sharpening. */
    fun finish(src: Bitmap, night: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        val mw = maxOf(1, w / 32)
        val mh = maxOf(1, h / 32)
        val tiny = Bitmap.createScaledBitmap(src, mw, mh, true)
        val smooth = Bitmap.createScaledBitmap(tiny, w, h, true)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val lift = if (night) 0.55f else 0.3f
        val px = IntArray(w * (BAND + 2))
        val local = IntArray(w * BAND)
        val res = IntArray(w * BAND)
        for (top in 0 until h step BAND) {
            val rows = minOf(BAND, h - top)
            val from = maxOf(0, top - 1)
            val count = minOf(h, top + rows + 1) - from
            src.getPixels(px, 0, w, 0, from, w, count)
            smooth.getPixels(local, 0, w, 0, top, w, rows)
            for (y in 0 until rows) for (x in 0 until w) {
                val row = y + top - from
                val i = row * w + x
                val p = px[i]
                val l = luma(p)
                val around = (luma(px[if (x > 0) i - 1 else i]) + luma(px[if (x < w - 1) i + 1 else i]) +
                    luma(px[if (row > 0) i - w else i]) + luma(px[if (row < count - 1) i + w else i])) / 4
                val edge = l - around
                // Threshold keeps flat-area noise from being sharpened
                val sharp = if (abs(edge) > 3) (edge * 0.5f).coerceIn(-12f, 12f) else 0f
                val m = luma(local[y * w + x]) / 255f
                val dark = (1f - m) * (1f - m) * (1f - m)
                val gain = 1f + lift * dark - 0.08f * m * m * (l / 255f)
                fun ch(v: Int) = (v * gain + sharp).toInt().coerceIn(0, 255)
                res[y * w + x] = (255 shl 24) or (ch(p shr 16 and 255) shl 16) or
                    (ch(p shr 8 and 255) shl 8) or ch(p and 255)
            }
            out.setPixels(res, 0, w, 0, top, w, rows)
        }
        if (smooth !== tiny) smooth.recycle()
        if (tiny !== src) tiny.recycle()
        return out
    }
}
