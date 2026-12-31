package com.beyond.camera.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Exposures for the darker and brighter HDR frames, set directly on the sensor.
 *
 * Exposure compensation makes auto-exposure walk to the new brightness, which takes several frames and on some phones
 * most of a second. With manual control the sensor takes the new exposure within a few frames, so the three HDR frames
 * come back to back. The darker frame keeps the ISO and shortens the shutter (sharper highlights); the brighter frame
 * lengthens the shutter only as far as hands stay steady, then raises the ISO.
 */
internal object BracketPlan {
    class Exposure(val iso: Int, val exposureNs: Long) {
        val light: Double get() = iso.toDouble() * exposureNs
    }

    // Hand shake smears longer exposures, and a full-resolution still shows it: phones keep handheld frames at about
    // 1/30 s or shorter without optical stabilisation, and about 1/15 s with it. The brighter frame gives the shadows.
    private const val STEADY_NS = 33_333_333L
    private const val STEADY_STABILIZED_NS = 66_666_666L

    /**
     * @param meteredIso ISO chosen by auto-exposure, including any boost after the sensor
     * @param stops how much brighter (above 0) or darker (below 0) than the metered exposure
     * @return null when the sensor can't move at least one stop that way; use exposure compensation then
     */
    fun plan(
        meteredIso: Int,
        meteredNs: Long,
        stops: Float,
        isoRange: IntRange,
        exposureRangeNs: LongRange,
        stabilized: Boolean
    ): Exposure? {
        if (meteredIso <= 0 || meteredNs <= 0L || stops == 0f) return null
        if (isoRange.isEmpty() || exposureRangeNs.isEmpty()) return null
        val metered = meteredIso.toDouble() * meteredNs
        val wanted = metered * 2.0.pow(stops.toDouble())
        val steady = min(if (stabilized) STEADY_STABILIZED_NS else STEADY_NS, exposureRangeNs.last)
        val iso0 = meteredIso.coerceIn(isoRange)
        var exposure = (wanted / iso0).toLong()
        var iso = iso0
        if (stops > 0 && exposure > max(steady, meteredNs)) {
            exposure = max(steady, meteredNs).coerceAtMost(exposureRangeNs.last)
            iso = (wanted / exposure).roundToInt().coerceIn(isoRange)
        }
        if (exposure < exposureRangeNs.first) {
            exposure = exposureRangeNs.first
            iso = (wanted / exposure).roundToInt().coerceIn(isoRange)
        }
        exposure = exposure.coerceIn(exposureRangeNs)
        val got = Exposure(iso, exposure)
        // At least one stop the right way, or the frame adds nothing to the merge.
        val moved = got.light / metered
        if (stops > 0 && moved < 2.0) return null
        if (stops < 0 && moved > 0.5) return null
        return got
    }

    /**
     * Which HDR frames this scene needs, from the live view's share of blown-out and of crushed pixels: a darker one
     * for highlights, a brighter one for shadows. Fewer frames mean a faster capture.
     */
    fun steps(clipped: Float, shadows: Float): List<Float> = buildList {
        if (clipped >= 0.004f) add(if (clipped >= 0.08f) -3f else -2f)
        if (shadows >= 0.03f) add(if (shadows >= 0.25f) 2f else 1.5f)
        if (isEmpty()) {
            add(-2f)
            add(2f)
        }
    }

    /**
     * True when a frame's exposure (from its EXIF, ISO x seconds) shows the shift that was asked for. A frame taken
     * before the new exposure reached the sensor would only add a copy of the normal frame.
     */
    fun shifted(normal: Double, frame: Double, stops: Float): Boolean {
        if (normal <= 0.0 || frame <= 0.0) return true // can't tell: keep it, the merge measures it again anyway
        val moved = kotlin.math.log2(frame / normal)
        return abs(moved) >= 0.7 && (moved > 0) == (stops > 0)
    }
}
