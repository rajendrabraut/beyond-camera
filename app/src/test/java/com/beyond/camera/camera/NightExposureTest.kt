package com.beyond.camera.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NightExposureTest {
    private val iso = 50..3200
    private val shutter = 100_000L..1_000_000_000L

    private fun plan(meteredIso: Int, meteredMs: Int, stabilized: Boolean, iso: IntRange = this.iso) =
        NightExposure.plan(meteredIso, meteredMs * 1_000_000L, iso, shutter, stabilized)

    @Test
    fun longerExposureLowersIsoAndKeepsBrightness() {
        val p = plan(1600, 33, stabilized = true)!!
        assertEquals(100_000_000L, p.exposureNs)
        assertEquals(528, p.iso)
        assertEquals(4, p.frames)
    }

    @Test
    fun neverExposesLongerThanHandsCanHold() {
        for (metered in listOf(400, 1600, 3200)) for (ms in listOf(20, 33, 66)) {
            plan(metered, ms, stabilized = false)?.let { assertTrue(it.exposureNs <= 50_000_000L) }
            plan(metered, ms, stabilized = true)?.let { assertTrue(it.exposureNs <= 100_000_000L) }
        }
    }

    @Test
    fun gathersMoreLightWhenAutoExposureHasRunOut() {
        val p = plan(3200, 33, stabilized = true)!!
        assertEquals(2.0, p.iso.toDouble() * p.exposureNs / (3200.0 * 33_000_000), 0.01)
        assertEquals(6, p.frames)
    }

    @Test
    fun staysAutomaticWhenAPlanWouldBeDarkerOrIsNotNeeded() {
        assertNull(plan(3200, 66, stabilized = false)) // 1/20 s can't reach what auto already gathers
        assertNull(plan(50, 10, stabilized = true)) // bright scene
        assertNull(plan(0, 0, stabilized = true)) // nothing metered yet
        assertNull(NightExposure.plan(1600, 33_000_000L, iso, 100_000L..30_000_000L, true)) // short-shutter sensor
    }

    @Test
    fun plannedExposureStaysInsideTheSensorRange() {
        for (metered in 50..6400 step 150) for (ms in listOf(5, 33, 66, 140)) for (ois in listOf(true, false)) {
            val p = plan(metered, ms, ois) ?: continue
            assertTrue(p.iso in iso)
            assertTrue(p.exposureNs in shutter)
        }
    }

    @Test
    fun dimLightAvoidsVerySlowFrameRates() {
        assertEquals(15..30, NightExposure.dimFrameRate(listOf(7..30, 15..15, 15..30, 30..30, 24..24)))
        assertEquals(10..30, NightExposure.dimFrameRate(listOf(7..30, 10..30, 30..30)))
        assertNull(NightExposure.dimFrameRate(listOf(30..30, 24..30)))
        assertNotNull(NightExposure.dimFrameRate(listOf(7..30, 30..30)))
    }
}
