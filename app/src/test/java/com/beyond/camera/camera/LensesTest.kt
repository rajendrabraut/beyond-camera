package com.beyond.camera.camera

import com.beyond.camera.camera.Lenses.Lens
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LensesTest {
    private val main = Lens(1f, 12_000_000, true)

    @Test
    fun picksTheWidestSeparateLens() {
        val lenses = listOf(main, Lens(0.7f, 8_000_000, true), Lens(0.5f, 5_000_000, true), Lens(3f, 8_000_000, true))
        assertEquals(2, Lenses.widest(lenses, 1f))
    }

    @Test
    fun nothingToSwitchToWhenZoomAlreadyReachesIt() {
        assertNull(Lenses.widest(listOf(main, Lens(0.5f, 8_000_000, true)), 0.5f))
        assertNull(Lenses.widest(listOf(main), 1f))
    }

    @Test
    fun ignoresHelperCameras() {
        val depth = Lens(0.6f, 300_000, true)
        val mono = Lens(0.6f, 12_000_000, false)
        assertNull(Lenses.widest(listOf(main, depth, mono, Lens(0.92f, 2_000_000, true)), 1f))
    }
}
