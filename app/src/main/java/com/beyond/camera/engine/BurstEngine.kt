package com.beyond.camera.engine

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import java.io.File
import kotlin.math.min

/**
 * Beyond Camera image engine. The work is done in Rust (`engine/`), on all processor cores; this class decodes the
 * phone's JPEGs for it. Large photos are merged in bands, so memory stays low at full sensor resolution.
 */
object BurstEngine {
    enum class Kind { DENOISE, HDR }

    class Params(
        val kind: Kind,
        /** 0..1: how much dark areas are lifted. */
        val shadows: Float = 0.3f,
        /** 0..1: how much bright areas are held back. */
        val highlights: Float = 0.3f,
        /** 0..1: colour-noise reduction strength. */
        val chroma: Float = 0.6f,
        /** 0..1: sharpening strength. */
        val sharpen: Float = 0.35f,
        val saturation: Float = 1.05f,
        /** Overall brightening in linear light (Night). Highlights are compressed, not clipped. */
        val gain: Float = 1f,
        /** 0..1: brightness-noise (grain) reduction. Follows the measured noise, so clean photos are untouched. */
        val grain: Float = 0.6f,
        /**
         * 0..1: how far the values above follow what the photo itself shows (backlight, dim or flat light, grain).
         * Read from the finished pixels in the engine, so every photo gets settings for its own light.
         */
        val adapt: Float = 0f
    )

    /** Cameras up to this size take several frames for every photo. */
    const val LOW_RESOLUTION = 5_500_000

    // Memory that turning the frames into a picture with four times the pixels takes, per camera pixel.
    private const val RECOVER_BYTES = 50L

    private const val BAND = 512 // rows merged at a time; a multiple of the engine's 32-pixel tiles

    /** Finishing only, for a single frame. Returns null if memory ran out. */
    fun enhanceSingle(jpeg: ByteArray, p: Params): Bitmap? = try {
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options())?.also { finish(0L, it, p) }
    } catch (e: OutOfMemoryError) {
        null
    }

    /**
     * Finishing only, for a photo that is already decoded (Portrait). Works in place when the bitmap
     * is mutable; otherwise on a copy. Returns the input unchanged if memory runs out.
     */
    fun enhanceBitmap(bitmap: Bitmap, p: Params): Bitmap = try {
        val target = if (bitmap.isMutable) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)?.also { bitmap.recycle() } ?: bitmap
        }
        if (target.isMutable) finish(0L, target, p)
        target
    } catch (e: OutOfMemoryError) {
        bitmap
    }

    /**
     * Aligns and merges a burst, then finishes it. For [Kind.HDR] the first frame must be the normal
     * exposure. Returns the result in sensor orientation, or null if merging wasn't possible.
     */
    fun process(input: List<ByteArray>, p: Params): Bitmap? {
        if (input.isEmpty()) return null
        val size = bounds(input[0])
        val (w, h) = size
        val frames = input.filter { bounds(it) == size }
        if (frames.size < 2 || w < 64 || h < 64) return enhanceSingle(input[0], p)
        val decoders = ArrayList<BitmapRegionDecoder>()
        val burst = RustEngine.burstNew(w, h, p.kind == Kind.HDR)
        try {
            for (jpeg in frames) {
                val quarter = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, options(4)) ?: return null
                val added = RustEngine.burstAdd(burst, quarter)
                quarter.recycle()
                if (!added) return null
                @Suppress("DEPRECATION")
                decoders.add(BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false) ?: return null)
            }
            val reference = RustEngine.burstAlign(burst)
            if (p.kind == Kind.DENOISE && w * h <= LOW_RESOLUTION && freeMemory() > 2 * RECOVER_BYTES * w * h) {
                recoverDetail(burst, decoders, w, h, p)?.let { return it }
            }

            val middle = (h - min(BAND, h)) / 2
            for (i in frames.indices) load(burst, decoders[i], i, w, middle, middle + min(BAND, h))
            RustEngine.burstMeasure(burst)

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            for (y0 in 0 until h step BAND) {
                val y1 = min(h, y0 + BAND)
                for (i in frames.indices) {
                    val span = if (i == reference) (y0.toLong() shl 32) or y1.toLong() else RustEngine.burstSpan(burst, i, y0, y1)
                    load(burst, decoders[i], i, w, (span shr 32).toInt(), span.toInt())
                }
                if (!RustEngine.burstMerge(burst, y0, y1, out)) {
                    out.recycle()
                    return null
                }
            }
            finish(burst, out, p)
            return out
        } catch (e: OutOfMemoryError) {
            return null
        } catch (e: Exception) {
            return null
        } finally {
            RustEngine.burstFree(burst)
            decoders.forEach { runCatching { it.recycle() } }
        }
    }

    /** A picture with twice the pixels per side, or null when the camera held still or memory is short. */
    private fun recoverDetail(burst: Long, decoders: List<BitmapRegionDecoder>, w: Int, h: Int, p: Params): Bitmap? {
        var out: Bitmap? = null
        return try {
            decoders.forEachIndexed { i, decoder -> load(burst, decoder, i, w, 0, h) }
            RustEngine.burstMeasure(burst)
            out = Bitmap.createBitmap(w * 2, h * 2, Bitmap.Config.ARGB_8888)
            if (RustEngine.burstRecover(burst, out)) {
                finish(0L, out, p)
                out
            } else {
                out.recycle()
                null
            }
        } catch (e: OutOfMemoryError) {
            out?.recycle()
            null
        }
    }

    /** Memory the phone can hand out without closing other apps' work, in bytes. */
    private fun freeMemory(): Long = runCatching {
        File("/proc/meminfo").useLines { lines ->
            lines.first { it.startsWith("MemAvailable:") }.filter(Char::isDigit).toLong() * 1024
        }
    }.getOrDefault(0L)

    /** Hands rows [top] until [bottom] of one frame to the engine. A frame that can't be read is left out. */
    private fun load(burst: Long, decoder: BitmapRegionDecoder, frame: Int, w: Int, top: Int, bottom: Int) {
        val rows = if (bottom <= top) null else runCatching { decoder.decodeRegion(Rect(0, top, w, bottom), options()) }.getOrNull()
        RustEngine.burstRows(burst, frame, top, rows?.takeIf { it.width == w && it.height == bottom - top })
        rows?.recycle()
    }

    private fun finish(burst: Long, photo: Bitmap, p: Params) {
        RustEngine.finish(burst, photo, p.shadows, p.highlights, p.chroma, p.sharpen, p.saturation, p.gain, p.grain, p.adapt)
    }

    private fun options(sample: Int = 1) = BitmapFactory.Options().apply {
        inSampleSize = sample
        inMutable = true
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }

    private fun bounds(jpeg: ByteArray): Pair<Int, Int> {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
        return o.outWidth to o.outHeight
    }
}

/** Brightness of an ARGB pixel, 0..255. */
internal fun luma(p: Int): Int = (((p shr 16) and 255) * 77 + ((p shr 8) and 255) * 150 + (p and 255) * 29) shr 8
