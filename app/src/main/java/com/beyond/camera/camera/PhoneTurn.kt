package com.beyond.camera.camera

import android.view.OrientationEventListener
import android.view.Surface

/** The screen stays in portrait, so the camera has to be told how the phone is held for pictures to come out upright. */
internal object PhoneTurn {
    /** Rotation for a phone turned [degrees] clockwise. Keeps [current] near the diagonals and when lying flat. */
    fun rotation(degrees: Int, current: Int): Int = when (degrees) {
        OrientationEventListener.ORIENTATION_UNKNOWN -> current
        in 0..35, in 325..359 -> Surface.ROTATION_0
        in 55..125 -> Surface.ROTATION_270
        in 145..215 -> Surface.ROTATION_180
        in 235..305 -> Surface.ROTATION_90
        else -> current
    }
}
