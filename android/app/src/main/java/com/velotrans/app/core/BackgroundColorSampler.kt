package com.velotrans.app.core

import android.graphics.Bitmap
import android.graphics.Color
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Samples median border pixels around a text bounding box to match original background color,
 * and computes WCAG 2.1 contrasting foreground color (dark or light).
 */
object BackgroundColorSampler {

    data class StyleSample(val bgColor: Int, val textColor: Int)

    fun sample(bitmap: Bitmap, left: Int, top: Int, right: Int, bottom: Int): StyleSample {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 2 || h <= 2) {
            return StyleSample(Color.argb(230, 17, 24, 39), Color.WHITE)
        }

        val pad = 3
        val x0 = (left - pad).coerceIn(0, w - 1)
        val x1 = (right + pad).coerceIn(0, w - 1)
        val y0 = (top - pad).coerceIn(0, h - 1)
        val y1 = (bottom + pad).coerceIn(0, h - 1)

        val rs = IntArray(32)
        val gs = IntArray(32)
        val bs = IntArray(32)
        var count = 0

        fun addPixel(px: Int, py: Int) {
            if (count >= 32) return
            val c = bitmap.getPixel(px.coerceIn(0, w - 1), py.coerceIn(0, h - 1))
            rs[count] = Color.red(c)
            gs[count] = Color.green(c)
            bs[count] = Color.blue(c)
            count++
        }

        val samplesPerEdge = 6
        val dx = (x1 - x0).coerceAtLeast(1)
        val dy = (y1 - y0).coerceAtLeast(1)

        for (i in 0 until samplesPerEdge) {
            val sx = x0 + (dx * i) / samplesPerEdge
            val sy = y0 + (dy * i) / samplesPerEdge
            addPixel(sx, y0) // top edge
            addPixel(sx, y1) // bottom edge
            addPixel(x0, sy) // left edge
            addPixel(x1, sy) // right edge
        }

        if (count == 0) {
            return StyleSample(Color.argb(230, 17, 24, 39), Color.WHITE)
        }

        val medR = median(rs, count)
        val medG = median(gs, count)
        val medB = median(bs, count)

        val bgColor = Color.argb(236, medR, medG, medB)
        val luminance = relativeLuminance(medR, medG, medB)
        // WCAG luminance threshold tuned for crisp overlaid translation legibility
        val textColor = if (luminance > 0.36) Color.rgb(15, 23, 42) else Color.rgb(248, 250, 252)
        return StyleSample(bgColor, textColor)
    }

    private fun median(arr: IntArray, count: Int): Int {
        val copy = arr.copyOf(count)
        copy.sort()
        return copy[count / 2]
    }

    private fun relativeLuminance(r: Int, g: Int, b: Int): Double {
        fun channel(v: Int): Double {
            val s = v / 255.0
            return if (s <= 0.03928) s / 12.92 else ((s + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * channel(r) + 0.7152 * channel(g) + 0.0722 * channel(b)
    }

    /**
     * Converts an arbitrary crop Bitmap into a compact 9x8 (72-byte) row-major grayscale array
     * suitable for Rust's 64-bit dHash frame-diff check.
     */
    fun toGrayscale9x8(source: Bitmap): ByteArray {
        val scaled = if (source.width != 9 || source.height != 8) {
            Bitmap.createScaledBitmap(source, 9, 8, true)
        } else {
            source
        }
        return try {
            val pixels = IntArray(72)
            scaled.getPixels(pixels, 0, 9, 0, 0, 9, 8)
            ByteArray(72) { i ->
                val c = pixels[i]
                val lum = (0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c))
                    .roundToInt()
                    .coerceIn(0, 255)
                lum.toByte()
            }
        } finally {
            if (scaled !== source && !scaled.isRecycled) {
                scaled.recycle()
            }
        }
    }
}
