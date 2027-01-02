package com.priestemra.processing

import android.graphics.Bitmap
import kotlin.math.abs

/** Full-resolution burst fusion and finishing. Works in bands to stay within small heaps. */
object BurstFusion {
    private const val BAND = 128
    private const val TILE = 256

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
        val same = listOf(ref) + frames.filter { it.width == w && it.height == h }
        val scores = same.associateWith { sharpness(it) }
        val best = same.maxByOrNull { scores.getValue(it) } ?: ref
        // Drop clearly blurred frames; night shots get more slack because noise skews the score
        val minimum = scores.getValue(best) * (if (night) 0.45 else 0.6)
        val usable = same.filter { it !== best && scores.getValue(it) >= minimum }
            .map { it to align(best, it) }
            .filter { it.second.third < 24f }
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val limit = if (night) 40 else 24
        val base = IntArray(w * BAND)
        val other = IntArray(w * BAND)
        for (top in 0 until h step BAND) {
            val rows = minOf(BAND, h - top)
            best.getPixels(base, 0, w, 0, top, w, rows)
            val n = w * rows
            val r = IntArray(n) { (base[it] shr 16 and 255) * 256 }
            val g = IntArray(n) { (base[it] shr 8 and 255) * 256 }
            val b = IntArray(n) { (base[it] and 255) * 256 }
            val total = IntArray(n) { 256 }
            for ((sec, shift) in usable) {
                val (dx, dy, _) = shift
                // Refine alignment tile by tile to follow slight rotation and local movement
                for (tx in 0 until w step TILE) {
                    val left = maxOf(tx, -dx)
                    val right = minOf(tx + TILE, w, w - dx)
                    val high = maxOf(top, -dy)
                    val low = minOf(top + rows, h - dy)
                    val tw = right - left
                    val th = low - high
                    if (tw < 16 || th < 16) continue
                    val local = search(
                        gray(best, left, high, tw, th), gray(sec, left + dx, high + dy, tw, th),
                        tw, th, 0, 0, 3
                    )
                    if (local.third >= 20f) continue
                    val sx = dx + local.first
                    val sy = dy + local.second
                    val x0 = maxOf(left, -sx)
                    val cw = minOf(right, w - sx) - x0
                    val y0 = maxOf(high, -sy)
                    val y1 = minOf(low, h - sy)
                    if (cw <= 0 || y1 <= y0) continue
                    sec.getPixels(other, 0, w, x0 + sx, y0 + sy, cw, y1 - y0)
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
            }
            for (i in 0 until n) base[i] = (255 shl 24) or
                (r[i] / total[i] shl 16) or (g[i] / total[i] shl 8) or (b[i] / total[i])
            out.setPixels(base, 0, w, 0, top, w, rows)
        }
        return out to (usable.size + 1)
    }

    /** Edge energy on the centre of the frame; higher means less blur. */
    private fun sharpness(b: Bitmap): Long {
        val side = minOf(512, b.width, b.height)
        val a = gray(b, (b.width - side) / 2, (b.height - side) / 2, side, side)
        var sum = 0L
        for (y in 0 until side - 2) for (x in 0 until side - 2) {
            val i = y * side + x
            val dx = a[i + 2] - a[i]
            val dy = a[i + 2 * side] - a[i]
            sum += dx * dx + dy * dy
        }
        return sum
    }

    /** Black point, colour-noise cleanup, local contrast, gentle vibrance and sharpening. */
    fun finish(src: Bitmap, night: Boolean): Bitmap {
        val w = src.width
        val h = src.height
        val tiny = Bitmap.createScaledBitmap(src, maxOf(1, w / 32), maxOf(1, h / 32), true)
        val smooth = Bitmap.createScaledBitmap(tiny, w, h, true)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val hist = IntArray(256)
        var samples = 0
        for (y in 0 until h step 8) for (v in gray(src, 0, y, w, 1)) {
            hist[v]++
            samples++
        }
        var floor = 0
        var seen = hist[0]
        while (floor < 18 && seen <= samples / 100) seen += hist[++floor]
        val stretch = 255f / (255 - floor)
        val lift = if (night) 0.25f else 0.1f

        val px = IntArray(w * (BAND + 4))
        val local = IntArray(w * BAND)
        val res = IntArray(w * BAND)
        val near = IntArray(4)
        for (top in 0 until h step BAND) {
            val rows = minOf(BAND, h - top)
            val from = maxOf(0, top - 2)
            val count = minOf(h, top + rows + 2) - from
            src.getPixels(px, 0, w, 0, from, w, count)
            smooth.getPixels(local, 0, w, 0, top, w, rows)
            for (y in 0 until rows) for (x in 0 until w) {
                val row = y + top - from
                val i = row * w + x
                val p = px[i]
                val l = luma(p)
                near[0] = px[if (x > 1) i - 2 else i]
                near[1] = px[if (x < w - 2) i + 2 else i]
                near[2] = px[if (row > 1) i - 2 * w else i]
                near[3] = px[if (row < count - 2) i + 2 * w else i]
                // Average colour (not brightness) with similar neighbours
                var cr = (p shr 16 and 255) - l
                var cg = (p shr 8 and 255) - l
                var cb = (p and 255) - l
                var n = 1
                var lumaSum = 0
                for (q in near) {
                    val ql = luma(q)
                    lumaSum += ql
                    if (abs(ql - l) < 20) {
                        cr += (q shr 16 and 255) - ql
                        cg += (q shr 8 and 255) - ql
                        cb += (q and 255) - ql
                        n++
                    }
                }
                val edge = l - lumaSum / 4
                // Go easier on likely skin so pores and noise are not exaggerated
                val skin = cr > cg && cg > cb && cr - cb in (15 * n)..(110 * n)
                val strength = if (skin) 0.25f else 0.6f
                val sharp = if (abs(edge) > 3) (edge * strength).coerceIn(-16f, 16f) else 0f
                val m = luma(local[y * w + x])
                val clarity = ((l - m) * 0.12f).coerceIn(-10f, 10f)
                val dark = 1f - m / 255f
                val gain = 1f + lift * dark * dark * dark
                val tone = (l - floor) * stretch * gain + sharp + clarity
                val chroma = maxOf(cr, cg, cb) - minOf(cr, cg, cb)
                val vibrance = 1f + 0.15f * (1f - (chroma / (n * 255f)).coerceIn(0f, 1f))
                val scale = vibrance / n
                fun ch(c: Int) = (tone + c * scale).toInt().coerceIn(0, 255)
                res[y * w + x] = (255 shl 24) or (ch(cr) shl 16) or (ch(cg) shl 8) or ch(cb)
            }
            out.setPixels(res, 0, w, 0, top, w, rows)
        }
        if (smooth !== tiny) smooth.recycle()
        if (tiny !== src) tiny.recycle()
        return out
    }
}
