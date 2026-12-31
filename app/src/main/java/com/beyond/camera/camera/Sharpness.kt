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

    private companion object {
        /** Width over height of a phone camera's sensor (landscape). */
        const val SENSOR_WIDE = 4.0 / 3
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
        return fitted(width, height, cropW, cropH)
    }

    /**
     * The middle [cropW] x [cropH] pixels of the picture scaled down to [width] x [height], like the other [fitted], for
     * a crop whose shape is not quite that of the size (a whole number of pixels each).
     */
    fun fitted(width: Int, height: Int, cropW: Int, cropH: Int): LumaImage {
        require(cropW <= this.width && cropH <= this.height) { "Crops inside the picture." }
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

    /**
     * The size of the part of this picture that [other] also shows, when both are the middle of the same 4:3 sensor
     * facing the same way: a picture wider than the sensor uses its whole width, a narrower one its whole height. Two
     * pictures of the same shape share all of it.
     */
    fun sharedSize(other: LumaImage): Pair<Int, Int> {
        val sensor = if (landscape) SENSOR_WIDE else 1 / SENSOR_WIDE
        // Each picture's part of the sensor, the sensor being 1 wide and 1 / sensor high.
        fun field(w: Int, h: Int): Pair<Double, Double> {
            val aspect = w.toDouble() / h
            return if (aspect >= sensor) 1.0 to 1 / aspect else aspect / sensor to 1 / sensor
        }
        val (fieldW, fieldH) = field(width, height)
        val (otherW, otherH) = field(other.width, other.height)
        return max(1, (width * min(fieldW, otherW) / fieldW).roundToInt()) to
            max(1, (height * min(fieldH, otherH) / fieldH).roundToInt())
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
    private val directed: Array<FloatArray>,
    /** Squared differences between pixels one apart (across and down) above the noise, per pixel, per cell. */
    private val near: FloatArray,
    /** The same between pixels two apart. */
    private val far: FloatArray,
    /**
     * Twice the variance of the picture's grain, estimated from the typical squared difference between neighbours in
     * the direction where it is least (texture adds to it, so it can be an overestimate).
     */
    private val grain: Float,
    /** The brightness values measured, kept to measure [coarse] when needed. */
    private val pixels: ByteArray
) {
    /**
     * Grain stronger than [measure] can take off (see [HEAVY_GRAIN]): such pictures are also compared at [coarse]. Averaging
     * 2 x 2 pixels quarters the energy of grain, while that of texture stays or grows (a smooth blurred edge steepens
     * at the smaller size), so it counts as grain only where [coarse] estimates less than half as much.
     */
    private val heavyGrain: Boolean by lazy {
        grain > HEAVY_GRAIN && coarse.let { it != null && it.grain < grain / 2 }
    }

    /**
     * The same picture at half the size (each pixel the average of 2 x 2), where grain is half as strong, or null when
     * it would be too small to judge. Two pictures are also compared there when either has [heavyGrain]: grain that
     * strong can't be told from texture (see [MAX_NOISE]), so a blurred but very grainy still would count as detailed.
     */
    private val coarse: Sharpness? by lazy {
        if (width / 2 < MIN_COARSE_WIDTH || height / 2 < MIN_COARSE_WIDTH * ROWS / COLUMNS) null else {
            val w = width / 2
            val h = height / 2
            val half = ByteArray(w * h) { i ->
                val x = 2 * (i % w)
                val y = 2 * (i / w)
                val sum = (pixels[y * width + x].toInt() and 255) + (pixels[y * width + x + 1].toInt() and 255) +
                    (pixels[(y + 1) * width + x].toInt() and 255) + (pixels[(y + 1) * width + x + 1].toInt() and 255)
                ((sum + 2) / 4).toByte()
            }
            measure(half, w, h)
        }
    }

    /**
     * This picture and [reference] at half the size ([coarse]) when either has [heavyGrain], else null: such a pair must
     * also pass there (see [replaces]).
     */
    fun halfSize(reference: Sharpness): Pair<Sharpness, Sharpness>? {
        require(width == reference.width && height == reference.height) { "Compare pictures of the same size." }
        if (!heavyGrain && !reference.heavyGrain) return null
        val one = coarse ?: return null
        val other = reference.coarse ?: return null
        return one to other
    }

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
     * two diagonals, the smaller share kept over the larger, whichever pair is less even, over the whole picture and
     * over each ninth of it (a turn of the phone smears each part a different way). 1 when both directions of each pair
     * keep the same share, below 1 when the camera moved: a smear wipes out the detail along the movement and leaves
     * the detail across it. Only cells where [reference] shows detail both ways of a pair count for it: in blinds or
     * print a smear along the stripes keeps their look, and their detail would hide the smear elsewhere.
     *
     * Unlike [detailKept] this doesn't depend on how crisp either picture was made. A phone's preview stream (where
     * the instant photo comes from) is edge-enhanced and noise-reduced at its own strength, which makes a steady
     * full-resolution still keep anything from about half to more than all of its detail; both act the same way in
     * every direction, so the balance stays near 1. A blur that takes about as much in every direction (out of focus,
     * the phone moving in a circle) keeps it near 1 too: see [edgeSpread].
     *
     * Returns 1 when too few cells show texture in both to judge, like [detailKept], and NaN ("can't judge") when too
     * few show detail both ways of a pair, as in a picture of stripes alone: then a smear across them can't be told
     * from their own shape, and only the detail kept can judge it.
     */
    fun steadiness(reference: Sharpness): Float {
        require(width == reference.width && height == reference.height) { "Compare pictures of the same size." }
        val kept = Array(REGIONS) { DoubleArray(DIRECTIONS) }
        val total = Array(REGIONS) { DoubleArray(DIRECTIONS) }
        val counted = Array(REGIONS) { IntArray(PAIRS) }
        val judged = BooleanArray(contrast.size) { i ->
            !clipped[i] && !reference.clipped[i] && reference.contrast[i] >= MIN_CONTRAST && contrast[i] >= MIN_CONTRAST / 4
        }
        val cells = judged.count { it }
        // A cell's detail along a pair counts when the stronger direction has at least FAINT of the picture's average:
        // a smoothly shaded surface has a trace of detail, mostly noise the two pictures render differently.
        val average = DoubleArray(PAIRS) { pair ->
            if (cells == 0) 0.0 else contrast.indices.filter { judged[it] }.sumOf { i ->
                max(reference.directed[2 * pair][i], reference.directed[2 * pair + 1][i]).toDouble() / reference.contrast[i]
            } / cells
        }
        for (i in contrast.indices) {
            if (!judged[i]) continue
            val region = (i / COLUMNS) * REGION_ROWS / ROWS * REGION_COLUMNS + (i % COLUMNS) * REGION_COLUMNS / COLUMNS
            for (pair in 0 until PAIRS) {
                val one = 2 * pair
                val other = one + 1
                val wantedOne = reference.directed[one][i] / reference.contrast[i]
                val wantedOther = reference.directed[other][i] / reference.contrast[i]
                val most = max(wantedOne, wantedOther)
                if (min(wantedOne, wantedOther) <= BOTH_WAYS * most || most < FAINT * average[pair]) continue
                counted[region][pair]++
                for (d in one..other) {
                    val wanted = reference.directed[d][i] / reference.contrast[i]
                    kept[region][d] += min(directed[d][i] / contrast[i], 2 * wanted)
                    total[region][d] += wanted
                }
            }
        }
        if (cells < MIN_CELLS) return 1f
        // The whole picture and each region with enough cells: the least even of all.
        var balance = 1.0
        for (pair in 0 until PAIRS) {
            val one = 2 * pair
            val other = one + 1
            if (counted.sumOf { it[pair] } < MIN_CELLS) return Float.NaN
            balance = min(balance, balanceOf(kept.sumOf { it[one] }, total.sumOf { it[one] },
                kept.sumOf { it[other] }, total.sumOf { it[other] }))
            for (r in 0 until REGIONS) {
                if (counted[r][pair] < MIN_REGION_CELLS) continue
                balance = min(balance, balanceOf(kept[r][one], total[r][one], kept[r][other], total[r][other]))
            }
        }
        return balance.toFloat()
    }

    private fun balanceOf(keptOne: Double, totalOne: Double, keptOther: Double, totalOther: Double): Double {
        val one = keptOne / totalOne
        val other = keptOther / totalOther
        val most = max(one, other)
        return if (most <= 0.0) 0.0 else min(one, other) / most
    }

    /**
     * How far this picture's edges spread where [reference] shows crisp ones: the energy of differences between pixels
     * two apart over that between neighbours, about 2 for an edge one pixel wide and nearing 4 the wider it is, as
     * when out of focus. Unlike [detailKept] it reads this picture alone, so it doesn't depend on how the phone
     * processed [reference]; [reference] only picks the cells: crisp ones (at most [CRISP]) with detail both across and
     * down (stripes look alike however blurred). NaN ("can't judge") when too few cells qualify.
     */
    fun edgeSpread(reference: Sharpness): Float {
        // A noise-reduced preview frame softens its edges a little (about 3.0 to 3.4 where a steady still measures
        // 2.4): where too few are crisp, edges a little softer pick the cells, still short of a smooth shading (4).
        val spread = edgeSpread(reference, CRISP)
        return if (spread.isNaN()) edgeSpread(reference, SOFTER) else spread
    }

    private fun edgeSpread(reference: Sharpness, crisp: Float): Float {
        var spread = 0.0
        var detail = 0.0
        var cells = 0
        for (i in contrast.indices) {
            if (clipped[i] || reference.clipped[i]) continue
            if (reference.contrast[i] < MIN_CONTRAST || contrast[i] < MIN_CONTRAST / 4) continue
            if (reference.near[i] <= 0f || reference.far[i] > crisp * reference.near[i]) continue
            val across = reference.directed[0][i]
            val down = reference.directed[1][i]
            if (min(across, down) <= BOTH_WAYS * max(across, down)) continue
            spread += far[i]
            detail += near[i]
            cells++
        }
        return if (cells < MIN_CELLS || detail <= 0.0) Float.NaN else (spread / detail).toFloat()
    }

    /**
     * True when a camera still measured as this may replace the photo measured as [reference]; see the other
     * [replaces]. When [reference] is a frame of the preview stream (true [preview]), how crisp it looks is the phone's
     * own processing, so the still is judged by [steadiness], [FLOOR] and [edgeSpread]; otherwise by [KEEP]. With heavy
     * grain in either, the two must pass at full and at half size ([halfSize]); the edges' spread is then judged at half
     * size only: at full size it is mostly the grain's (a steady still measured 3.0 to 3.1 with grain of 30 levels).
     */
    fun replaces(reference: Sharpness, preview: Boolean): Boolean {
        val half = halfSize(reference)
        val spread = if (half == null) edgeSpread(reference) else Float.NaN
        return replaces(detailKept(reference), steadiness(reference), spread, preview) &&
            (half == null || half.first.replaces(half.second, preview))
    }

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
         * through and rejects a smear from about 9 pixels in any direction; a smaller one can pass. Since [steadiness]
         * counts only cells with detail both ways and also judges each ninth of the picture, a simulation at 1600 x 1200
         * (discs, print, blinds over 60 % of the frame; grain of 4 and 12 levels) measured a steady still 0.85 to 0.99,
         * smeared by 24 to 28 pixels 0.01 to 0.43, by 9 pixels 0.09 to 0.62, turned by 2 degrees 0.04 to 0.35. Not
         * enough alone: a blur about equal in every direction keeps it high, hence [FLOOR] and [SPREAD].
         */
        const val STEADY = 0.7f

        /**
         * Against a frame of the preview stream a camera still must also keep at least this share of its detail. In
         * the simulation of [STEADY] (discs, print, and blinds over 60 % of the frame; grain of 4 and 12 levels) a
         * steady still kept 0.48 to 1.46 whatever the preview's processing, the least against a strongly edge-enhanced
         * one with heavy grain; a still blurred about as much in every direction by 6 pixels (the phone moving in a
         * circle or trembling both ways, or out of focus) 0.12 to 0.57. So 0.45 keeps every steady still and is a
         * backstop below [SPREAD], which catches even blurs that keep more against a soft preview.
         */
        const val FLOOR = 0.45f

        /**
         * Against a frame of the preview stream a camera still's [edgeSpread] must be at most this. In the simulation
         * of [FLOOR] a steady still measured 1.8 to 2.5; blurred by 4 pixels (out of focus) 3.2 to 4.0, by 6 pixels in
         * a circle, trembling or out of focus 3.3 to 5.4. Further scenes at 1600 x 1200 (a face on a plain background,
         * a skyline under a flat sky, blinds, print; grain of 4 levels in the still and 2 in the preview, every preview
         * processing): a steady still 1.8 to 2.54, while smears of 9 pixels and slight blurs (turned by 2 degrees, a
         * circle of 5 pixels) that kept the balance measured 2.95 to 3.1. So 2.9, with 0.35 to spare for steady stills.
         */
        const val SPREAD = 2.85f

        private const val DIRECTIONS = 4
        private const val PAIRS = DIRECTIONS / 2

        /** [edgeSpread] counts cells whose [reference] spreads at most this. */
        private const val CRISP = 3f

        /** [edgeSpread] counts cells whose [reference] spreads at most this when too few spread at most [CRISP]. */
        private const val SOFTER = 3.5f

        /** See [steadiness]. */
        private const val FAINT = 0.1

        /** A cell shows detail both ways of a pair when the lesser direction has more than this share of the greater. */
        private const val BOTH_WAYS = 0.2f

        // [steadiness] also judges each ninth of the picture with at least MIN_REGION_CELLS of its 48 cells.
        private const val REGION_COLUMNS = 3
        private const val REGION_ROWS = 3
        private const val REGIONS = REGION_COLUMNS * REGION_ROWS
        private const val MIN_REGION_CELLS = 12

        /**
         * See [Sharpness.replaces]: [kept] is the still's [detailKept], [steadiness] its [steadiness], [spread] its
         * [edgeSpread]. Against a preview frame the still must be steady (at least [STEADY]), keep at least [FLOOR] of
         * the detail and not spread its edges past [SPREAD]; when [steadiness] can't judge (NaN) it must keep [KEEP],
         * as against any other photo. An [edgeSpread] that can't judge (NaN) doesn't count.
         */
        fun replaces(kept: Float, steadiness: Float, spread: Float, preview: Boolean): Boolean = when {
            !preview || steadiness.isNaN() -> kept >= KEEP
            else -> steadiness >= STEADY && kept >= FLOOR && !(spread > SPREAD)
        }

        /**
         * A camera still ([still]) and the published photo ([published]), both upright, cropped to the part of the
         * scene both show and scaled to the same size, then measured: the still first. [measured] is [published]'s own
         * measure, used when the whole of it is compared. A still of another shape than the published photo (16:9
         * against a 4:3 preview frame) shows another part of the scene: its middle with the published photo's shape
         * would be a closer view than the published photo, so a smear would be judged against a different picture.
         */
        fun compared(still: LumaImage, published: LumaImage, measured: Sharpness? = null): Pair<Sharpness, Sharpness> {
            val (sharedWidth, sharedHeight) = published.sharedSize(still)
            val (cropW, cropH) = still.sharedSize(published)
            // The still's part is scaled straight to the published photo's (both scales exact, not rounded to one
            // shape: fine lines a few pixels apart look different when scaled a little differently), or both to the
            // still's when that has fewer pixels.
            val scale = min(1.0, min(cropW.toDouble() / sharedWidth, cropH.toDouble() / sharedHeight))
            val w = max(1, floor(sharedWidth * scale).toInt())
            val h = max(1, floor(sharedHeight * scale).toInt())
            val bar = if (measured != null && w == published.width && h == published.height) {
                measured
            } else if (w == sharedWidth && h == sharedHeight) {
                measure(published.fitted(w, h, sharedWidth, sharedHeight))
            } else {
                measure(published.fitted(w, h))
            }
            return measure(still.fitted(w, h, cropW, cropH)) to bar
        }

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

        /**
         * Grain of more than 8 levels (twice its variance, the noise of one direction): beyond what [MAX_NOISE] takes
         * off, so the pictures are compared at half the size, where it is half as strong (see [coarse]).
         */
        private const val HEAVY_GRAIN = 128f

        /** [coarse] goes no smaller than this many pixels across: 8 per cell. */
        private const val MIN_COARSE_WIDTH = 8 * COLUMNS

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
            val farGradient = DoubleArray(cells)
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
                    // Two pixels on, or back where the picture ends; in a picture under 3 pixels a side, the far edge.
                    val farColumn = if (x + 2 < width) x + 2 else max(0, x - 2)
                    val farRow = if (y + 2 < height) y + 2 else max(0, y - 2)
                    val farX = (pixels[row + farColumn].toInt() and 255) - p
                    val farY = (pixels[farRow * width + x].toInt() and 255) - p
                    farGradient[cell] += (farX * farX + farY * farY).toDouble()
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
            // Noise is the same in every direction; texture can fill the median of some (blinds, print), so the least.
            // Capped at grain of about 11 levels, as a strongly edge-enhanced preview frame makes of grain of 6.
            val grain = NOISE_PER_MEDIAN_ONE * directedHistogram.minOf { median(it, width * height) }
            val directedNoise = min(MAX_NOISE, grain)
            val directed = Array(DIRECTIONS) { d ->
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
            // Noise adds the same to differences one and two pixels apart: twice that of one direction, across and down.
            val near = FloatArray(cells) { i ->
                if (count[i] == 0) 0f else max(0.0, gradient[i] / count[i] - 2 * directedNoise).toFloat()
            }
            val far = FloatArray(cells) { i ->
                if (count[i] == 0) 0f else max(0.0, farGradient[i] / count[i] - 2 * directedNoise).toFloat()
            }
            return Sharpness(width, height, energy, contrast, clipped, directed, near, far, grain, pixels)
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
