package com.beyond.camera.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Typeface
import android.location.Location
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import com.beyond.camera.MediaStoreSaver
import com.beyond.camera.engine.BurstEngine
import com.beyond.camera.engine.luma
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Turns captured frames into finished photos in the gallery. Call from a background thread. */
object PhotoProcessor {
    private val COPIED_TAGS = arrayOf(
        ExifInterface.TAG_DATETIME,
        ExifInterface.TAG_DATETIME_ORIGINAL,
        ExifInterface.TAG_MAKE,
        ExifInterface.TAG_MODEL,
        ExifInterface.TAG_F_NUMBER,
        ExifInterface.TAG_EXPOSURE_TIME,
        ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY,
        ExifInterface.TAG_FOCAL_LENGTH,
        ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM,
        ExifInterface.TAG_FLASH,
        ExifInterface.TAG_WHITE_BALANCE
    )

    /**
     * Portrait keeps the whole photo up to about 16 MP (4656 x 3496 is 16.3 MP): scaling it down to a fixed size would
     * soften it. Above that (48 MP and up) the photo and the blurred result take 4 bytes a pixel each, and turning it
     * upright briefly needs a second copy: close to 400 MB at 48 MP, more than a phone with little memory has. Such
     * photos are halved per side by the decoder, which keeps them sharp.
     */
    private const val PORTRAIT_MAX_PIXELS = 17_000_000L

    data class Edit(
        val quality: Int,
        val enhance: BurstEngine.Params?,
        val portrait: Boolean,
        val square: Boolean,
        val stampAt: Long?
    ) {
        val needed: Boolean get() = enhance != null || portrait || square || stampAt != null
    }

    fun saveOriginal(context: Context, frame: Frame, location: Location?, buffered: Boolean, name: String): Uri? {
        if (location == null && (buffered || frame.rotation == 0)) {
            return MediaStoreSaver.publishPhoto(context, name) { output ->
                if (buffered) JpegOrientation.write(output, frame.jpeg, frame.rotation)
                else output.write(frame.jpeg)
            }
        }
        val file = MediaStoreSaver.tempFile(context, "jpg")
        return try {
            file.writeBytes(frame.jpeg)
            if (location != null || frame.rotation != 0) {
                runCatching {
                    val exif = ExifInterface(file)
                    val needsOrientation = exif.getAttributeInt(
                        ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED
                    ) == ExifInterface.ORIENTATION_UNDEFINED && frame.rotation != 0
                    if (needsOrientation) exif.rotate(frame.rotation)
                    if (location != null) exif.setGpsInfo(location)
                    if (needsOrientation || location != null) exif.saveAttributes()
                }
            }
            MediaStoreSaver.publish(context, file, false, "image/jpeg", name)
        } catch (e: Exception) {
            file.delete()
            null
        }
    }

    /**
     * Renders a complete JPEG in cache before replacing the published original.
     *
     * [fullRes] is the full-resolution still taken right after an instant (preview-sized) save. When given,
     * it becomes the source instead of the published file, and [rotation] must be the still's rotation.
     * With no [edit], the still simply replaces the instant photo.
     *
     * Nothing replaces the published photo unless it passes [Bar]: a still smeared by hand shake is dropped, a merge
     * that came out softer than the frame it was made from gives way to that frame alone, then to the plain still,
     * and if all of them fail the published photo stays as it is. [note] hears how the still was judged.
     */
    fun finish(
        context: Context,
        uri: Uri,
        rotation: Int,
        edit: Edit?,
        location: Location?,
        extraFrames: List<File>,
        fullRes: File? = null,
        instantRotation: Int = rotation,
        note: (String) -> Unit = {}
    ): Boolean {
        val original = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return false
        val still = fullRes?.readBytes()
        // With a still, the published photo is the instant one: a frame of the preview stream.
        val bar = Bar.of(original, instantRotation, preview = still != null)
        val steady by lazy {
            val judged = still?.let { bar.judge(it, rotation) } ?: return@lazy false
            bar.passes(judged).also {
                note(String.format(Locale.US, "still %s: detail kept %.2f, steadiness %.2f, edge spread %.2f",
                    if (it) "steady" else "smeared", judged.kept, judged.steadiness, judged.spread))
            }
        }
        if (edit == null || !edit.needed) {
            return still != null && steady && replaceWithStill(context, uri, still, rotation, location, original)
        }
        val enhance = edit.enhance
        // Without an instant photo the published photo is the camera's first full-resolution still.
        val primary = still ?: original
        val extras = if (enhance != null) extraFrames.map { it.readBytes() } else emptyList()
        val frames = when {
            // Denoise: the sharpest full-resolution frames, sharpest first. The engine aligns the others to one of
            // them, and a smeared frame would soften the merge.
            enhance != null && enhance.kind == BurstEngine.Kind.DENOISE && extras.isNotEmpty() ->
                sharpest(listOf(primary) + extras, rotation, bar, original).also {
                    note("${it.size} of ${extras.size + 1} frames sharp enough to merge")
                }
            // The still came out smeared (the phone moved): the sharp instant photo stays the source. HDR also needs
            // its normal exposure first, so it doesn't merge around a smeared one.
            still != null && !steady -> emptyList()
            // HDR: the normal exposure first, then the darker and brighter frames that didn't smear.
            extras.isNotEmpty() -> listOf(primary) + extras.filter { bar.passes(it, rotation) }
            else -> listOf(primary)
        }.ifEmpty { listOf(original) }
        val source = frames.first()
        val turn = if (source === original) instantRotation else rotation
        // The finished photo must keep the detail of the frame it is made from. A still is not held to [Sharpness.KEEP]
        // of the instant photo's detail: how crisp a preview frame looks is the phone's own processing (see
        // [Sharpness.replaces]).
        val sourceBar = if (source === original || !bar.preview) bar else Bar.of(source, turn, preview = false)
        return save(context, uri, frames, turn, edit, location, original, sourceBar)
    }

    /** The frames, sharpest first, that pass [bar] and keep nearly the sharpest frame's detail. */
    private fun sharpest(frames: List<ByteArray>, rotation: Int, bar: Bar, original: ByteArray): List<ByteArray> {
        val judged = frames.map { it to if (it === original) Bar.Judged.SAME else bar.judge(it, rotation) }
        val best = judged.maxOf { it.second.kept }
        return judged.filter { bar.passes(it.second) && it.second.kept >= best * Sharpness.KEEP }
            .sortedByDescending { it.second.kept }
            .map { it.first }
    }

    /**
     * Replaces the published photo with the first of these that keeps its detail: [frames] merged and finished,
     * the source alone finished, the source with only the crop, date or background blur, the plain source.
     */
    private fun save(
        context: Context,
        uri: Uri,
        frames: List<ByteArray>,
        rotation: Int,
        edit: Edit,
        location: Location?,
        original: ByteArray,
        bar: Bar
    ): Boolean {
        val source = frames.first()
        val alone = listOf(source)
        if (edit.enhance != null) {
            if (frames.size > 1 && saveEdited(context, uri, frames, rotation, edit, location, original, bar)) return true
            if (saveEdited(context, uri, alone, rotation, edit, location, original, bar)) return true
        }
        // The source already kept the detail, and cropping, a date or a background blur don't soften it.
        val plain = edit.copy(enhance = null)
        if (plain.needed && saveEdited(context, uri, alone, rotation, plain, location, original, null)) return true
        // Without enough memory to finish it, the full-resolution still is worth more than the small instant photo.
        return source !== original && replaceWithStill(context, uri, source, rotation, location, original)
    }

    /**
     * Renders [edit] on [frames] (the first is the source, in its camera orientation with [rotation]) and replaces the
     * published photo. Returns false, leaving the photo as it was, when memory runs out, Portrait finds no person and
     * nothing else changes, or the result doesn't keep the detail of [bar] (no check when [bar] is null).
     */
    private fun saveEdited(
        context: Context,
        uri: Uri,
        frames: List<ByteArray>,
        rotation: Int,
        edit: Edit,
        location: Location?,
        original: ByteArray,
        bar: Bar?
    ): Boolean {
        val source = frames.first()
        val enhance = edit.enhance
        var upright = edit.portrait || edit.square || edit.stampAt != null
        var bitmap = when {
            edit.portrait -> decodeUpright(Frame(source, rotation), PORTRAIT_MAX_PIXELS)
            frames.size > 1 && enhance != null -> BurstEngine.process(frames, enhance)
            enhance != null -> BurstEngine.enhanceSingle(source, enhance)
            else -> decodeUpright(Frame(source, rotation), Long.MAX_VALUE)
        } ?: return false

        val output = MediaStoreSaver.tempFile(context, "jpg")
        try {
            if (edit.portrait) {
                enhance?.let { bitmap = BurstEngine.enhanceBitmap(bitmap, it) }
                // Checked before the background blur, which is meant to be soft.
                if (bar != null && !bar.passes(bitmap, 0)) return false
                val blurred = portrait(bitmap)
                if (blurred != null) {
                    bitmap.recycle()
                    bitmap = blurred
                } else if (enhance == null && !edit.square && edit.stampAt == null) {
                    return false
                }
            } else {
                // The engine returns the photo in its camera orientation; a plain decode is already upright.
                if (bar != null && !bar.passes(bitmap, if (enhance != null) rotation else 0)) return false
                // Saved upright in its pixels, not only through the EXIF orientation tag: a photo sent through a chat
                // app, turned into a PNG or opened by an app that ignores the tag otherwise shows up sideways. Very
                // large photos keep the tag, because turning them needs a second full copy in memory; so does a photo
                // whose turn ran out of memory, unless it must be upright (square crop, date stamp).
                val small = bitmap.width.toLong() * bitmap.height <= PORTRAIT_MAX_PIXELS
                if (enhance != null && rotation % 360 != 0 && (upright || small)) {
                    val turned = rotate(bitmap, rotation)
                    if (turned != null) {
                        bitmap = turned
                        upright = true
                    } else if (upright) {
                        return false
                    }
                }
            }
            bitmap = decorate(bitmap, edit.square, edit.stampAt)
            if (!FileOutputStream(output).use { bitmap.compress(Bitmap.CompressFormat.JPEG, edit.quality, it) }) {
                return false
            }
            writeExif(output, source, if (upright) 0 else rotation, location)
            return MediaStoreSaver.replacePhoto(context, uri, output, original)
        } finally {
            bitmap.recycle()
            output.delete()
        }
    }

    /**
     * The detail of the published photo: the bar that every version replacing it must clear. Both are compared upright,
     * scaled down the same way to [Sharpness.compareSize] of the published photo, so the full-resolution still's extra
     * pixels neither help nor hurt; what counts is whether the picture is as crisp. A version must keep at least
     * [Sharpness.KEEP] of the published photo's detail, except a camera still against an instant photo ([preview]):
     * that must be steady, keep at least [Sharpness.FLOOR] of the detail and have crisp edges (see
     * [Sharpness.replaces]). When the published photo can't be read, nothing is checked.
     */
    private class Bar private constructor(
        private val rotation: Int,
        private val image: LumaImage?,
        private val sharpness: Sharpness?,
        /** The published photo is a frame of the preview stream, and the stills judged against it are the camera's. */
        val preview: Boolean
    ) {
        /**
         * How a picture compares with the published photo (see [Sharpness.detailKept], [Sharpness.steadiness] and
         * [Sharpness.edgeSpread]; NaN where they can't judge), and whether it may replace it ([Sharpness.replaces],
         * which with heavy grain also judges both at half size).
         */
        class Judged(val kept: Float, val steadiness: Float, val spread: Float, val passes: Boolean) {
            companion object {
                val SAME = Judged(1f, 1f, Float.NaN, true)
                val UNREADABLE = Judged(0f, 0f, Float.NaN, false)
            }
        }

        /** True when the camera still [jpeg], turned upright by [rotation], may replace the published photo. */
        fun passes(jpeg: ByteArray, rotation: Int): Boolean = passes(judge(jpeg, rotation))

        fun passes(judged: Judged): Boolean = judged.passes

        /**
         * True when [bitmap], finished by the app from a frame of the same kind as the published photo and turned
         * upright by [rotation], keeps the published photo's detail.
         */
        fun passes(bitmap: Bitmap, rotation: Int): Boolean = kept(bitmap, rotation) >= Sharpness.KEEP

        /** How [jpeg], turned upright by [rotation], compares with the published photo. */
        fun judge(jpeg: ByteArray, rotation: Int): Judged {
            if (image == null) return Judged.SAME
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return Judged.UNREADABLE
            val decoded = try {
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                    // The decoder halves the size cleanly; the rest is averaged down in [LumaImage.fitted].
                    inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, image.width, image.height)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                })
            } catch (_: OutOfMemoryError) {
                null
            } ?: return Judged.UNREADABLE
            return try {
                compare(lumaOf(decoded, 1), rotation)
            } catch (_: OutOfMemoryError) {
                Judged.UNREADABLE
            } finally {
                decoded.recycle()
            }
        }

        /** Share of the published photo's detail that [bitmap], turned upright by [rotation], keeps. */
        fun kept(bitmap: Bitmap, rotation: Int): Float {
            if (image == null) return 1f
            return try {
                compare(lumaOf(bitmap, sampleFor(bitmap.width, bitmap.height, image.width, image.height)), rotation).kept
            } catch (_: OutOfMemoryError) {
                0f
            }
        }

        private fun compare(camera: LumaImage, rotation: Int): Judged {
            val image = image ?: return Judged.SAME
            val reference = sharpness ?: return Judged.SAME
            // Normally both turn upright by their own rotation. If the phone turned past 45 degrees between the two,
            // the still's pixels still face the way the instant photo's do.
            val turn = when (image.landscape) {
                landscapeAfter(camera, rotation) -> rotation
                landscapeAfter(camera, this.rotation) -> this.rotation
                else -> return Judged.UNREADABLE
            }
            // Only the part of the scene both show is compared (a 16:9 still shows less than a 4:3 preview frame).
            val (measured, bar) = Sharpness.compared(camera.rotated(turn), image, reference)
            return Judged(measured.detailKept(bar), measured.steadiness(bar), measured.edgeSpread(bar),
                measured.replaces(bar, preview))
        }

        companion object {
            fun of(jpeg: ByteArray, rotation: Int, preview: Boolean): Bar = try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
                val turned = rotation % 180 != 0
                val (w, h) = Sharpness.compareSize(
                    if (turned) bounds.outHeight else bounds.outWidth,
                    if (turned) bounds.outWidth else bounds.outHeight
                )
                val decoded = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                    inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, w, h)
                    inPreferredConfig = Bitmap.Config.ARGB_8888
                })
                if (decoded == null) {
                    Bar(rotation, null, null, preview)
                } else {
                    val image = try {
                        val upright = lumaOf(decoded, 1).rotated(rotation)
                        val (fitW, fitH) = upright.fitSize(w, h)
                        upright.fitted(fitW, fitH)
                    } finally {
                        decoded.recycle()
                    }
                    Bar(rotation, image, Sharpness.measure(image), preview)
                }
            } catch (_: OutOfMemoryError) {
                Bar(rotation, null, null, preview)
            } catch (_: Exception) {
                Bar(rotation, null, null, preview)
            }

            private fun landscapeAfter(image: LumaImage, degrees: Int): Boolean =
                if (Math.floorMod(degrees, 180) == 0) image.width >= image.height else image.height >= image.width

            /** The largest power-of-two reduction that keeps a picture at least [targetWidth] x [targetHeight]. */
            private fun sampleFor(width: Int, height: Int, targetWidth: Int, targetHeight: Int): Int {
                val long = max(width, height)
                val short = min(width, height)
                val targetLong = max(targetWidth, targetHeight)
                val targetShort = min(targetWidth, targetHeight)
                var sample = 1
                while (long / (sample * 2) >= targetLong && short / (sample * 2) >= targetShort) sample *= 2
                return sample
            }

            /** Brightness of [bitmap], each value the average of [bin] x [bin] pixels. Reads a few rows at a time. */
            private fun lumaOf(bitmap: Bitmap, bin: Int): LumaImage {
                val width = bitmap.width / bin
                val height = bitmap.height / bin
                val pixels = ByteArray(width * height)
                val rows = IntArray(bitmap.width * bin)
                val sums = IntArray(width)
                val area = bin * bin
                for (y in 0 until height) {
                    bitmap.getPixels(rows, 0, bitmap.width, 0, y * bin, bitmap.width, bin)
                    sums.fill(0)
                    for (r in 0 until bin) {
                        val offset = r * bitmap.width
                        for (x in 0 until width * bin) sums[x / bin] += luma(rows[offset + x])
                    }
                    for (x in 0 until width) pixels[y * width + x] = ((sums[x] + area / 2) / area).toByte()
                }
                return LumaImage(pixels, width, height)
            }
        }
    }

    /** Swaps the instant photo for the camera's full-resolution JPEG, with orientation and location. */
    private fun replaceWithStill(
        context: Context,
        uri: Uri,
        still: ByteArray,
        rotation: Int,
        location: Location?,
        original: ByteArray
    ): Boolean {
        val output = MediaStoreSaver.tempFile(context, "jpg")
        return try {
            output.writeBytes(still)
            runCatching {
                val exif = ExifInterface(output)
                val needsOrientation = exif.getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_UNDEFINED
                ) == ExifInterface.ORIENTATION_UNDEFINED && rotation != 0
                if (needsOrientation) exif.rotate(rotation)
                if (location != null) exif.setGpsInfo(location)
                if (needsOrientation || location != null) exif.saveAttributes()
            }
            MediaStoreSaver.replacePhoto(context, uri, output, original)
        } catch (_: Exception) {
            false
        } finally {
            output.delete()
        }
    }

    private fun writeExif(file: File, source: ByteArray, rotation: Int, location: Location?) {
        val dst = ExifInterface(file)
        val src = ExifInterface(ByteArrayInputStream(source))
        for (tag in COPIED_TAGS) src.getAttribute(tag)?.let { dst.setAttribute(tag, it) }
        val orientation = when (rotation) {
            90 -> ExifInterface.ORIENTATION_ROTATE_90
            180 -> ExifInterface.ORIENTATION_ROTATE_180
            270 -> ExifInterface.ORIENTATION_ROTATE_270
            else -> ExifInterface.ORIENTATION_NORMAL
        }
        dst.setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
        dst.setAttribute(ExifInterface.TAG_SOFTWARE, "Beyond Camera")
        if (location != null) dst.setGpsInfo(location)
        dst.saveAttributes()
    }

    /** Decodes [frame] upright, halving its size per side (in the decoder) only as often as needed for [maxPixels]. */
    private fun decodeUpright(frame: Frame, maxPixels: Long): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, bounds)
        var sample = 1
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample) > maxPixels) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = true
        }
        val bitmap = BitmapFactory.decodeByteArray(frame.jpeg, 0, frame.jpeg.size, opts)
        if (bitmap != null) {
            rotate(bitmap, frame.rotation) ?: run {
                bitmap.recycle()
                null
            }
        } else {
            null
        }
    } catch (e: OutOfMemoryError) {
        null
    } catch (e: Exception) {
        null
    }

    /** Returns an upright copy and recycles the input, or null if memory ran out (input is kept). */
    private fun rotate(bitmap: Bitmap, degrees: Int): Bitmap? {
        if (degrees % 360 == 0) return bitmap
        return try {
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            if (rotated != bitmap) bitmap.recycle()
            rotated
        } catch (e: OutOfMemoryError) {
            null
        }
    }

    private fun decorate(input: Bitmap, square: Boolean, stampAt: Long?): Bitmap {
        var bitmap = input
        try {
            if (square && bitmap.width != bitmap.height) {
                val side = min(bitmap.width, bitmap.height)
                val cropped = Bitmap.createBitmap(
                    bitmap,
                    (bitmap.width - side) / 2,
                    (bitmap.height - side) / 2,
                    side,
                    side
                )
                if (cropped != bitmap) bitmap.recycle()
                bitmap = cropped
            }
            if (stampAt != null) {
                if (!bitmap.isMutable) {
                    val copy = bitmap.copy(Bitmap.Config.ARGB_8888, true)
                    if (copy == null) throw IllegalStateException("Could not copy bitmap for timestamp")
                    bitmap.recycle()
                    bitmap = copy
                }
                if (bitmap.isMutable) {
                    val text = SimpleDateFormat("yyyy-MM-dd  HH:mm", Locale.getDefault()).format(Date(stampAt))
                    val size = max(bitmap.width, bitmap.height) / 40f
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.WHITE
                        textSize = size
                        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                        textAlign = Paint.Align.RIGHT
                        setShadowLayer(size / 6f, 0f, size / 16f, Color.argb(190, 0, 0, 0))
                    }
                    Canvas(bitmap).drawText(text, bitmap.width - size * 1.2f, bitmap.height - size * 1.2f, paint)
                }
            }
        } catch (e: Throwable) {
            if (bitmap != input) bitmap.recycle()
            throw e
        }
        return bitmap
    }

    /** Segments the person on-device and blurs everything else. Returns null when no person is found. */
    private fun portrait(source: Bitmap): Bitmap? {
        val w = source.width
        val h = source.height
        val segScale = 512f / max(w, h)
        val small = Bitmap.createScaledBitmap(
            source,
            max(1, (w * segScale).roundToInt()),
            max(1, (h * segScale).roundToInt()),
            true
        )
        val segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder()
                .setDetectorMode(SelfieSegmenterOptions.SINGLE_IMAGE_MODE)
                .build()
        )
        val mask = try {
            Tasks.await(segmenter.process(InputImage.fromBitmap(small, 0)), 15, TimeUnit.SECONDS)
        } finally {
            runCatching { segmenter.close() }
        }
        val mw = mask.width
        val mh = mask.height
        val floats = mask.buffer.apply { rewind() }.asFloatBuffer()
        val alpha = ByteArray(mw * mh)
        var person = 0
        for (i in 0 until mw * mh) {
            val c = floats.get(i)
            // Soft edge between "surely background" (0.3) and "surely person" (0.7).
            val t = ((c - 0.3f) / 0.4f).coerceIn(0f, 1f)
            val a = (t * t * (3f - 2f * t) * 255f).toInt()
            alpha[i] = a.toByte()
            if (a > 128) person++
        }
        if (person < mw * mh / 50) {
            small.recycle()
            return null
        }
        val maskBitmap = Bitmap.createBitmap(mw, mh, Bitmap.Config.ALPHA_8)
        maskBitmap.copyPixelsFromBuffer(ByteBuffer.wrap(alpha))

        // Blur a small copy (cheap), then stretch it back as the background.
        val bw = small.width
        val bh = small.height
        val px = IntArray(bw * bh)
        small.getPixels(px, 0, bw, 0, 0, bw, bh)
        val radius = max(3, max(bw, bh) / 60)
        repeat(3) { blurArgb(px, bw, bh, radius) }
        val blurred = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        blurred.setPixels(px, 0, bw, 0, 0, bw, bh)
        small.recycle()

        val result = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(result)
        val smooth = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
        val full = android.graphics.RectF(0f, 0f, w.toFloat(), h.toFloat())
        canvas.drawBitmap(blurred, null, full, smooth)
        val layer = canvas.saveLayer(full, null)
        canvas.drawBitmap(source, 0f, 0f, null)
        val cut = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
        }
        canvas.drawBitmap(maskBitmap, null, full, cut)
        canvas.restoreToCount(layer)
        blurred.recycle()
        maskBitmap.recycle()
        return result
    }

    /** One box-blur pass (horizontal then vertical) over ARGB pixels. */
    private fun blurArgb(px: IntArray, w: Int, h: Int, r: Int) {
        val tmp = IntArray(w * h)
        val win = 2 * r + 1
        for (y in 0 until h) {
            val row = y * w
            var sr = 0
            var sg = 0
            var sb = 0
            for (k in -r..r) {
                val p = px[row + k.coerceIn(0, w - 1)]
                sr += (p shr 16) and 255
                sg += (p shr 8) and 255
                sb += p and 255
            }
            for (x in 0 until w) {
                tmp[row + x] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val add = px[row + min(w - 1, x + r + 1)]
                val sub = px[row + max(0, x - r)]
                sr += ((add shr 16) and 255) - ((sub shr 16) and 255)
                sg += ((add shr 8) and 255) - ((sub shr 8) and 255)
                sb += (add and 255) - (sub and 255)
            }
        }
        for (x in 0 until w) {
            var sr = 0
            var sg = 0
            var sb = 0
            for (k in -r..r) {
                val p = tmp[k.coerceIn(0, h - 1) * w + x]
                sr += (p shr 16) and 255
                sg += (p shr 8) and 255
                sb += p and 255
            }
            for (y in 0 until h) {
                px[y * w + x] = (0xFF shl 24) or ((sr / win) shl 16) or ((sg / win) shl 8) or (sb / win)
                val add = tmp[min(h - 1, y + r + 1) * w + x]
                val sub = tmp[max(0, y - r) * w + x]
                sr += ((add shr 16) and 255) - ((sub shr 16) and 255)
                sg += ((add shr 8) and 255) - ((sub shr 8) and 255)
                sb += (add and 255) - (sub and 255)
            }
        }
    }
}
