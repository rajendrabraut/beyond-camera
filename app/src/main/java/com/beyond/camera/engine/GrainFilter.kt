package com.beyond.camera.engine

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Reads [count] rows of ARGB pixels starting at row [y] into the array (row 0 first). */
internal fun interface RowReader {
    fun read(y: Int, count: Int, into: IntArray)
}

internal fun interface RowWriter {
    fun write(y: Int, count: Int, from: IntArray)
}

/**
 * Brightness noise (grain) of one photo, measured per brightness level, in 8-bit units.
 * Dark areas are usually much noisier than bright ones, so a single number is not enough.
 */
internal class NoiseModel private constructor(private val bySigma: FloatArray) {
    /** Noise at brightness [luma] (0..255). */
    fun at(luma: Int): Float = bySigma[luma.coerceIn(0, 255)]

    /** Average over dark and middle tones, where noise shows. */
    fun typical(): Float = (24..160).sumOf { bySigma[it].toDouble() }.toFloat() / 137f

    companion object {
        private const val TILE = 16
        private const val BINS = 16
        private const val LAG = 3 // neighbouring pixels share noise after the phone's processing; look further
        private const val MIN_TILES = 6

        /** Uses flat tiles only (the calmest quarter at each brightness), so texture isn't mistaken for noise. */
        fun measure(w: Int, h: Int, reader: RowReader): NoiseModel {
            val flat = FloatArray(256)
            if (w < TILE + 2 * LAG || h < TILE) return NoiseModel(flat)
            val stepX = max(TILE, w / 96)
            val stepY = max(TILE, h / 72)
            val rows = IntArray(w * TILE)
            val found = Array(BINS) { ArrayList<Float>() }
            var y = 0
            while (y + TILE <= h) {
                reader.read(y, TILE, rows)
                var x = 0
                while (x + TILE + 2 * LAG <= w) {
                    var diff = 0
                    var mean = 0
                    for (j in 0 until TILE) {
                        val row = j * w + x
                        for (i in 0 until TILE) {
                            val a = luma(rows[row + i])
                            // Three points, so an even slope (sky, a lit wall) cancels out and isn't taken for noise.
                            diff += abs(a - 2 * luma(rows[row + i + LAG]) + luma(rows[row + i + 2 * LAG]))
                            mean += a
                        }
                    }
                    mean /= TILE * TILE
                    // For pure noise the mean absolute value of that difference is 1.954 sigma.
                    if (mean in 3..250) found[mean * BINS / 256].add(diff / (TILE * TILE * 1.954f))
                    x += stepX
                }
                y += stepY
            }
            val bins = FloatArray(BINS) { b ->
                val tiles = found[b]
                if (tiles.size < MIN_TILES) -1f else {
                    tiles.sort()
                    tiles[tiles.size / 4]
                }
            }
            if (bins.none { it >= 0f }) return NoiseModel(flat)
            // Levels without enough flat tiles borrow the nearest measured level.
            val filled = FloatArray(BINS) { b ->
                (0 until BINS).filter { bins[it] >= 0f }.minByOrNull { abs(it - b) }?.let { bins[it] } ?: 0f
            }
            for (v in 0..255) {
                val p = ((v + 0.5f) * BINS / 256f - 0.5f).coerceIn(0f, BINS - 1f)
                val i = p.toInt()
                val j = min(BINS - 1, i + 1)
                flat[v] = filled[i] + (filled[j] - filled[i]) * (p - i)
            }
            return NoiseModel(flat)
        }
    }
}

/**
 * Removes brightness grain while keeping edges and texture: a self-guided filter (He, Sun and Tang, 2010)
 * whose smoothing follows the measured noise. Where local contrast is no larger than the noise the area is
 * smoothed; where it is larger (edges, text, texture) the pixels are kept.
 */
internal object GrainFilter {
    private const val R = 3
    private const val PAD = 2 * R
    private const val ROWS = 64

    /** Below this noise level the photo is already clean and is left alone. */
    const val CLEAN = 1.2f

    fun apply(w: Int, h: Int, noise: NoiseModel, strength: Float, reader: RowReader, writer: RowWriter) {
        if (strength <= 0f || w <= 2 * PAD || h <= 2 * PAD) return
        if ((0..255).all { noise.at(it) < CLEAN }) return
        val variance = FloatArray(256) { v ->
            val s = noise.at(v)
            if (s < CLEAN) 0f else NOISE_MARGIN * s * s
        }
        val tall = ROWS + 2 * PAD
        val px = IntArray(w * tall)
        val fresh = IntArray(w * (ROWS + PAD))
        val y1 = FloatArray(w * tall)
        val y2 = FloatArray(w * tall)
        val mean = FloatArray(w * tall)
        val sq = FloatArray(w * tall)
        val tmp = FloatArray(w * tall)
        val out = IntArray(w * ROWS)
        val carry = IntArray(w * PAD) // original rows above the strip, already overwritten in the photo
        var y0 = 0
        while (y0 < h) {
            val n = min(ROWS, h - y0)
            val below = min(PAD, h - y0 - n)
            reader.read(y0, n + below, fresh)
            if (y0 > 0) System.arraycopy(carry, 0, px, 0, w * PAD)
            else for (j in 0 until PAD) System.arraycopy(fresh, 0, px, j * w, w)
            System.arraycopy(fresh, 0, px, PAD * w, w * (n + below))
            for (j in n + below until n + PAD) System.arraycopy(fresh, (n + below - 1) * w, px, (PAD + j) * w, w)
            val total = n + 2 * PAD
            // Keep the last originals for the next strip (strips are taller than PAD except the last one).
            if (n == ROWS) System.arraycopy(px, n * w, carry, 0, w * PAD)

            for (k in 0 until w * total) {
                val v = luma(px[k]).toFloat()
                y1[k] = v
                y2[k] = v * v
            }
            box(y1, mean, tmp, w, total)
            box(y2, sq, tmp, w, total)
            for (k in 0 until w * total) {
                val m = mean[k]
                val v = max(0f, sq[k] - m * m)
                val noiseVar = variance[m.toInt().coerceIn(0, 255)]
                val a = if (noiseVar == 0f) 1f else if (v <= noiseVar) 0f else (v - noiseVar) / v
                sq[k] = a
                y2[k] = m * (1f - a)
            }
            box(sq, mean, tmp, w, total)
            box(y2, sq, tmp, w, total)
            for (j in 0 until n) {
                for (x in 0 until w) {
                    val k = (j + PAD) * w + x
                    val p = px[k]
                    val delta = Math.round((mean[k] * y1[k] + sq[k] - y1[k]) * strength)
                    out[j * w + x] = if (delta == 0) p else (0xFF shl 24) or
                        (clamp(((p shr 16) and 255) + delta) shl 16) or
                        (clamp(((p shr 8) and 255) + delta) shl 8) or
                        clamp((p and 255) + delta)
                }
            }
            writer.write(y0, n, out)
            y0 += n
        }
    }

    private const val NOISE_MARGIN = 1.6f

    /** Mean over a (2R+1) square, edges repeated. */
    private fun box(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int) {
        val inv = 1f / (2 * R + 1)
        for (y in 0 until h) {
            val row = y * w
            var sum = 0f
            for (k in -R..R) sum += src[row + k.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[row + x] = sum * inv
                sum += src[row + min(w - 1, x + R + 1)] - src[row + max(0, x - R)]
            }
        }
        for (y in 0 until h) {
            val row = y * w
            java.util.Arrays.fill(dst, row, row + w, 0f)
            for (k in -R..R) {
                val from = (y + k).coerceIn(0, h - 1) * w
                for (x in 0 until w) dst[row + x] += tmp[from + x]
            }
            for (x in 0 until w) dst[row + x] *= inv
        }
    }

    private fun clamp(v: Int): Int = if (v < 0) 0 else if (v > 255) 255 else v
}

internal fun luma(p: Int): Int = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
