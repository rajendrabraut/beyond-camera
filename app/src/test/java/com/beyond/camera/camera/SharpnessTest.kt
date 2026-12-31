package com.beyond.camera.camera

import java.util.Random
import kotlin.math.pow
import kotlin.math.roundToInt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharpnessTest {
    @Test
    fun aBlurredCopyKeepsLessThanTheBar() {
        val sharp = Sharpness.measure(pattern(), WIDTH, HEIGHT)
        for (radius in 1..3) {
            val blurred = Sharpness.measure(boxBlur(pattern(), radius), WIDTH, HEIGHT)
            assertTrue("radius $radius", blurred.detailKept(sharp) < Sharpness.KEEP)
            assertFalse(blurred.keepsDetailOf(sharp))
            assertTrue(sharp.keepsDetailOf(blurred))
        }
        // More blur, less detail.
        val one = Sharpness.measure(boxBlur(pattern(), 1), WIDTH, HEIGHT).detailKept(sharp)
        val three = Sharpness.measure(boxBlur(pattern(), 3), WIDTH, HEIGHT).detailKept(sharp)
        assertTrue(three < one)
    }

    @Test
    fun equalPicturesKeepAllDetail() {
        val a = Sharpness.measure(pattern(), WIDTH, HEIGHT)
        val b = Sharpness.measure(pattern(), WIDTH, HEIGHT)
        assertEquals(1f, a.detailKept(b), 1e-6f)
        assertTrue(a.keepsDetailOf(b))
    }

    @Test
    fun grainDoesNotCountAsDetail() {
        val noisySharp = Sharpness.measure(addNoise(pattern(), 6.0), WIDTH, HEIGHT)
        val cleanBlurred = Sharpness.measure(boxBlur(pattern(), 1), WIDTH, HEIGHT)
        val cleanSharp = Sharpness.measure(pattern(), WIDTH, HEIGHT)
        // A clean but soft version doesn't pass for the noisy sharp one...
        assertFalse(cleanBlurred.keepsDetailOf(noisySharp))
        // ...while denoising alone (clean and sharp) does,
        assertTrue(cleanSharp.keepsDetailOf(noisySharp))
        // and grain doesn't make the sharp one fail against the soft one.
        assertTrue(noisySharp.keepsDetailOf(cleanBlurred))
    }

    @Test
    fun brightnessAndToneChangesAreNotBlur() {
        val sharp = Sharpness.measure(pattern(), WIDTH, HEIGHT)
        val flatter = pattern().map { 50 + 0.6 * it }
        val lifted = pattern().map { 255 * (it / 255.0).pow(0.7) }
        assertTrue(Sharpness.measure(flatter, WIDTH, HEIGHT).keepsDetailOf(sharp))
        assertTrue(Sharpness.measure(lifted, WIDTH, HEIGHT).keepsDetailOf(sharp))
        // A blurred and brightened version is still caught.
        val liftedBlur = boxBlur(pattern(), 2).map { 255 * (it / 255.0).pow(0.7) }
        assertFalse(Sharpness.measure(liftedBlur, WIDTH, HEIGHT).keepsDetailOf(sharp))
    }

    @Test
    fun aFlatPictureHasNothingToJudge() {
        val wall = Sharpness.measure(addNoise(ByteArray(WIDTH * HEIGHT) { 120.toByte() }, 3.0), WIDTH, HEIGHT)
        val other = Sharpness.measure(ByteArray(WIDTH * HEIGHT) { 120.toByte() }, WIDTH, HEIGHT)
        assertEquals(1f, other.detailKept(wall), 0f)
    }

    @Test
    fun aPictureScaledDownTheSameWayKeepsItsDetail() {
        // The same scene at twice the size, scaled to the small one: as sharp, not softer.
        val small = LumaImage(pattern(), WIDTH, HEIGHT)
        val doubled = ByteArray(WIDTH * HEIGHT * 4) { i -> small.pixels[i / (2 * WIDTH) / 2 * WIDTH + i % (2 * WIDTH) / 2] }
        val large = LumaImage(doubled, 2 * WIDTH, 2 * HEIGHT)
        val (w, h) = Sharpness.compareSize(WIDTH, HEIGHT)
        val bar = Sharpness.measure(small.fitted(w, h))
        assertTrue(Sharpness.measure(large.fitted(w, h)).keepsDetailOf(bar))
        val smeared = LumaImage(boxBlur(large.pixels, 4, 2 * WIDTH, 2 * HEIGHT), 2 * WIDTH, 2 * HEIGHT)
        assertFalse(Sharpness.measure(smeared.fitted(w, h)).keepsDetailOf(bar))
    }

    @Test
    fun picturesOfAFewPixelsCanBeMeasured() {
        // Two pixels a side is the least a picture can have; differences two pixels apart wrap back inside it.
        for ((w, h) in listOf(2 to 2, 3 to 3, 4 to 3, 3 to 4, 4 to 4, 5 to 5, 100 to 3, 3 to 100)) {
            val tiny = Sharpness.measure(ByteArray(w * h) { (it * 37).toByte() }, w, h)
            assertEquals("$w x $h", 1f, tiny.detailKept(tiny), 0f)
            assertTrue("$w x $h", tiny.replaces(tiny, preview = true))
            assertTrue("$w x $h", tiny.replaces(tiny, preview = false))
        }
    }

    @Test
    fun picturesOfAnotherShapeShareTheMiddleOfTheSensor() {
        // A 16:9 still shows the whole width of a 4:3 frame and the middle three quarters of its height.
        val frame = LumaImage(ByteArray(800 * 600), 800, 600)
        val wide = LumaImage(ByteArray(1600 * 900), 1600, 900)
        assertEquals(800 to 450, frame.sharedSize(wide))
        assertEquals(1600 to 900, wide.sharedSize(frame))
        assertEquals(800 to 600, frame.sharedSize(LumaImage(ByteArray(400 * 300), 400, 300)))
        // A square one shows the whole height and the middle three quarters of the width; upright, the same turned.
        assertEquals(600 to 600, frame.sharedSize(LumaImage(ByteArray(900 * 900), 900, 900)))
        assertEquals(600 to 600, frame.rotated(90).sharedSize(LumaImage(ByteArray(900 * 900), 900, 900)))
        assertEquals(450 to 800, frame.rotated(90).sharedSize(wide.rotated(90)))
    }

    @Test
    fun comparesAtThreeQuartersAtMost1440() {
        assertEquals(1440 to 1080, Sharpness.compareSize(1920, 1440))
        assertEquals(960 to 720, Sharpness.compareSize(1280, 960))
        assertEquals(1440 to 1080, Sharpness.compareSize(4000, 3000))
        assertEquals(810 to 1440, Sharpness.compareSize(2250, 4000))
    }

    @Test
    fun scalingDownAveragesTheCoveredPixels() {
        val image = LumaImage(byteArrayOf(0, 100, 10, 30, 50, 50, 20, 40), 4, 2)
        assertArrayEquals(byteArrayOf(50, 25), image.fitted(2, 1).pixels)
        // A wider picture loses its sides to match the shape.
        val wide = LumaImage(byteArrayOf(9, 1, 2, 9, 9, 3, 4, 9), 4, 2)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), wide.fitted(2, 2).pixels)
        assertEquals(2 to 2, wide.fitSize(4, 4))
    }

    @Test
    fun turnsLikeAndroid() {
        // 3 x 2:  a b c / d e f. Turned clockwise: d a / e b / f c.
        val image = LumaImage(byteArrayOf(1, 2, 3, 4, 5, 6), 3, 2)
        val turned = image.rotated(90)
        assertEquals(2, turned.width)
        assertEquals(3, turned.height)
        assertArrayEquals(byteArrayOf(4, 1, 5, 2, 6, 3), turned.pixels)
        assertArrayEquals(byteArrayOf(6, 5, 4, 3, 2, 1), image.rotated(180).pixels)
        assertArrayEquals(byteArrayOf(3, 6, 2, 5, 1, 4), image.rotated(270).pixels)
        assertArrayEquals(image.pixels, turned.rotated(270).pixels)
    }

    /** Blocks of random grey with some fine lines: detail at several sizes, like lettering and leaves. */
    private fun pattern(): ByteArray {
        val random = Random(7)
        val blocks = IntArray((WIDTH / 8 + 1) * (HEIGHT / 8 + 1)) { 30 + random.nextInt(190) }
        return ByteArray(WIDTH * HEIGHT) { i ->
            val x = i % WIDTH
            val y = i / WIDTH
            val line = (x / 40 + y / 40) % 3 == 0 && x % 5 == 0
            (if (line) 20 else blocks[(y / 8) * (WIDTH / 8 + 1) + x / 8]).toByte()
        }
    }

    private fun boxBlur(pixels: ByteArray, radius: Int, width: Int = WIDTH, height: Int = HEIGHT): ByteArray {
        val across = IntArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            var sum = 0
            for (k in -radius..radius) sum += pixels[y * width + (x + k).coerceIn(0, width - 1)].toInt() and 255
            across[y * width + x] = sum
        }
        val window = (2 * radius + 1) * (2 * radius + 1)
        return ByteArray(width * height) { i ->
            val x = i % width
            val y = i / width
            var sum = 0
            for (k in -radius..radius) sum += across[(y + k).coerceIn(0, height - 1) * width + x]
            ((sum + window / 2) / window).toByte()
        }
    }

    private fun addNoise(pixels: ByteArray, sigma: Double): ByteArray {
        val random = Random(11)
        return ByteArray(pixels.size) { i ->
            ((pixels[i].toInt() and 255) + random.nextGaussian() * sigma).roundToInt().coerceIn(0, 255).toByte()
        }
    }

    private fun ByteArray.map(f: (Int) -> Double): ByteArray =
        ByteArray(size) { i -> f(this[i].toInt() and 255).roundToInt().coerceIn(0, 255).toByte() }

    private companion object {
        const val WIDTH = 480
        const val HEIGHT = 360
    }
}
