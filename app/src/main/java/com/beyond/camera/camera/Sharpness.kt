package com.beyond.camera.camera

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Brightness values (0..255, one byte per pixel, row by row) of a picture or a scaled-down copy of it. */
internal class LumaImage(val pixels: ByteArray, val width: Int, val height: Int) {
    init {
        require(width > 0 && height > 0 && pixels.size >= width * height)
    }

    val landscape: Boolean get() = width >= height

    /** Turned clockwise by [degrees] (0, 90, 180 or 270), like Android's Matrix.postRotate. */
    fun rotated(degrees: Int): LumaImage {
        val turn = Math.floorMod(degrees, 360)
        if (turn == 0) return this
        val w = width
        val h = height
        val out = ByteArray(w * h)
        when (turn) {
            90 -> for (y in 0 until h) for (x in 0 until w) out[x * h + (h - 1 - y)] = pixels[y * w + x]
            180 -> for (y in 0 until h) for (x in 0 until w) out[(h - 1 - y) * w + (w - 1 - x)] = pixels[y * w + x]
            270 -> for (y in 0 until h) for (x in 0 until w) out[(w - 1 - x) * h + y] = pixels[y * w + x]
            else -> throw IllegalArgumentException("Rotation must be a multiple of 90 degrees.")
        }
        return if (turn == 180) LumaImage(out, w, h) else LumaImage(out, h, w)
    }

    /** The largest size with the shape of [width] x [height] that fits in this picture without enlarging it. */
    fun fitSize(width: Int, height: Int): Pair<Int, Int> {
        val (cropW, cropH) = cropSize(width, height)
        return if (cropW >= width && cropH >= height) {
            width to height
        } else {
            val scale = min(cropW.toDouble() / width, cropH.toDouble() / height)
            max(1, floor(width * scale).toInt()) to max(1, floor(height * scale).toInt())
        }
    }

    /**
     * The middle of the picture with the shape of [width] x [height], scaled down to that size by averaging the pixels
     * each new pixel covers (no sharpening, no skipped pixels), so two pictures scaled this way can be compared fairly.
     */
    fun fitted(width: Int, height: Int): LumaImage {
        val (cropW, cropH) = cropSize(width, height)
        require(width in 1..cropW && height in 1..cropH) { "Only scales down." }
        val left = (this.width - cropW) / 2
        val top = (this.height - cropH) / 2
        if (width == this.width && height == this.height) return this
        val out = ByteArray(width * height)
        val sx = cropW.toDouble() / width
        val sy = cropH.toDouble() / height
        val area = (sx * sy).toFloat()
        val row = FloatArray(cropW)
        for (y in 0 until height) {
            row.fill(0f)
            val y0 = y * sy
            val y1 = min(cropH.toDouble(), (y + 1) * sy)
            var source = floor(y0).toInt()
            while (source < y1) {
                val weight = (min(y1, source + 1.0) - max(y0, source.toDouble())).toFloat()
                val offset = (top + source) * this.width + left
                for (x in 0 until cropW) row[x] += weight * (pixels[offset + x].toInt() and 255)
                source++
            }
            for (x in 0 until width) {
                val x0 = x * sx
                val x1 = min(cropW.toDouble(), (x + 1) * sx)
                var sum = 0f
                var column = floor(x0).toInt()
                while (column < x1) {
                    sum += (min(x1, column + 1.0) - max(x0, column.toDouble())).toFloat() * row[column]
                    column++
                }
                out[y * width + x] = (sum / area).roundToInt().coerceIn(0, 255).toByte()
            }
        }
        return LumaImage(out, width, height)
    }

    private fun cropSize(width: Int, height: Int): Pair<Int, Int> =
        if (this.width.toLong() * height > this.height.toLong() * width) {
            (this.height.toLong() * width / height).toInt().coerceAtLeast(1) to this.height
        } else {
            this.width to (this.width.toLong() * height / width).toInt().coerceAtLeast(1)
        }
}

/**
 * How much fine detail a picture shows, cell by cell over a grid of the whole picture, for checking that a finished
 * photo keeps the detail of the photo it replaces. Both must be measured at the same size (see [LumaImage.fitted]).
 *
 * A cell's detail is its gradient energy (squared differences between neighbouring pixels) divided by its contrast
 * (variance). A smeared or soft edge spreads the same step over more pixels: its gradient energy falls in proportion
 * to its width while the cell's contrast stays, so the ratio falls with blur. A brighter, darker or tone-mapped
 * version (HDR, Night) changes energy and contrast together, so the ratio stays. Sensor noise adds energy everywhere;
 * its share, estimated from the picture's typical (median) pixel difference, is taken off first, so a grainy photo
 * doesn't count as sharper than a clean one. Flat cells (sky, walls), and cells with blown-out or black pixels, say
 * nothing about sharpness and are left out.
 */
internal class Sharpness private constructor(
    private val width: Int,
    private val height: Int,
    /** Gradient energy above the noise, per pixel, per cell. */
    private val energy: FloatArray,
    /** Variance above the noise, per cell. */
    private val contrast: FloatArray,
    /** Cells with blown-out or black pixels. */
    private val clipped: BooleanArray,
    /**
     * Gradient energy above the noise, per pixel, per cell, along each of [DIRECTIONS] directions, in pairs at right
     * angles: across (to the right) and down, down-right and up-right.
     */
    private val directed: Array<FloatArray>
) {
    /**
     * Share of [reference]'s detail this picture keeps: 1 when equal, below 1 when softer, above 1 when sharper.
     * Cells where this picture is sharper count at most double, so a few of them can't hide a smear elsewhere.
     * Returns 1 when too few cells show texture in both to judge (a plain wall, or a frame that is mostly blown out).
     */
    fun detailKept(reference: Sharpness): Float {
        require(width == reference.width && height == reference.height) { "Compare pictures of the same size." }
        var kept = 0.0
        var total = 0.0
        var cells = 0
        for (i in energy.indices) {
            if (clipped[i] || reference.clipped[i]) continue
            if (reference.contrast[i] < MIN_CONTRAST || contrast[i] < MIN_CONTRAST / 4) continue
            val wanted = reference.energy[i] / reference.contrast[i]
            if (wanted <= 0f) continue
            kept += min(energy[i] / contrast[i], 2 * wanted)
            total += wanted
            cells++
        }
        return if (cells < MIN_CELLS) 1f else (kept / total).toFloat()
    }

    /** True when this picture is at most a little softer than [reference] (see [KEEP]). */
    fun keepsDetailOf(reference: Sharpness): Boolean = detailKept(reference) >= KEEP

    /**
     * How evenly this picture keeps [reference]'s detail in directions at right angles: of across and down, and of the
     * two diagonals, the smaller share kept over the larger, whichever pair is less even. 1 when both directions of
     * each pair keep the same share, below 1 when the camera moved: a smear wipes out the detail along the movement
     * and leaves the detail across it.
     *
     * Unlike [detailKept] this doesn't depend on how crisp either picture was made. A phone's preview stream (where
     * the instant photo comes from) is edge-enhanced and noise-reduced at its own strength, which makes a steady
     * full-resolution still keep anything from about half to more than all of its detail; both act the same way in
     * every direction, so the balance stays near 1. Returns 1 when too few cells show texture in both to judge.
     */
    fun steadiness(reference: Sharpness): Float {
        require(width == reference.width && height == reference.height) { "Compare pictures of the same size." }
        val kept = DoubleArray(DIRECTIONS)
        val total = DoubleArray(DIRECTIONS)
        var cells = 0
        for (i in contrast.indices) {
            if (clipped[i] || reference.clipped[i]) continue
            if (reference.contrast[i] < MIN_CONTRAST || contrast[i] < MIN_CONTRAST / 4) continue
            cells++
            for (d in 0 until DIRECTIONS) {
                val wanted = reference.directed[d][i] / reference.contrast[i]
                if (wanted <= 0f) continue
                kept[d] += min(directed[d][i] / contrast[i], 2 * wanted)
                total[d] += wanted
            }
        }
        if (cells < MIN_CELLS || total.any { it <= 0.0 }) return 1f
        // Each direction against the one at right angles to it: across against down, and diagonal against diagonal.
        // JPEG compression keeps less of the diagonal detail than of the rest, but the same in both diagonals.
        var balance = 1.0
        for (d in 0 until DIRECTIONS step 2) {
            val one = kept[d] / total[d]
            val other = kept[d + 1] / total[d + 1]
            val most = max(one, other)
            balance = min(balance, if (most <= 0.0) 0.0 else min(one, other) / most)
        }
        return balance.toFloat()
    }

    /**
     * True when a camera still measured as this may replace the photo measured as [reference]. When [reference] is a
     * frame of the preview stream, only smear counts (see [steadiness]): how crisp the preview looks is the phone's own
     * processing. Otherwise the still must keep the detail (see [KEEP]).
     */
    fun replaces(reference: Sharpness, preview: Boolean): Boolean =
        replaces(detailKept(reference), steadiness(reference), preview)

    companion object {
        /**
         * A finished photo must keep at least this share of the detail of the photo it replaces, compared at
         * [compareSize]. Simulated 12 MP shots (a test chart with lettering, leaves and fine lines; grain of 1.5, 4
         * and 8 levels; the small photo made like the camera's preview stream, scaled down and edge-enhanced) measured
         * against that small photo: a steady still 1.02 to 1.08, the same without the camera's sharpening 0.91 to
         * 0.96, denoised 1.0 to 1.1, brightened or tone-mapped 0.98 to 1.1; a still smeared by 4 pixels 0.88 to
         * 0.92, by 5 pixels 0.83, by 9 pixels 0.66, out of focus 0.66. So 0.85 rejects a smear that shows at 100 % and
         * keeps every steady photo with a margin for differences between phones. That holds between pictures made
         * the same way; against a preview stream that a phone edge-enhances more strongly, a steady still keeps only
         * 0.5 to 0.8, so a camera still is judged against a preview frame by [STEADY] instead.
         */
        const val KEEP = 0.85f

        /**
         * A camera still replaces a frame of the preview stream when its [steadiness] against it is at least this.
         * Simulated stills (8 MP and 12 MP; grain of 4 levels, the camera's light sharpening; saved as JPEG and
         * decoded halved, as on the phone) of discs with edges at every angle, of blocks and fine lines, and of a
         * person moved between the two, against a 1600 x 1200 preview frame (grain of 2 levels; untouched, noise
         * reduced, edge-enhanced at 0.5, 1 and 2, or noise reduced and edge-enhanced), compared at [compareSize]: a
         * steady still 0.78 to 1.0 whatever the preview's processing, while its [detailKept] went from 0.5 to 1.5 (the
         * lowest steadiness for lines a few pixels apart, which the two pictures, scaled down differently, render a
         * little differently); smeared by 24 to 30 pixels, as when the phone is lowered during the still, 0.04 to
         * 0.46 at any angle; by 9 pixels 0.11 to 0.68; by 5 pixels 0.23 to 0.92. So 0.7 lets every steady still
         * through and rejects a smear from about 9 pixels in any direction; a smaller one can pass.
         */
        const val STEADY = 0.7f

        private const val DIRECTIONS = 4

        /** See [Sharpness.replaces]: [kept] is the still's [detailKept], [steadiness] its [steadiness]. */
        fun replaces(kept: Float, steadiness: Float, preview: Boolean): Boolean =
            if (preview) steadiness >= STEADY else kept >= KEEP

        /**
         * Size at which a finished photo is compared with the photo it replaces: three quarters of the latter, at most
         * 1440 pixels on the long side. At the small photo's own size the camera's edge enhancement on its preview
         * stream makes it look crisper than any full-resolution photo scaled down to it (in the simulation above a
         * steady still measured 0.63 to 0.96 there); scaling both once reduces that bias, and a smear of 2 pixels at
         * the compared size (5 on a 12 MP still) still shows.
         */
        fun compareSize(width: Int, height: Int): Pair<Int, Int> {
            val scale = min(0.75, MAX_COMPARE_SIDE.toDouble() / max(width, height))
            return max(1, (width * scale).roundToInt()) to max(1, (height * scale).roundToInt())
        }

        private const val MAX_COMPARE_SIDE = 1440

        private const val COLUMNS = 24
        private const val ROWS = 18

        // Cells with less contrast than about 8 levels (standard deviation) are flat.
        private const val MIN_CONTRAST = 64f
        private const val MIN_CELLS = 8

        // Noise energy is capped near that of strong grain (8 levels): beyond that the estimate is texture, not noise.
        private const val MAX_NOISE = 256f

        // For pure noise the median of dx^2 + dy^2 is 2 ln 2 times 2 sigma^2, and the mean is 4 sigma^2.
        private const val NOISE_PER_MEDIAN = 1.4427f

        // For pure noise the median of one squared difference is 0.4549 times its mean (2 sigma^2).
        private const val NOISE_PER_MEDIAN_ONE = 2.198f

        private const val CLIP_LOW = 5
        private const val CLIP_HIGH = 250

        fun measure(image: LumaImage): Sharpness = measure(image.pixels, image.width, image.height)

        fun measure(pixels: ByteArray, width: Int, height: Int): Sharpness {
            require(width >= 2 && height >= 2 && pixels.size >= width * height)
            val cells = COLUMNS * ROWS
            val cellX = IntArray(width) { min(COLUMNS - 1, it * COLUMNS / width) }
            val cellY = IntArray(height) { min(ROWS - 1, it * ROWS / height) }
            val gradient = DoubleArray(cells)
            val sum = DoubleArray(cells)
            val squares = DoubleArray(cells)
            val count = IntArray(cells)
            val extremes = IntArray(cells)
            val histogram = IntArray(1024)
            val directedGradient = Array(DIRECTIONS) { DoubleArray(cells) }
            val directedHistogram = Array(DIRECTIONS) { IntArray(1024) }
            for (y in 0 until height) {
                val row = y * width
                val below = if (y + 1 < height) row + width else row - width
                val above = if (y > 0) row - width else row + width
                val cellRow = cellY[y] * COLUMNS
                for (x in 0 until width) {
                    val p = pixels[row + x].toInt() and 255
                    val next = if (x + 1 < width) x + 1 else x - 1
                    val right = pixels[row + next].toInt() and 255
                    val down = pixels[below + x].toInt() and 255
                    val dx = right - p
                    val dy = down - p
                    val g = dx * dx + dy * dy
                    histogram[min(g, 1023)]++
                    val cell = cellRow + cellX[x]
                    gradient[cell] += g.toDouble()
                    val dd = (pixels[below + next].toInt() and 255) - p
                    val du = (pixels[above + next].toInt() and 255) - p
                    addDirected(directedGradient, directedHistogram, 0, cell, dx * dx)
                    addDirected(directedGradient, directedHistogram, 1, cell, dy * dy)
                    addDirected(directedGradient, directedHistogram, 2, cell, dd * dd)
                    addDirected(directedGradient, directedHistogram, 3, cell, du * du)
                    sum[cell] += p.toDouble()
                    squares[cell] += (p * p).toDouble()
                    count[cell]++
                    if (p <= CLIP_LOW || p >= CLIP_HIGH) extremes[cell]++
                }
            }
            val noise = min(MAX_NOISE, NOISE_PER_MEDIAN * median(histogram, width * height))
            val directed = Array(DIRECTIONS) { d ->
                val directedNoise = min(MAX_NOISE / 2, NOISE_PER_MEDIAN_ONE * median(directedHistogram[d], width * height))
                FloatArray(cells) { i ->
                    if (count[i] == 0) 0f else max(0.0, directedGradient[d][i] / count[i] - directedNoise).toFloat()
                }
            }
            val energy = FloatArray(cells)
            val contrast = FloatArray(cells)
            val clipped = BooleanArray(cells)
            for (i in 0 until cells) {
                val n = count[i]
                if (n == 0) {
                    clipped[i] = true
                    continue
                }
                val mean = sum[i] / n
                energy[i] = max(0.0, gradient[i] / n - noise).toFloat()
                contrast[i] = max(0.0, squares[i] / n - mean * mean - noise / 4).toFloat()
                clipped[i] = extremes[i] * 50 > n // more than 2% of the cell
            }
            return Sharpness(width, height, energy, contrast, clipped, directed)
        }

        private fun addDirected(gradient: Array<DoubleArray>, histogram: Array<IntArray>, d: Int, cell: Int, g: Int) {
            gradient[d][cell] += g.toDouble()
            histogram[d][min(g, 1023)]++
        }

        private fun median(histogram: IntArray, total: Int): Float {
            var seen = 0
            for (value in histogram.indices) {
                seen += histogram[value]
                if (seen * 2 >= total) return value.toFloat()
            }
            return (histogram.size - 1).toFloat()
        }
    }
}
