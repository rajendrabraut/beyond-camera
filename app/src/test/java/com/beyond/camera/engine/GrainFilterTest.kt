package com.beyond.camera.engine

import java.util.Random
import kotlin.math.abs
import kotlin.math.sqrt
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GrainFilterTest {
    @Test
    fun measuresNoiseSeparatelyForDarkAndBrightAreas() {
        val noise = model(photo { x -> if (x < W / 2) 60 to 10.0 else 190 to 3.0 })
        assertEquals(10f, noise.at(60), 1.5f)
        assertEquals(3f, noise.at(190), 1f)
    }

    @Test
    fun removesGrainFromFlatAreasAcrossTheWholePhoto() {
        val noisy = photo { 60 to 10.0 }
        val clean = filter(noisy, 1f)
        // Every band, so the seams between processed strips are covered too.
        for (y in 0 until H step 16) {
            assertTrue("row $y", spread(clean, 0, y, W, 16) < 0.35 * spread(noisy, 0, y, W, 16))
        }
    }

    @Test
    fun keepsAnEdgeSharp() {
        val clean = filter(photo { x -> if (x < W / 2) 60 to 8.0 else 160 to 8.0 }, 1f)
        val left = (0 until H).map { luma(clean[it * W + W / 2 - 1]) }.average()
        val right = (0 until H).map { luma(clean[it * W + W / 2]) }.average()
        assertTrue("edge kept ${right - left} of 100", right - left > 90)
    }

    @Test
    fun leavesCleanPhotosUntouched() {
        val day = photo { x -> (40 + x / 2) to 0.0 }
        assertArrayEquals(day, filter(day, 1f))
    }

    private fun photo(at: (Int) -> Pair<Int, Double>): IntArray {
        val random = Random(7)
        return IntArray(W * H) { i ->
            val (level, sigma) = at(i % W)
            val v = Math.round(level + random.nextGaussian() * sigma).toInt().coerceIn(0, 255)
            (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
    }

    private fun reader(px: IntArray) = RowReader { y, n, into -> System.arraycopy(px, y * W, into, 0, n * W) }

    private fun model(px: IntArray) = NoiseModel.measure(W, H, reader(px))

    private fun filter(source: IntArray, strength: Float): IntArray {
        val px = source.copyOf()
        GrainFilter.apply(W, H, model(px), strength, reader(px)) { y, n, from ->
            System.arraycopy(from, 0, px, y * W, n * W)
        }
        return px
    }

    private fun spread(px: IntArray, x0: Int, y0: Int, w: Int, h: Int): Double {
        val v = ArrayList<Int>()
        for (y in y0 until minOf(H, y0 + h)) for (x in x0 until x0 + w) v.add(luma(px[y * W + x]))
        val mean = v.average()
        return sqrt(v.sumOf { abs(it - mean) * abs(it - mean) } / v.size)
    }

    private companion object {
        const val W = 320
        const val H = 210 // not a multiple of the 64-row strips
    }
}
