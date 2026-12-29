package com.beyond.camera.camera

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Test

class PhoneTurnTest {
    @Test
    fun followsEveryWayOfHoldingThePhone() {
        val held = listOf(0, 90, 180, 270, 359).map { PhoneTurn.rotation(it, Surface.ROTATION_0) }
        assertEquals(
            listOf(Surface.ROTATION_0, Surface.ROTATION_270, Surface.ROTATION_180, Surface.ROTATION_90, Surface.ROTATION_0), held
        )
    }

    @Test
    fun staysPutWhenFlatOrDiagonal() {
        for (degrees in listOf(-1, 45, 135, 225, 315)) {
            assertEquals(Surface.ROTATION_90, PhoneTurn.rotation(degrees, Surface.ROTATION_90))
        }
    }
}
