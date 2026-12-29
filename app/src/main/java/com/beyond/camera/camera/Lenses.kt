package com.beyond.camera.camera

/** Finds a wide lens that the phone offers as a camera of its own, out of reach of the main camera's zoom. */
internal object Lenses {
    /** @param zoom field of view relative to the main camera: 0.5 sees twice as wide */
    class Lens(val zoom: Float, val pixels: Int, val colour: Boolean)

    private const val MIN_PIXELS = 1_900_000 // leaves out depth and helper cameras

    /** Index of the widest usable lens, or null when the main camera ([minZoom]) already sees as wide. */
    fun widest(lenses: List<Lens>, minZoom: Float): Int? =
        lenses.indices.filter {
            val lens = lenses[it]
            lens.colour && lens.pixels >= MIN_PIXELS && lens.zoom > 0.2f && lens.zoom < 0.85f && lens.zoom < minZoom * 0.95f
        }.minByOrNull { lenses[it].zoom }
}
