package com.beyond.camera.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BracketPlanTest {
    private val iso = 50..3200
    private val shutter = 10_000L..500_000_000L

    @Test
    fun darkerFrameKeepsIsoAndShortensTheShutter() {
        val plan = BracketPlan.plan(100, 10_000_000L, -2f, iso, shutter, false)
        assertNotNull(plan)
        plan!!
        assertEquals(100, plan.iso)
        assertEquals(2_500_000L, plan.exposureNs)
    }

    @Test
    fun brighterFrameStopsAtSteadyHandsThenRaisesIso() {
        val plan = BracketPlan.plan(400, 33_000_000L, 2f, iso, shutter, false)!!
        // 1/30 s, then 4 x 400 x 33 ms / 33.33 ms = ISO 1584.
        assertEquals(33_333_333L, plan.exposureNs)
        assertEquals(1584, plan.iso)
        assertEquals(4.0, plan.light / (400.0 * 33_000_000L), 0.02)
    }

    @Test
    fun stabilizedLensAllowsLongerExposure() {
        val plan = BracketPlan.plan(400, 33_000_000L, 2f, iso, shutter, true)!!
        assertEquals(66_666_666L, plan.exposureNs)
        assertEquals(792, plan.iso)
    }

    @Test
    fun noRoomMeansNoPlan() {
        // Already at the highest ISO and the steady-hands shutter: can't get brighter.
        assertNull(BracketPlan.plan(3200, 33_333_333L, 2f, iso, shutter, false))
        // Already at the shortest shutter and lowest ISO: can't get darker.
        assertNull(BracketPlan.plan(50, 10_000L, -2f, iso, shutter, false))
        assertNull(BracketPlan.plan(0, 10_000_000L, -2f, iso, shutter, false))
    }

    @Test
    fun stepsFollowTheScene() {
        assertEquals(listOf(-2f), BracketPlan.steps(clipped = 0.02f, shadows = 0.01f))
        assertEquals(listOf(-3f, 2f), BracketPlan.steps(clipped = 0.1f, shadows = 0.3f))
        assertEquals(listOf(1.5f), BracketPlan.steps(clipped = 0f, shadows = 0.1f))
        assertEquals(listOf(-2f, 2f), BracketPlan.steps(clipped = 0f, shadows = 0f))
    }

    @Test
    fun staleFramesAreRecognised() {
        assertTrue(BracketPlan.shifted(1000.0, 250.0, -2f))
        assertFalse(BracketPlan.shifted(1000.0, 900.0, -2f))
        assertFalse(BracketPlan.shifted(1000.0, 4000.0, -2f))
        assertTrue(BracketPlan.shifted(0.0, 900.0, -2f))
    }
}
