package com.beyond.camera.camera

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Exposure choices for dark scenes. More light per frame at a lower ISO gives a cleaner photo, but only up to
 * the point where hand shake smears it. Beyond that, more frames help and longer ones don't.
 */
internal object NightExposure {
    class Plan(val iso: Int, val exposureNs: Long, val frames: Int)

    /** Frames to merge when the phone doesn't allow manual exposure and Night stays on automatic. */
    const val AUTO_FRAMES = 5

    // 1/20 s is a whole number of flickers of both 50 Hz and 60 Hz lamps, so its multiples don't show bands.
    private const val STEP_NS = 50_000_000L

    /**
     * @param meteredIso ISO chosen by auto-exposure, including any boost applied after the sensor
     * @param stabilized whether the lens has optical stabilisation (allows 1/10 s instead of 1/20 s)
     * @return null when automatic exposure is already the better choice
     */
    fun plan(
        meteredIso: Int,
        meteredNs: Long,
        isoRange: IntRange,
        exposureRangeNs: LongRange,
        stabilized: Boolean
    ): Plan? {
        if (meteredIso <= 0 || meteredNs <= 0L) return null
        val metered = meteredIso.toDouble() * meteredNs
        // Near its highest ISO, auto-exposure has run out of room and the scene comes out too dark.
        val wanted = if (meteredIso >= isoRange.last * 0.8) metered * 2 else metered
        val longest = if (stabilized) 2 * STEP_NS else STEP_NS
        var exposure = min(longest, exposureRangeNs.last / STEP_NS * STEP_NS)
        if (exposure < STEP_NS || STEP_NS < exposureRangeNs.first) return null
        while (exposure > STEP_NS && wanted / exposure < isoRange.first) exposure -= STEP_NS
        if (wanted / exposure < isoRange.first) return null // bright enough for a short exposure
        val iso = min(isoRange.last.toDouble(), wanted / exposure).roundToInt()
        if (iso.toDouble() * exposure < metered * 0.98) return null // would be darker than automatic
        return Plan(iso, exposure, if (iso >= 800) 6 else 4)
    }

    /**
     * Auto-exposure frame-rate range for dim light: lets the shutter open longer than 1/30 s, but prefers
     * ranges that stop at 15 fps or above. A 7 fps range allows 1/7 s, which smears handheld photos and video.
     */
    fun dimFrameRate(ranges: List<IntRange>): IntRange? {
        val usable = ranges.filter { it.last in 24..30 && it.first <= 20 }
        return usable.filter { it.first >= 15 }.minByOrNull { it.first } ?: usable.maxByOrNull { it.first }
    }
}
