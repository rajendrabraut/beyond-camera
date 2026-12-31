package com.beyond.camera.camera

import java.util.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A full-resolution still judged against the instant photo it replaces, a frame of the phone's preview stream. Phones
 * edge-enhance and noise-reduce that stream at their own strength, so a steady still can look less crisp than it.
 */
class StillAgainstPreviewTest {
    @Test
    fun aSteadyStillReplacesAnEdgeEnhancedPreviewFrame() {
        val still = still(smear = 0, degrees = 0.0)
        for ((name, preview) in previews()) {
            // The detail kept depends on the preview's processing: against a sharpened one, far below the bar.
            if (name == "sharpened 1" || name == "sharpened 2") assertTrue(name, still.detailKept(preview) < Sharpness.KEEP)
            assertTrue("$name: ${still.steadiness(preview)}", still.replaces(preview, preview = true))
        }
    }

    @Test
    fun aStillSmearedByTheCameraMovingStaysRejected() {
        for (degrees in listOf(0.0, 30.0, 45.0, 90.0)) {
            val still = still(smear = LARGE_SMEAR, degrees = degrees)
            for ((name, preview) in previews()) {
                assertFalse("$degrees degrees, $name: ${still.steadiness(preview)}", still.replaces(preview, preview = true))
            }
        }
        // A smaller smear across or down still shows.
        for (degrees in listOf(0.0, 90.0)) {
            val still = still(smear = SMALL_SMEAR, degrees = degrees)
            for ((name, preview) in previews()) {
                assertFalse("$degrees degrees, $name: ${still.steadiness(preview)}", still.replaces(preview, preview = true))
            }
        }
    }

    @Test
    fun aPersonMovingBetweenTheTwoIsNotASmear() {
        val still = still(smear = 0, degrees = 0.0, personMoved = STILL_WIDTH / 25)
        for ((name, preview) in previews()) {
            assertTrue("$name: ${still.steadiness(preview)}", still.replaces(preview, preview = true))
        }
    }

    @Test
    fun aStillAgainstAnotherStillStillNeedsTheDetail() {
        // Night, flash and the phone maker's modes publish a camera still first: the detail kept decides, as before.
        val reference = Sharpness.measure(LumaImage(render(0, 0.0, 0, 4.0), STILL_WIDTH, STILL_HEIGHT).fitted(W, H))
        for (smear in listOf(0, SMALL_SMEAR, LARGE_SMEAR)) {
            val candidate = still(smear, 0.0)
            assertEquals(candidate.keepsDetailOf(reference), candidate.replaces(reference, preview = false))
        }
        assertTrue(still(0, 0.0).replaces(reference, preview = false))
        assertFalse(still(LARGE_SMEAR, 0.0).replaces(reference, preview = false))
    }

    @Test
    fun steadinessIsOneForTheSamePictureAndForAFlatOne() {
        val picture = still(0, 0.0)
        assertEquals(1f, picture.steadiness(picture), 1e-6f)
        val wall = Sharpness.measure(ByteArray(W * H) { 120.toByte() }, W, H)
        assertEquals(1f, wall.steadiness(picture), 0f)
    }

    /** The still at the size it's compared at, smeared by [smear] pixels (at full size) at [degrees]. */
    private fun still(smear: Int, degrees: Double, personMoved: Int = 0): Sharpness {
        val pixels = sharpen(render(smear, degrees, personMoved, 4.0), STILL_WIDTH, STILL_HEIGHT, 0.3f)
        return Sharpness.measure(LumaImage(pixels, STILL_WIDTH, STILL_HEIGHT).fitted(W, H))
    }

    /** The preview frame the way phones process it, at the size it's compared at. */
    private fun previews(): List<Pair<String, Sharpness>> {
        val small = LumaImage(render(0, 0.0, 0, 0.0), STILL_WIDTH, STILL_HEIGHT).fitted(PREVIEW_WIDTH, PREVIEW_HEIGHT)
        val grainy = addNoise(small.pixels, 2.0, 3)
        return listOf(
            "untouched" to grainy,
            "noise reduced" to denoise(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT),
            "sharpened 1" to sharpen(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT, 1f),
            "sharpened 2" to sharpen(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT, 2f),
            "sharpened and noise reduced" to sharpen(denoise(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT), PREVIEW_WIDTH, PREVIEW_HEIGHT, 0.8f)
        ).map { (name, pixels) -> name to Sharpness.measure(LumaImage(pixels, PREVIEW_WIDTH, PREVIEW_HEIGHT).fitted(W, H)) }
    }

    /**
     * A scene with edges at every angle (discs of every size), fine lines, and a smoothly shaded person with striped
     * clothes, moved by [personMoved] pixels; smeared by [smear] pixels at [degrees]; with grain of [grain] levels.
     */
    private fun render(smear: Int, degrees: Double, personMoved: Int, grain: Double): ByteArray {
        val w = STILL_WIDTH
        val h = STILL_HEIGHT
        val random = Random(3)
        val image = IntArray(w * h) { 128 }
        repeat(300) {
            val cx = random.nextDouble() * w
            val cy = random.nextDouble() * h
            val radius = 3 + random.nextDouble() * random.nextDouble() * random.nextDouble() * 60
            val value = 30 + random.nextInt(190)
            for (y in max(0, (cy - radius).toInt())..min(h - 1, (cy + radius).toInt())) {
                for (x in max(0, (cx - radius).toInt())..min(w - 1, (cx + radius).toInt())) {
                    if (hypot(x - cx, y - cy) < radius) image[y * w + x] = value
                }
            }
        }
        for (y in 0 until h) for (x in 0 until w) if ((x / 80 + y / 80) % 4 == 0 && x % 6 == 0) image[y * w + x] = 20
        val px = w / 2.0 + personMoved
        val py = h * 0.55
        val pr = h * 0.3
        for (y in 0 until h) for (x in 0 until w) {
            if (hypot(x - px, y - py) < pr) {
                val stripes = if (y > py) 20 * sin((y - py) / (h / 70.0)) else 0.0
                image[y * w + x] = (110 + 50 * (x - px) / pr + stripes).roundToInt()
            }
        }
        val sharp = ByteArray(w * h) { image[it].coerceIn(0, 255).toByte() }
        return addNoise(smeared(sharp, w, h, smear, degrees), grain, 5)
    }

    /** Averages [length] pixels along a line at [degrees]: the camera moving during the exposure. */
    private fun smeared(pixels: ByteArray, w: Int, h: Int, length: Int, degrees: Double): ByteArray {
        if (length <= 1) return pixels
        val steps = (0 until length).map { k ->
            val t = k - (length - 1) / 2.0
            (t * cos(Math.toRadians(degrees))).roundToInt() to (t * sin(Math.toRadians(degrees))).roundToInt()
        }
        return ByteArray(w * h) { i ->
            val x = i % w
            val y = i / w
            var sum = 0
            for ((dx, dy) in steps) sum += pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)].toInt() and 255
            ((sum + length / 2) / length).toByte()
        }
    }

    private fun boxMean(pixels: ByteArray, w: Int, h: Int): FloatArray = FloatArray(w * h) { i ->
        val x = i % w
        val y = i / w
        var sum = 0
        for (dy in -1..1) for (dx in -1..1) {
            sum += pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)].toInt() and 255
        }
        sum / 9f
    }

    /** Unsharp mask: the edge enhancement of a camera's stream. */
    private fun sharpen(pixels: ByteArray, w: Int, h: Int, amount: Float): ByteArray {
        val mean = boxMean(pixels, w, h)
        return ByteArray(w * h) { i ->
            val p = pixels[i].toInt() and 255
            (p + amount * (p - mean[i])).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    /** Fast noise reduction: small differences from the neighbourhood are mostly flattened. */
    private fun denoise(pixels: ByteArray, w: Int, h: Int): ByteArray {
        val mean = boxMean(pixels, w, h)
        return ByteArray(w * h) { i ->
            val p = pixels[i].toInt() and 255
            val d = p - mean[i]
            val k = if (kotlin.math.abs(d) < 6f) 0.9f else 0.9f * 6f / kotlin.math.abs(d)
            (p - k * d).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    private fun addNoise(pixels: ByteArray, sigma: Double, seed: Long): ByteArray {
        if (sigma == 0.0) return pixels
        val random = Random(seed)
        return ByteArray(pixels.size) { i ->
            ((pixels[i].toInt() and 255) + random.nextGaussian() * sigma).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    private companion object {
        // The still has twice the preview's pixels per side; both are compared at three quarters of the preview.
        const val STILL_WIDTH = 1600
        const val STILL_HEIGHT = 1200
        const val PREVIEW_WIDTH = 800
        const val PREVIEW_HEIGHT = 600
        const val W = 600
        const val H = 450

        // At the full still's size: the camera lowered during the still, and a smaller shake.
        const val LARGE_SMEAR = 12
        const val SMALL_SMEAR = 5
    }
}
