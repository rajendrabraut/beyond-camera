package com.beyond.camera.engine

import android.graphics.Bitmap

/** The Rust image engine in `engine/`. Pixels stay in the bitmaps (ARGB_8888); see `engine/src/android.rs`. */
internal object RustEngine {
    init {
        System.loadLibrary("beyond_engine")
    }

    external fun burstNew(width: Int, height: Int, hdr: Boolean): Long
    external fun burstFree(burst: Long)
    external fun burstAdd(burst: Long, quarter: Bitmap): Boolean
    external fun burstAlign(burst: Long): Int

    /** Rows of [frame] needed to merge rows [y0]..[y1]: top in the upper 32 bits, bottom in the lower. */
    external fun burstSpan(burst: Long, frame: Int, y0: Int, y1: Int): Long
    external fun burstRows(burst: Long, frame: Int, top: Int, rows: Bitmap?): Boolean
    external fun burstMeasure(burst: Long)
    external fun burstMerge(burst: Long, y0: Int, y1: Int, out: Bitmap): Boolean
    external fun burstRecover(burst: Long, out: Bitmap): Boolean
    external fun finish(
        burst: Long, photo: Bitmap, shadows: Float, highlights: Float, chroma: Float, sharpen: Float,
        saturation: Float, gain: Float, grain: Float, adapt: Float
    ): Boolean
}
