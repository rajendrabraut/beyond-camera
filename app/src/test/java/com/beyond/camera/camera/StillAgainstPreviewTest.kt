package com.beyond.camera.camera

import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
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
    fun aSteadyStillReplacesThePreviewFrameOfOtherScenes() {
        for (scene in listOf(Scene.TEXT, Scene.BLINDS, Scene.FACE)) {
            val still = still(scene = scene)
            for ((name, preview) in previews(scene)) {
                assertTrue("$scene, $name: ${judged(still, preview)}", still.replaces(preview, preview = true))
            }
        }
        // Grain of 12 levels in the still and 6 in the preview frame: the least detail kept by a steady still.
        val grainy = still(grain = 12.0)
        for ((name, preview) in previews(grain = 6.0)) {
            assertTrue("grainy, $name: ${judged(grainy, preview)}", grainy.replaces(preview, preview = true))
        }
    }

    @Test
    fun aStillBlurredAboutEquallyInEveryDirectionStaysRejected() {
        // The phone moving in a circle or trembling both ways, turning about the lens, or the still out of focus:
        // detail is lost along every direction, so its balance alone doesn't show it.
        val blurs = listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "circle of 6 pixels" to { averaged(it, path(40) { t -> 6 * cos(t) to 6 * sin(t) }) },
            "tremor of 6 pixels both ways" to { averaged(it, path(40) { t -> 6 * sin(t) to 6 * sin(2 * t + 0.7) }) },
            "turned by 2 degrees" to { rolled(it, 2.0) },
            "out of focus by 6 pixels" to { averaged(it, disc(6)) }
        )
        for ((blur, apply) in blurs) {
            val still = still(blur = apply)
            for ((name, preview) in previews()) {
                assertFalse("$blur, $name: ${judged(still, preview)}", still.replaces(preview, preview = true))
            }
        }
    }

    @Test
    fun aSmearOverBlindsStaysRejected() {
        // Stripes over most of the frame keep their look when smeared along their period; the rest shows the smear.
        for (degrees in listOf(0.0, 90.0)) {
            val still = still(smear = 2 * LARGE_SMEAR, degrees = degrees, scene = Scene.BLINDS)
            for ((name, preview) in previews(Scene.BLINDS)) {
                assertFalse("$degrees degrees, $name: ${judged(still, preview)}", still.replaces(preview, preview = true))
            }
        }
    }

    @Test
    fun withDetailInOneDirectionOnlyTheDetailKeptDecides() {
        // Upright stripes alone: nothing runs down the picture to compare the detail across with.
        val smeared = still(smear = 2 * LARGE_SMEAR, degrees = 0.0, scene = Scene.STRIPES)
        val steady = still(scene = Scene.STRIPES)
        val previews = previews(Scene.STRIPES)
        for ((name, preview) in previews) {
            assertFalse("smeared, $name: ${judged(smeared, preview)}", smeared.replaces(preview, preview = true))
        }
        for ((name, preview) in previews) assertTrue("$name: ${judged(smeared, preview)}", smeared.steadiness(preview).isNaN())
        for ((name, preview) in previews) {
            assertTrue("steady, $name: ${judged(steady, preview)}", steady.replaces(preview, preview = true))
        }
    }

    @Test
    fun aBlurredStillOfAFaceStaysRejectedAgainstANoiseReducedPreview() {
        // Little but the outline, eyes and mouth has crisp edges, and noise reduction softens them a little more.
        val blurs = listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "out of focus by 6 pixels" to { averaged(it, disc(6)) },
            "circle of 6 pixels" to { averaged(it, path(40) { t -> 6 * cos(t) to 6 * sin(t) }) },
            "tremor of 6 pixels both ways" to { averaged(it, path(40) { t -> 6 * sin(t) to 6 * sin(2 * t + 0.7) }) },
            "smeared by 30 pixels at 45 degrees" to { smeared(it, STILL_WIDTH, STILL_HEIGHT, 30, 45.0) }
        )
        for ((blur, apply) in blurs) {
            val still = still(scene = Scene.FACE, blur = apply)
            for ((name, preview) in previews(Scene.FACE)) {
                assertFalse("$blur, $name: ${judged(still, preview)}", still.replaces(preview, preview = true))
            }
        }
    }

    @Test
    fun withHeavyGrainABlurredStillStaysRejected() {
        // Very low light: grain of 30 levels in the still, 12 in the preview frame, more than can be taken off.
        val steady = still(scene = Scene.FACE, grain = 30.0)
        val previews = previews(Scene.FACE, grain = 12.0)
        for ((name, preview) in previews) {
            assertTrue("steady, $name: ${judged(steady, preview)}", steady.replaces(preview, preview = true))
        }
        val blurs = listOf<Pair<String, (ByteArray) -> ByteArray>>(
            "out of focus by 6 pixels" to { averaged(it, disc(6)) },
            "smeared by 24 pixels down" to { smeared(it, STILL_WIDTH, STILL_HEIGHT, 24, 90.0) }
        )
        for ((blur, apply) in blurs) {
            val still = still(scene = Scene.FACE, blur = apply, grain = 30.0)
            for ((name, preview) in previews) {
                assertFalse("$blur, $name: ${judged(still, preview)}", still.replaces(preview, preview = true))
            }
        }
    }

    @Test
    fun aWiderStillIsComparedWhereBothShowTheScene() {
        // A 16:9 still: the middle three quarters of the rows of the 4:3 scene the preview frame shows. Compared in its
        // middle with the preview frame's shape, it was a closer view than the preview frame: a steady still failed
        // and a smear of 9 pixels passed at most angles.
        val rows = STILL_HEIGHT * 3 / 4
        val top = (STILL_HEIGHT - rows) / 2
        fun wide(smear: Int, degrees: Double): LumaImage {
            val full = sharpen(render(smear, degrees, 0, 4.0, Scene.PLAIN_DISCS), STILL_WIDTH, STILL_HEIGHT, 0.3f)
            return LumaImage(full.copyOfRange(top * STILL_WIDTH, (top + rows) * STILL_WIDTH), STILL_WIDTH, rows)
        }
        val previews = previewImages(Scene.PLAIN_DISCS)
        val steady = wide(0, 0.0)
        for ((name, image) in previews) {
            val (still, bar) = Sharpness.compared(steady, image)
            assertTrue("steady, $name: ${judged(still, bar)}", still.replaces(bar, preview = true))
        }
        for (degrees in 0 until 180 step 15) {
            val smeared = wide(SMEAR_9, degrees.toDouble())
            for ((name, image) in previews) {
                val (still, bar) = Sharpness.compared(smeared, image)
                assertFalse("$degrees degrees, $name: ${judged(still, bar)}", still.replaces(bar, preview = true))
            }
        }
    }

    @Test
    fun steadinessIsOneForTheSamePictureAndForAFlatOne() {
        val picture = still(0, 0.0)
        assertEquals(1f, picture.steadiness(picture), 1e-6f)
        val wall = Sharpness.measure(ByteArray(W * H) { 120.toByte() }, W, H)
        assertEquals(1f, wall.steadiness(picture), 0f)
    }

    private fun judged(still: Sharpness, preview: Sharpness): String =
        "steadiness ${still.steadiness(preview)}, detail kept ${still.detailKept(preview)}"

    /**
     * The still at the size it's compared at, smeared by [smear] pixels (at full size) at [degrees], or blurred by
     * [blur], with grain of [grain] levels.
     */
    private fun still(
        smear: Int = 0,
        degrees: Double = 0.0,
        personMoved: Int = 0,
        scene: Scene = Scene.DISCS,
        blur: ((ByteArray) -> ByteArray)? = null,
        grain: Double = 4.0
    ): Sharpness {
        val pixels = sharpen(render(smear, degrees, personMoved, grain, scene, blur), STILL_WIDTH, STILL_HEIGHT, 0.3f)
        return Sharpness.measure(LumaImage(pixels, STILL_WIDTH, STILL_HEIGHT).fitted(W, H))
    }

    /** The preview frame the way phones process it, with grain of [grain] levels, at the size it's compared at. */
    private fun previews(scene: Scene = Scene.DISCS, grain: Double = 2.0): List<Pair<String, Sharpness>> =
        previewImages(scene, grain).map { (name, image) -> name to Sharpness.measure(image) }

    /** The pictures [previews] measures. */
    private fun previewImages(scene: Scene = Scene.DISCS, grain: Double = 2.0): List<Pair<String, LumaImage>> {
        val small = LumaImage(render(0, 0.0, 0, 0.0, scene), STILL_WIDTH, STILL_HEIGHT).fitted(PREVIEW_WIDTH, PREVIEW_HEIGHT)
        val grainy = addNoise(small.pixels, grain, 3)
        return listOf(
            "untouched" to grainy,
            "noise reduced" to denoise(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT),
            "sharpened 1" to sharpen(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT, 1f),
            "sharpened 2" to sharpen(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT, 2f),
            "sharpened and noise reduced" to sharpen(denoise(grainy, PREVIEW_WIDTH, PREVIEW_HEIGHT), PREVIEW_WIDTH, PREVIEW_HEIGHT, 0.8f)
        ).map { (name, pixels) -> name to LumaImage(pixels, PREVIEW_WIDTH, PREVIEW_HEIGHT).fitted(W, H) }
    }

    private enum class Scene {
        /** Discs of every size, fine lines and a person. */
        DISCS,
        /** Lines of small dark blocks on white, like print. */
        TEXT,
        /** Discs alone, with upright blinds over the left 60% of the frame. */
        BLINDS,
        /** Upright stripes only: detail across, none down. */
        STRIPES,
        /** A smoothly shaded face with hair, eyes and mouth on a plain background: few crisp edges. */
        FACE,
        /** Discs alone. */
        PLAIN_DISCS
    }

    /**
     * A scene with edges at every angle (discs of every size), fine lines, and a smoothly shaded person with striped
     * clothes, moved by [personMoved] pixels, or another [scene]; smeared by [smear] pixels at [degrees] and blurred
     * by [blur]; with grain of [grain] levels.
     */
    private fun render(
        smear: Int,
        degrees: Double,
        personMoved: Int,
        grain: Double,
        scene: Scene = Scene.DISCS,
        blur: ((ByteArray) -> ByteArray)? = null
    ): ByteArray {
        val w = STILL_WIDTH
        val h = STILL_HEIGHT
        val image = when (scene) {
            Scene.DISCS -> discs(personMoved)
            Scene.BLINDS -> discs(personMoved, linesAndPerson = false).also { stripes(it, w * 6 / 10) }
            Scene.STRIPES -> IntArray(w * h).also { stripes(it, w) }
            Scene.FACE -> face()
            Scene.PLAIN_DISCS -> discs(personMoved, linesAndPerson = false)
            Scene.TEXT -> IntArray(w * h) { i ->
                val x = i % w
                val y = i / w
                val line = y / 30
                val ink = y % 30 in 8..20 && (x / 9 + line * 7) % 5 != 0 && x % 9 in 1..6 && (x * 7 + y * 3 + line) % 11 > 2
                if (ink) 40 else 220
            }
        }
        val sharp = ByteArray(w * h) { image[it].coerceIn(0, 255).toByte() }
        val moved = smeared(sharp, w, h, smear, degrees)
        return addNoise(blur?.invoke(moved) ?: moved, grain, 5)
    }

    /** Upright stripes 7 pixels wide over the left [width] pixels. */
    private fun stripes(image: IntArray, width: Int) {
        for (y in 0 until STILL_HEIGHT) for (x in 0 until width) image[y * STILL_WIDTH + x] = if (x / 7 % 2 == 0) 70 else 180
    }

    private fun discs(personMoved: Int, linesAndPerson: Boolean = true): IntArray {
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
        if (!linesAndPerson) return image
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
        return image
    }

    private fun face(): IntArray {
        val w = STILL_WIDTH
        val h = STILL_HEIGHT
        val image = IntArray(w * h) { i -> 90 + (i / w) * 20 / h }
        val cx = w / 2.0
        val cy = h / 2.0
        val rx = h * 0.3
        val ry = h * 0.4
        for (y in 0 until h) for (x in 0 until w) {
            val d = ((x - cx) / rx).pow(2) + ((y - cy) / ry).pow(2)
            if (d < 1) image[y * w + x] = if (y < cy - ry * 0.6) 50 else (170 + 30 * (x - cx) / rx - 20 * d).roundToInt()
        }
        for (side in listOf(-1, 1)) {
            val ex = cx + side * rx * 0.4
            val ey = cy - ry * 0.15
            for (y in 0 until h) for (x in 0 until w) {
                if (hypot(x - ex, (y - ey) * 1.6) < rx * 0.15) image[y * w + x] = if (hypot(x - ex, y - ey) < rx * 0.06) 30 else 230
            }
        }
        for (y in 0 until h) for (x in 0 until w) if (abs(y - (cy + ry * 0.45)) < 6 && abs(x - cx) < rx * 0.35) image[y * w + x] = 110
        return image
    }

    /** Averages the pixels at [offsets] from each pixel: the camera moving along them, or out of focus. */
    private fun averaged(pixels: ByteArray, offsets: List<Pair<Int, Int>>): ByteArray {
        val w = STILL_WIDTH
        val h = STILL_HEIGHT
        return ByteArray(w * h) { i ->
            val x = i % w
            val y = i / w
            var sum = 0
            for ((dx, dy) in offsets) sum += pixels[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)].toInt() and 255
            ((sum + offsets.size / 2) / offsets.size).toByte()
        }
    }

    /** [steps] points along a closed path, [at] an angle from 0 to 2 pi. */
    private fun path(steps: Int, at: (Double) -> Pair<Double, Double>): List<Pair<Int, Int>> = (0 until steps).map {
        val (x, y) = at(2 * PI * it / steps)
        x.roundToInt() to y.roundToInt()
    }

    /** Every offset within [radius]: a lens out of focus. */
    private fun disc(radius: Int): List<Pair<Int, Int>> =
        (-radius..radius).flatMap { dy -> (-radius..radius).map { dx -> dx to dy } }
            .filter { (dx, dy) -> dx * dx + dy * dy <= radius * radius }

    /** The camera turning about the lens by [degrees] during the exposure. */
    private fun rolled(pixels: ByteArray, degrees: Double): ByteArray {
        val w = STILL_WIDTH
        val h = STILL_HEIGHT
        val steps = 15
        val turns = (0 until steps).map { Math.toRadians(degrees * (it / (steps - 1.0) - 0.5)) }.map { cos(it) to sin(it) }
        return ByteArray(w * h) { i ->
            val dx = i % w - w / 2.0
            val dy = i / w - h / 2.0
            var sum = 0
            for ((c, s) in turns) {
                val x = (w / 2.0 + dx * c - dy * s).roundToInt().coerceIn(0, w - 1)
                val y = (h / 2.0 + dx * s + dy * c).roundToInt().coerceIn(0, h - 1)
                sum += pixels[y * w + x].toInt() and 255
            }
            ((sum + steps / 2) / steps).toByte()
        }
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

        // The smear in a still of another shape: about 9 pixels on a 12 MP still.
        const val SMEAR_9 = 9
    }
}
