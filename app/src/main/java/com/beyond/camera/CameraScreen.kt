package com.beyond.camera

import android.Manifest
import android.media.MediaActionSound
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.OrientationEventListener
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.FlashAuto
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlashlightOff
import androidx.compose.material.icons.filled.FlashlightOn
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material.icons.filled.HdrAuto
import androidx.compose.material.icons.filled.NightsStay
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.QrCode2
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.exifinterface.media.ExifInterface
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.Observer
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.beyond.camera.camera.BindConfig
import com.beyond.camera.camera.BracketPlan
import com.beyond.camera.camera.CameraEngine
import com.beyond.camera.camera.CameraMode
import com.beyond.camera.engine.EngineTuning
import com.beyond.camera.engine.ProcessingQueue
import com.beyond.camera.camera.PhotoProcessor
import com.beyond.camera.diagnostics.CaptureDiagnostics
import com.beyond.camera.diagnostics.PhotoTiming
import com.beyond.camera.camera.ProState
import com.beyond.camera.camera.Scene
import com.beyond.camera.camera.TimelapseRecorder
import com.beyond.camera.qr.QrDecoder
import com.beyond.camera.qr.QrHistory
import com.beyond.camera.qr.QrResult
import com.beyond.camera.qr.QrResultSheet
import com.beyond.camera.settings.AspectRatioOption
import com.beyond.camera.settings.HoldShutterAction
import com.beyond.camera.settings.VideoResolution
import com.beyond.camera.settings.VolumeKeyAction
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.hypot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Remembers the mode and lens while the app is open, across trips to Settings or the viewer. */
object Session {
    var mode: CameraMode? = null
    var front = false
}

private enum class FlashSetting(val mode: Int, val icon: ImageVector, val label: String) {
    OFF(ImageCapture.FLASH_MODE_OFF, Icons.Filled.FlashOff, "Flash off"),
    AUTO(ImageCapture.FLASH_MODE_AUTO, Icons.Filled.FlashAuto, "Flash auto"),
    ON(ImageCapture.FLASH_MODE_ON, Icons.Filled.FlashOn, "Flash on");

    fun next(): FlashSetting = entries[(ordinal + 1) % entries.size]
}

/** Things that must stay reachable from callbacks and clean-up, outside Compose state. */
@OptIn(ExperimentalCoroutinesApi::class)
private val photoEncoder = Dispatchers.Default.limitedParallelism(1)

@OptIn(ExperimentalCoroutinesApi::class)
private val photoStorage = Dispatchers.IO.limitedParallelism(2)

// Full-resolution stills fetched after instant saves; beyond this, rapid taps keep the instant photo.
private const val MAX_PENDING_STILLS = 6

// Full-resolution frames merged for a Photo in dim light.
private const val LOW_LIGHT_FRAMES = 4

// Frames combined for more detail when the camera has few pixels.
private const val LOW_RESOLUTION_FRAMES = 5

private class Still(val file: File, val rotation: Int)

/** Takes [count] full-resolution stills back to back into cache files. Keeps what it got if one fails. */
private suspend fun takeStills(context: Context, engine: CameraEngine, count: Int, into: MutableList<Still>) {
    try {
        repeat(count) {
            val frame = engine.capture()
            val file = MediaStoreSaver.tempFile(context, "jpg")
            var written = false
            try {
                withContext(Dispatchers.IO) { file.writeBytes(frame.jpeg) }
                into.add(Still(file, frame.rotation))
                written = true
            } finally {
                if (!written) file.delete()
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        // The first photo is saved separately; fewer extra frames still merge fine.
        CaptureDiagnostics.photoFinished(context, null, "", "full-resolution still failed: ${e.javaClass.simpleName}: ${e.message}")
    }
}

/** How much light a JPEG took in, from its EXIF: ISO x seconds, or 0 when it doesn't say. */
private fun exposureOf(exif: ExifInterface): Double =
    exif.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0) *
        exif.getAttributeInt(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, 0)

private fun exposureOf(file: File): Double = runCatching { exposureOf(ExifInterface(file)) }.getOrDefault(0.0)

private fun exposureOf(jpeg: ByteArray): Double =
    runCatching { exposureOf(ExifInterface(ByteArrayInputStream(jpeg))) }.getOrDefault(0.0)

/**
 * Adds the darker and brighter frames for HDR that [steps] asks for, and always returns the camera to its normal
 * exposure. [normal] is the normal frame's light (see [exposureOf]), so a frame that left the camera before the new
 * exposure reached the sensor (an older, buffered one) is noticed and taken again once.
 */
private suspend fun takeHdrStills(
    context: Context, engine: CameraEngine, steps: List<Float>, normal: Double, into: MutableList<Still>
) {
    try {
        for (stops in steps) {
            if (!engine.bracket(stops)) continue
            for (attempt in 0 until 2) {
                val before = into.size
                takeStills(context, engine, 1, into)
                val got = into.getOrNull(before) ?: break
                val light = withContext(Dispatchers.IO) { exposureOf(got.file) }
                if (BracketPlan.shifted(normal, light, stops)) break
                into.removeAt(before)
                got.file.delete()
                if (attempt == 0) delay(40)
            }
        }
    } finally {
        withContext(NonCancellable) { engine.bracket(0f) }
    }
}

private class Live {
    var recording: Recording? = null
    val timelapse = AtomicReference<TimelapseRecorder?>(null)
    var videoStopRequestedAt: Long? = null
    var lastPinchAt = 0L
    var zoomTarget = 1f
    var burstHeld = false
}

private fun clock(ms: Long): String {
    val total = ms / 1000
    return "%02d:%02d".format(total / 60, total % 60)
}

@Composable
fun CameraScreen(
    onOpenSettings: () -> Unit,
    onOpenViewer: () -> Unit,
    onOpenQrHistory: () -> Unit,
    onOpenQrCreate: () -> Unit
) {
    val context = LocalContext.current
    val app = context.applicationContext
    val settings = context.appSettings
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current
    val density = LocalDensity.current

    val engine = remember { CameraEngine(app) }
    val previewView = remember {
        PreviewView(context).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    // Loaded ahead of time: otherwise the first click comes late.
    val sound = remember {
        MediaActionSound().apply {
            for (name in listOf(
                MediaActionSound.SHUTTER_CLICK, MediaActionSound.START_VIDEO_RECORDING, MediaActionSound.STOP_VIDEO_RECORDING
            )) runCatching { load(name) }
        }
    }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val live = remember { Live() }
    val scanPaused = remember { AtomicBoolean(false) }
    val pendingStills = remember { AtomicInteger(0) }
    val lastScanAt = remember { AtomicLong(0L) }

    var mode by remember { mutableStateOf(Session.mode ?: CameraMode.PHOTO) }
    var front by remember { mutableStateOf(Session.front) }
    var flash by remember { mutableStateOf(FlashSetting.OFF) }
    var torch by remember { mutableStateOf(false) }
    var pro by remember { mutableStateOf(ProState()) }
    var showPanel by remember { mutableStateOf(false) }
    var operationBusy by remember { mutableStateOf(false) }
    var inFlight by remember { mutableIntStateOf(0) }
    var capturing by remember { mutableStateOf(false) }
    var mergeCapturing by remember { mutableStateOf(false) }
    var captureOrder by remember { mutableLongStateOf(0L) }
    var lastPhotoOrder by remember { mutableLongStateOf(0L) }
    var countdown by remember { mutableStateOf<Int?>(null) }
    var countJob by remember { mutableStateOf<Job?>(null) }
    var burstJob by remember { mutableStateOf<Job?>(null) }
    var burstCount by remember { mutableIntStateOf(0) }
    var isRecording by remember { mutableStateOf(false) }
    val canSwitchSession = !isRecording && !operationBusy && inFlight == 0
    engine.lensLocked = !canSwitchSession
    var recordedMs by remember { mutableLongStateOf(0L) }
    var tlFrames by remember { mutableIntStateOf(0) }
    var last by remember { mutableStateOf<MediaItem?>(null) }
    var flashTick by remember { mutableLongStateOf(0L) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }
    var focusTick by remember { mutableLongStateOf(0L) }
    var qrSheet by remember { mutableStateOf<QrResult?>(null) }
    var qrChip by remember { mutableStateOf<QrResult?>(null) }
    var chipTick by remember { mutableLongStateOf(0L) }
    var autoRecord by remember { mutableStateOf(false) }
    // The photo thumbnail was tapped while a photo was still being taken (its full-resolution and HDR frames need the
    // camera). The viewer opens the moment they are in; the finishing itself carries on in the background.
    var openViewerWhenDone by remember { mutableStateOf(false) }
    LaunchedEffect(openViewerWhenDone, inFlight) {
        if (openViewerWhenDone && inFlight == 0) {
            openViewerWhenDone = false
            onOpenViewer()
        }
    }

    val modeState = rememberUpdatedState(mode)

    // ---- Code scanning -------------------------------------------------------------------------
    val onQr = rememberUpdatedState<(QrResult) -> Unit> { result ->
        if (mode == CameraMode.SCAN) {
            if (qrSheet == null) {
                scanPaused.set(true)
                app.buzz()
                QrHistory.add(app, result)
                qrSheet = result
            }
        } else if (mode == CameraMode.PHOTO && qrSheet == null) {
            qrChip = result
            chipTick = SystemClock.elapsedRealtime()
        }
    }
    val analyzer = remember {
        ImageAnalysis.Analyzer { image ->
            try {
                if (modeState.value == CameraMode.TIMELAPSE) {
                    live.timelapse.get()?.onFrame(image)
                } else {
                    val now = SystemClock.elapsedRealtime()
                    if (!scanPaused.get() && now - lastScanAt.get() > 110) {
                        lastScanAt.set(now)
                        val found = QrDecoder.decode(image)
                        if (found != null) mainHandler.post { onQr.value(found) }
                    }
                }
            } catch (t: Throwable) {
                // A bad frame must never take the camera down.
            } finally {
                image.close()
            }
        }
    }
    LaunchedEffect(chipTick) {
        if (chipTick != 0L) {
            delay(3000)
            qrChip = null
        }
    }
    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            scope.launch {
                operationBusy = true
                val found = withContext(Dispatchers.IO) { QrDecoder.decode(app, uri) }
                operationBusy = false
                if (found != null) {
                    scanPaused.set(true)
                    QrHistory.add(app, found)
                    qrSheet = found
                } else {
                    app.toast("No QR code or barcode found in that picture")
                }
            }
        }
    }

    // ---- Camera session ------------------------------------------------------------------------
    val ratio = when {
        mode == CameraMode.SCAN -> AspectRatioOption.FULL
        mode.isVideo -> if (settings.aspectRatio == AspectRatioOption.FULL) AspectRatioOption.FULL else AspectRatioOption.R9_16
        else -> settings.aspectRatio
    }
    val wide = ratio == AspectRatioOption.R9_16 || ratio == AspectRatioOption.FULL

    // While the camera restarts for another mode or lens, the last picture stays on screen and fades into the new
    // live view, instead of the preview going black.
    var frozen by remember { mutableStateOf<ImageBitmap?>(null) }
    val veil = remember { Animatable(0f) }
    var streaming by remember { mutableStateOf(false) }
    DisposableEffect(previewView, owner) {
        val watch = Observer<PreviewView.StreamState> { streaming = it == PreviewView.StreamState.STREAMING }
        previewView.previewStreamState.observe(owner, watch)
        onDispose { previewView.previewStreamState.removeObserver(watch) }
    }

    LaunchedEffect(
        mode, front, wide, settings.videoResolution, settings.pictureQuality, settings.scanQrInPhoto, engine.useWideLens,
        settings.hdr && mode == CameraMode.PHOTO
    ) {
        if (streaming) {
            frozen = runCatching { previewView.bitmap?.asImageBitmap() }.getOrNull()
            if (frozen != null) veil.snapTo(1f)
        }
        torch = false
        engine.bind(
            owner,
            previewView,
            BindConfig(
                mode = mode,
                front = front,
                wide = wide,
                jpegQuality = settings.pictureQuality.jpeg,
                videoRes = settings.videoResolution,
                scanInPhoto = settings.scanQrInPhoto,
                hdr = settings.hdr
            ),
            analyzer
        )
        engine.setFlashMode(flash.mode)
        engine.applyControls(if (mode == CameraMode.PRO) pro else null, settings.antiBanding)
        live.zoomTarget = engine.zoomRatio
        if (frozen != null) {
            // The old session's stream stops first (if it hasn't already), then the new one starts.
            withTimeoutOrNull(300) { snapshotFlow { streaming }.first { !it } }
            withTimeoutOrNull(1_500) { snapshotFlow { streaming }.first { it } }
            veil.animateTo(0f, tween(durationMillis = 220))
            frozen = null
        }
    }
    LaunchedEffect(pro, settings.antiBanding) {
        if (engine.bound) engine.applyControls(if (mode == CameraMode.PRO) pro else null, settings.antiBanding)
    }
    LaunchedEffect(flash) { engine.setFlashMode(flash.mode) }
    LaunchedEffect(engine.zoomRatio) {
        if (SystemClock.elapsedRealtime() - live.lastPinchAt > 400) live.zoomTarget = engine.zoomRatio
    }
    LaunchedEffect(Unit) {
        val latest = withContext(Dispatchers.IO) { MediaStoreSaver.latest(app) }
        if (last == null) last = latest
    }
    DisposableEffect(Unit) {
        view.keepScreenOn = true
        onDispose {
            view.keepScreenOn = false
            runCatching { live.recording?.stop() }
            live.timelapse.getAndSet(null)?.let { recorder -> Thread { recorder.finish() }.start() }
            engine.release()
            runCatching { sound.release() }
        }
    }

    DisposableEffect(owner) {
        val turn = object : OrientationEventListener(context) {
            override fun onOrientationChanged(degrees: Int) = engine.turned(degrees)
        }
        val watcher = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) turn.enable() else if (event == Lifecycle.Event.ON_STOP) turn.disable()
        }
        owner.lifecycle.addObserver(watcher)
        onDispose {
            owner.lifecycle.removeObserver(watcher)
            turn.disable()
        }
    }

    // ---- Actions -------------------------------------------------------------------------------
    fun playSound(name: Int) {
        if (settings.shutterSound) runCatching { sound.play(name) }
    }

    suspend fun capturePhoto(originalOnly: Boolean = false): Boolean {
        if (!engine.photoReady || operationBusy) return false
        val captureStarted = SystemClock.elapsedRealtime()
        // Photo, Pro and Portrait save an instant frame at the tap, then swap in the full-resolution still.
        // Flash, Night and the phone maker's extensions take the full still directly.
        val instant = flash == FlashSetting.OFF && !engine.usingExtension &&
            (mode == CameraMode.PHOTO || mode == CameraMode.PRO || mode == CameraMode.PORTRAIT)
        val snapshot = if (instant) engine.photoSnapshot() else null
        val still = snapshot == null
        // Scene-aware Photo: in dim light, merge extra full-resolution shots in the background (no waiting);
        // in high-contrast light, take real HDR frames. A manual HDR choice always wins.
        val smartPhoto = mode == CameraMode.PHOTO && settings.smartProcessing && !settings.hdr && !originalOnly
        val autoNight = smartPhoto && flash == FlashSetting.OFF && engine.scene == Scene.LOW_LIGHT
        val autoHdr = smartPhoto && engine.scene == Scene.HIGH_CONTRAST
        // HDR adds a darker and/or a brighter frame (only those the scene needs). The next photo waits for the normal
        // exposure to come back, a few frames when the sensor is set directly. With the phone maker's HDR switched on,
        // the camera does all of it itself and [canBracket] is false.
        val bracket = (settings.hdr || autoHdr) && mode == CameraMode.PHOTO && flash == FlashSetting.OFF &&
            !originalOnly && engine.canBracket
        val hdrSteps = if (bracket) engine.toneShares().let { (clipped, shadows) -> BracketPlan.steps(clipped, shadows) } else emptyList()
        if (capturing && (still || bracket || mergeCapturing)) return false
        playSound(MediaActionSound.SHUTTER_CLICK)
        flashTick = System.nanoTime()

        val capturedAt = System.currentTimeMillis()
        val photoName = CaptureNames.photo(capturedAt)
        val captureMode = mode.name
        val order = ++captureOrder
        val saveLocation = settings.saveLocation
        val jpegQuality = settings.pictureQuality.jpeg
        val night = mode == CameraMode.NIGHT && !engine.usingExtension
        val photoFrames = when {
            autoNight -> LOW_LIGHT_FRAMES
            smartPhoto && !autoHdr && flash == FlashSetting.OFF && engine.lowResolution -> LOW_RESOLUTION_FRAMES
            else -> 1
        }
        val edit = if (originalOnly || engine.usingExtension || mode == CameraMode.PRO) {
            null
        } else {
            val enhance = when {
                night -> EngineTuning.night
                mode == CameraMode.PORTRAIT -> EngineTuning.portrait.takeIf { settings.smartProcessing }
                mode == CameraMode.PHOTO && settings.hdr -> EngineTuning.hdr
                autoNight -> EngineTuning.lowLight
                autoHdr -> EngineTuning.hdr
                mode == CameraMode.PHOTO && settings.enhancedZoom && engine.zoomRatio >= 1.95f -> EngineTuning.zoom
                settings.smartProcessing -> EngineTuning.photo
                else -> null
            }
            PhotoProcessor.Edit(
                quality = jpegQuality,
                enhance = enhance,
                portrait = mode == CameraMode.PORTRAIT,
                square = settings.aspectRatio == AspectRatioOption.R1_1,
                stampAt = capturedAt.takeIf { settings.timestamp }
            ).takeIf { it.needed }
        }

        val mergeNight = night && !originalOnly
        val merging = mergeNight || bracket
        if (still || merging) {
            capturing = true
            mergeCapturing = merging
        }
        inFlight++
        ProcessingQueue.captureStarted()
        val stills = mutableListOf<Still>()
        var stillsJob: Job? = null
        var queued = false
        try {
            // The instant save uses a preview-sized frame (about 3 MP); the sensor's full-resolution still replaces
            // it in the background. Ask for it right at the tap: people lower the phone within half a second, so a
            // still taken after encoding and saving is often blurred. Burst shots stay instant.
            if (snapshot != null && !originalOnly) {
                if (pendingStills.incrementAndGet() <= MAX_PENDING_STILLS) {
                    stillsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        try {
                            takeStills(app, engine, photoFrames, stills)
                            if (bracket && stills.isNotEmpty()) {
                                val normal = withContext(Dispatchers.IO) { exposureOf(stills.first().file) }
                                takeHdrStills(app, engine, hdrSteps, normal, stills)
                            }
                        } finally {
                            pendingStills.decrementAndGet()
                        }
                    }
                } else {
                    pendingStills.decrementAndGet()
                }
            }
            val nightFrames = if (mergeNight) engine.beginNight(flash == FlashSetting.OFF) else 1
            var frameStarted = SystemClock.elapsedRealtime()
            val frameDispatched = frameStarted
            val frame = when {
                snapshot != null -> withContext(photoEncoder) {
                    frameStarted = SystemClock.elapsedRealtime()
                    snapshot.encode(jpegQuality)
                }
                else -> {
                    try {
                        engine.capture()
                    } finally {
                        if (!merging) capturing = false
                    }
                }
            }
            val frameFinished = SystemClock.elapsedRealtime()
            // Without an instant frame, the first still is the photo; the rest of the merge follows at once,
            // while that first one is being saved.
            val moreFrames = if (mergeNight) nightFrames - 1 else if (still) photoFrames - 1 else 0
            if (moreFrames > 0 || (still && bracket)) {
                stillsJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    if (bracket) {
                        takeHdrStills(app, engine, hdrSteps, withContext(Dispatchers.Default) { exposureOf(frame.jpeg) }, stills)
                    } else {
                        takeStills(app, engine, moreFrames, stills)
                    }
                }
            }
            val (uri, location) = withContext(photoStorage) {
                val writeStarted = SystemClock.elapsedRealtime()
                val location = if (saveLocation) LocationHelper.lastKnown(app) else null
                val uri = PhotoProcessor.saveOriginal(app, frame, location, snapshot != null, photoName)
                if (uri != null) {
                    val written = SystemClock.elapsedRealtime()
                    val timing = PhotoTiming(
                        totalMs = written - captureStarted,
                        frameMs = frameFinished - frameStarted,
                        saveMs = written - writeStarted,
                        queueMs = frameStarted - frameDispatched + writeStarted - frameFinished
                    )
                    CaptureDiagnostics.photo(app, frame.jpeg, frame.rotation, captureMode,
                        timing, snapshot?.ageMs, snapshot?.earlier == true)
                }
                uri to location
            }
            if (uri == null) {
                app.toast("Couldn't save the photo")
                return false
            }
            if (order > lastPhotoOrder) {
                lastPhotoOrder = order
                last = MediaItem(uri, false)
            }

            stillsJob?.join()
            val fullRes = if (snapshot != null) stills.firstOrNull() else null
            if (snapshot != null && !originalOnly && fullRes == null) {
                CaptureDiagnostics.photoFinished(app, uri, captureMode,
                    if (stillsJob == null) "no full-resolution still: $MAX_PENDING_STILLS still pending" else "no full-resolution still came")
            }
            if (edit == null && fullRes == null) return true
            val extraFrames = stills.filter { it !== fullRes }.map { it.file }
            ProcessingQueue.submit(app, uri, fullRes?.rotation ?: frame.rotation, edit, location, extraFrames,
                fullRes?.file, frame.rotation, captureMode)
            queued = true
            return true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            app.toast("Couldn't take the photo")
            return false
        } finally {
            if (!queued) {
                stillsJob?.cancel()
                stills.forEach { it.file.delete() }
            }
            ProcessingQueue.captureFinished()
            if (mergeNight) engine.endNight()
            if (merging) {
                capturing = false
                mergeCapturing = false
            }
            inFlight--
        }
    }

    fun shoot(delaySeconds: Int) {
        if (!engine.photoReady || operationBusy) return
        if (delaySeconds == 0) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) { capturePhoto() }
            return
        }
        countJob?.cancel()
        countJob = scope.launch {
            for (i in delaySeconds downTo 1) {
                countdown = i
                delay(1000)
            }
            countdown = null
            countJob = null
            capturePhoto()
        }
    }

    fun startVideo() {
        val recordingMode = mode.name
        val startRequestedAt = SystemClock.elapsedRealtime()
        live.videoStopRequestedAt = null
        val withAudio = app.hasPermission(Manifest.permission.RECORD_AUDIO)
        if (!withAudio) app.toast("Recording without sound (microphone not allowed)")
        val location = if (settings.saveLocation) LocationHelper.lastKnown(app) else null
        recordedMs = 0L
        val started = engine.startRecording(withAudio, location) { event ->
            when (event) {
                is VideoRecordEvent.Start -> CaptureDiagnostics.video(
                    app, "$recordingMode / recording started", 0,
                    startMs = SystemClock.elapsedRealtime() - startRequestedAt
                )
                is VideoRecordEvent.Status -> {
                    recordedMs = TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos)
                    if (modeState.value == CameraMode.CLIP && recordedMs >= settings.shortVideoSeconds * 1000L) {
                        if (live.videoStopRequestedAt == null) {
                            live.videoStopRequestedAt = SystemClock.elapsedRealtime()
                            live.recording?.stop()
                        }
                    }
                }

                is VideoRecordEvent.Finalize -> {
                    val result = if (event.hasError()) "error ${event.error}" else "saved"
                    CaptureDiagnostics.video(app, "$recordingMode / $result",
                        TimeUnit.NANOSECONDS.toMillis(event.recordingStats.recordedDurationNanos),
                        finishMs = live.videoStopRequestedAt?.let { SystemClock.elapsedRealtime() - it })
                    live.videoStopRequestedAt = null
                    live.recording = null
                    isRecording = false
                    playSound(MediaActionSound.STOP_VIDEO_RECORDING)
                    if (event.hasError()) {
                        app.toast("The video couldn't be saved")
                    } else {
                        last = MediaItem(event.outputResults.outputUri, true)
                    }
                }
            }
        }
        live.recording = started
        if (started == null) CaptureDiagnostics.video(app, "${mode.name} / start failed", 0)
        isRecording = started != null
    }

    fun toggleVideo() {
        val current = live.recording
        if (current != null) {
            if (live.videoStopRequestedAt != null) return
            live.videoStopRequestedAt = SystemClock.elapsedRealtime()
            CaptureDiagnostics.video(app, "${mode.name} / stop requested", recordedMs)
            current.stop()
            return
        }
        if (!engine.videoReady || operationBusy) return
        if (!settings.shutterSound) return startVideo()
        playSound(MediaActionSound.START_VIDEO_RECORDING)
        operationBusy = true
        scope.launch {
            // Keeps the start sound out of the video.
            // shortcut: a fixed wait, as MediaActionSound can't say when it's over; raise it if a phone records the sound.
            delay(400)
            operationBusy = false
            if (engine.videoReady && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) startVideo()
        }
    }

    fun toggleTimelapse() {
        val running = live.timelapse.getAndSet(null)
        if (running != null) {
            val stopRequestedAt = SystemClock.elapsedRealtime()
            playSound(MediaActionSound.STOP_VIDEO_RECORDING)
            isRecording = false
            operationBusy = true
            scope.launch {
                val uri = withContext(Dispatchers.IO) { running.finish() }
                operationBusy = false
                CaptureDiagnostics.video(
                    app, if (uri != null) "Time-lapse / saved" else "Time-lapse / save failed",
                    running.frameCount * 1000L / 30,
                    finishMs = SystemClock.elapsedRealtime() - stopRequestedAt
                )
                if (uri != null) last = MediaItem(uri, true) else app.toast("Too short: keep recording a little longer")
            }
        } else if (engine.bound && !operationBusy) {
            playSound(MediaActionSound.START_VIDEO_RECORDING)
            tlFrames = 0
            live.timelapse.set(
                TimelapseRecorder(app, settings.timelapseIntervalMs.toLong()) { count ->
                    mainHandler.post { tlFrames = count }
                }
            )
            isRecording = true
            CaptureDiagnostics.video(app, "Time-lapse / recording started", 0)
        }
    }

    fun selectMode(target: CameraMode) {
        if (isRecording || operationBusy || inFlight != 0 || target == mode) return
        countJob?.cancel()
        countdown = null
        engine.useMainLens()
        mode = target
        Session.mode = target
        showPanel = false
        qrChip = null
        scanPaused.set(false)
    }

    fun onShutterTap() {
        when {
            countJob?.isActive == true -> {
                countJob?.cancel()
                countdown = null
            }

            mode == CameraMode.VIDEO || mode == CameraMode.CLIP || mode == CameraMode.DUAL -> toggleVideo()
            mode == CameraMode.TIMELAPSE -> toggleTimelapse()
            mode == CameraMode.SCAN -> Unit
            else -> shoot(settings.timerSeconds)
        }
    }

    fun onShutterHold() {
        if (mode.isVideo || mode == CameraMode.SCAN || operationBusy) return
        when (settings.holdShutter) {
            HoldShutterAction.RECORD_VIDEO -> {
                if (inFlight != 0) return
                app.buzz()
                autoRecord = true
                selectMode(CameraMode.VIDEO)
            }

            HoldShutterAction.BURST -> {
                if (!engine.photoReady || capturing || burstJob?.isActive == true) return
                countJob?.cancel()
                countdown = null
                app.buzz()
                live.burstHeld = true
                burstJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        while (live.burstHeld && burstCount < 300) {
                            if (!capturePhoto(originalOnly = true)) break
                            burstCount++
                        }
                    } finally {
                        live.burstHeld = false
                        burstCount = 0
                    }
                }
            }

            HoldShutterAction.OFF -> Unit
        }
    }

    fun onShutterRelease() {
        live.burstHeld = false
    }

    // Hold-to-record: start as soon as the video session is ready.
    // A remembered "Dual" mode on a phone that can't run both cameras falls back to normal video.
    LaunchedEffect(mode, engine.error, engine.dualSupported) {
        if (mode == CameraMode.DUAL && engine.error != null && !engine.dualSupported) selectMode(CameraMode.VIDEO)
    }

    LaunchedEffect(autoRecord, engine.videoReady) {
        if (autoRecord && engine.videoReady && mode == CameraMode.VIDEO) {
            autoRecord = false
            if (live.recording == null) toggleVideo()
        }
    }

    val onVolumePress = rememberUpdatedState<(Int) -> Unit> { key ->
        val up = key == KeyEvent.KEYCODE_VOLUME_UP
        when (settings.volumeKeys) {
            VolumeKeyAction.SHUTTER -> onShutterTap()
            VolumeKeyAction.COUNTDOWN -> {
                if (mode.isVideo || mode == CameraMode.SCAN) {
                    onShutterTap()
                } else {
                    shoot(if (settings.timerSeconds > 0) settings.timerSeconds else 3)
                }
            }
            VolumeKeyAction.ZOOM -> engine.setZoom(engine.zoomRatio * if (up) 1.25f else 0.8f)
            VolumeKeyAction.VOLUME -> Unit
        }
    }
    DisposableEffect(Unit) {
        val callback: (Int) -> Unit = { onVolumePress.value(it) }
        VolumeKeyEvents.onPress = callback
        onDispose {
            if (VolumeKeyEvents.onPress === callback) VolumeKeyEvents.onPress = null
        }
    }

    val onPreviewTap = rememberUpdatedState<(Offset) -> Unit> { position ->
        val previous = focusPoint
        val near = previous != null && hypot(position.x - previous.x, position.y - previous.y) < with(density) { 60.dp.toPx() }
        if (settings.focusAndShoot && near && !mode.isVideo && mode != CameraMode.SCAN) {
            onShutterTap()
        } else {
            engine.focusAt(previewView, position.x, position.y)
            focusPoint = position
            focusTick = System.nanoTime()
        }
        showPanel = false
    }

    // ---- Layout --------------------------------------------------------------------------------
    val statusTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    val previewModifier = when (ratio) {
        AspectRatioOption.FULL -> Modifier.fillMaxSize()
        AspectRatioOption.R9_16 -> Modifier
            .fillMaxWidth()
            .aspectRatio(9f / 16f)

        AspectRatioOption.R3_4 -> Modifier
            .padding(top = statusTop + 62.dp)
            .fillMaxWidth()
            .aspectRatio(3f / 4f)

        AspectRatioOption.R1_1 -> Modifier
            .padding(top = statusTop + 110.dp)
            .fillMaxWidth()
            .aspectRatio(1f)
    }
    val photoMode = !mode.isVideo && mode != CameraMode.SCAN

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        Box(previewModifier.clipToBounds()) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            frozen?.let { picture ->
                Image(
                    bitmap = picture,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize().graphicsLayer { alpha = veil.value }
                )
            }
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) { detectTapGestures { onPreviewTap.value(it) } }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, _, zoom, _ ->
                            if (zoom != 1f) {
                                live.lastPinchAt = SystemClock.elapsedRealtime()
                                live.zoomTarget = (live.zoomTarget * zoom).coerceIn(engine.minZoom, engine.maxZoom)
                                engine.setZoom(live.zoomTarget)
                            }
                        }
                    }
            )
            if (settings.gridlines && mode != CameraMode.SCAN) GridOverlay()
            if (mode == CameraMode.SCAN) ScanFrame()
            focusPoint?.let { point -> FocusRing(point, focusTick) { focusPoint = null } }
            ShutterFlash(flashTick)
            countdown?.let { seconds ->
                Text(
                    seconds.toString(),
                    color = Color.White,
                    fontSize = 120.sp,
                    fontWeight = FontWeight.Light,
                    modifier = Modifier.align(Alignment.Center)
                )
            }
            if (mode == CameraMode.PRO) {
                Box(Modifier.align(Alignment.BottomCenter)) {
                    ProPanel(engine.proCaps, pro) { pro = it }
                }
            }
        }

        // Top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (engine.hasFlash) {
                if (photoMode) {
                    CircleIcon(flash.icon, flash.label, active = flash != FlashSetting.OFF) { flash = flash.next() }
                } else {
                    CircleIcon(
                        if (torch) Icons.Filled.FlashlightOn else Icons.Filled.FlashlightOff,
                        if (torch) "Light on" else "Light off",
                        active = torch
                    ) {
                        torch = !torch
                        engine.setTorch(torch)
                    }
                }
            }
            if (mode == CameraMode.PHOTO) {
                TextPill("HDR", settings.hdr) { if (inFlight == 0) settings.hdr = !settings.hdr }
                // Quiet indicator of what Smart processing will do for the current light. Icon only.
                if (settings.smartProcessing && !settings.hdr) {
                    when (engine.scene) {
                        Scene.LOW_LIGHT -> SceneBadge(Icons.Filled.NightsStay, "Low light: extra shots are merged")
                        Scene.HIGH_CONTRAST -> SceneBadge(Icons.Filled.HdrAuto, "High contrast: HDR on")
                        Scene.NORMAL -> Unit
                    }
                }
            }
            if (photoMode && settings.timerSeconds > 0) TextPill("${settings.timerSeconds}s", false)
            Spacer(Modifier.weight(1f))
            if (mode == CameraMode.SCAN) {
                CircleIcon(Icons.Filled.Image, "Scan a picture from your phone") { pickImage.launch("image/*") }
                CircleIcon(Icons.Filled.History, "Scan history", onClick = onOpenQrHistory)
                CircleIcon(Icons.Filled.QrCode2, "Create a QR code", onClick = onOpenQrCreate)
            } else {
                CircleIcon(Icons.Filled.Tune, "Quick options", active = showPanel, enabled = !isRecording) {
                    showPanel = !showPanel
                }
            }
            CircleIcon(Icons.Filled.Settings, "Settings", enabled = canSwitchSession, onClick = { if (inFlight == 0) onOpenSettings() })
        }

        // Recording and scan status
        Column(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .statusBarsPadding()
                .padding(top = 64.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (isRecording) {
                val text = when (mode) {
                    CameraMode.TIMELAPSE -> "$tlFrames frames  ·  ${"%.1f".format(tlFrames / 30f)}s video"
                    CameraMode.CLIP -> "${clock(recordedMs)} / ${clock(settings.shortVideoSeconds * 1000L)}"
                    else -> clock(recordedMs)
                }
                StatusPill(text, dot = true)
            }
            if (mode == CameraMode.SCAN && qrSheet == null) StatusPill("Point at a QR code or barcode", dot = false)
            engine.error?.let { StatusPill("Camera problem: $it", dot = false) }
        }

        // Bottom controls
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            qrChip?.let { chip ->
                Text(
                    text = "Code found: ${chip.text}",
                    color = Color.White,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .padding(horizontal = 40.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Ui.Accent)
                        .clickable {
                            scanPaused.set(true)
                            QrHistory.add(app, chip)
                            qrSheet = chip
                            qrChip = null
                        }
                        .padding(horizontal = 16.dp, vertical = 9.dp)
                )
                Spacer(Modifier.height(10.dp))
            }

            if (showPanel) {
                QuickPanel(mode, settings) { if (inFlight == 0) settings.aspectRatio = it }
                Spacer(Modifier.height(10.dp))
            } else if (mode != CameraMode.SCAN) {
                ZoomBar(engine.zoomRatio, engine.minZoom, engine.maxZoom) {
                    live.zoomTarget = it
                    engine.setZoom(it)
                }
                Spacer(Modifier.height(10.dp))
            }

            // "Dual" (front + back video) only appears on phones that can run both cameras at once.
            val modes = remember(engine.dualSupported) {
                CameraMode.entries.filter { it != CameraMode.DUAL || engine.dualSupported }
            }
            ModeStrip(mode, enabled = canSwitchSession, modes = modes) { selectMode(it) }
            Spacer(Modifier.height(14.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 34.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Thumb(last, waiting = openViewerWhenDone, onClick = {
                    val free = !isRecording && !operationBusy
                    if (free && inFlight != 0) openViewerWhenDone = true
                    if (free && inFlight == 0) onOpenViewer()
                })

                if (mode == CameraMode.SCAN) {
                    Text(
                        "Scan from picture",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(50))
                            .background(Ui.Accent)
                            .clickable { pickImage.launch("image/*") }
                            .padding(horizontal = 22.dp, vertical = 16.dp)
                    )
                } else {
                    ShutterButton(
                        video = mode.isVideo,
                        recording = isRecording,
                        progress = if (mode == CameraMode.CLIP && isRecording) {
                            recordedMs / (settings.shortVideoSeconds * 1000f)
                        } else {
                            null
                        },
                        spinning = mergeCapturing,
                        burstCount = burstCount,
                        enabled = if (photoMode) engine.photoReady else engine.bound && !operationBusy,
                        busy = photoMode && capturing && !live.burstHeld,
                        onTap = { onShutterTap() },
                        onLongPress = { onShutterHold() },
                        onRelease = { onShutterRelease() }
                    )
                }

                if (engine.canSwitch) {
                    CircleIcon(Icons.Filled.Cameraswitch, "Switch camera", enabled = canSwitchSession) {
                        if (inFlight != 0) return@CircleIcon
                        engine.useMainLens()
                        front = !front
                        Session.front = front
                    }
                } else {
                    Spacer(Modifier.size(42.dp))
                }
            }
        }

        qrSheet?.let { result ->
            QrResultSheet(result) {
                qrSheet = null
                scanPaused.set(false)
            }
        }
    }
}

/** Small teal icon showing what Smart processing is doing for the current light. Not clickable. */
@Composable
private fun SceneBadge(icon: ImageVector, description: String) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(Ui.Chip),
        contentAlignment = Alignment.Center
    ) {
        androidx.compose.material3.Icon(
            imageVector = icon,
            contentDescription = description,
            tint = Ui.Accent,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun StatusPill(text: String, dot: Boolean) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color.Black.copy(alpha = 0.55f))
            .padding(horizontal = 14.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (dot) {
            Box(
                Modifier
                    .size(9.dp)
                    .clip(CircleShape)
                    .background(Ui.Record)
            )
            Spacer(Modifier.width(8.dp))
        }
        Text(text, color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

/** Options that change often, shown just above the mode strip. */
@Composable
private fun QuickPanel(
    mode: CameraMode,
    settings: com.beyond.camera.settings.AppSettings,
    onShape: (AspectRatioOption) -> Unit
) {
    Column(
        modifier = Modifier
            .padding(horizontal = 14.dp)
            .fillMaxWidth()
            .clip(RoundedCornerShape(22.dp))
            .background(Ui.Panel)
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        when {
            mode == CameraMode.TIMELAPSE -> {
                PanelLabel("Take one frame every")
                Segmented(
                    options = listOf(500, 1000, 2000, 5000),
                    selected = settings.timelapseIntervalMs,
                    label = { if (it < 1000) "0.5s" else "${it / 1000}s" },
                    sub = { "${it * 30 / 1000}x speed" }
                ) { settings.timelapseIntervalMs = it }
            }

            mode.isVideo -> {
                PanelLabel("Video quality")
                Segmented(
                    options = VideoResolution.entries,
                    selected = settings.videoResolution,
                    label = { it.label },
                    sub = { it.sub }
                ) { settings.videoResolution = it }
                if (mode == CameraMode.CLIP) {
                    PanelLabel("Clip length")
                    Segmented(
                        options = listOf(10, 15, 30, 60),
                        selected = settings.shortVideoSeconds,
                        label = { "${it}s" }
                    ) { settings.shortVideoSeconds = it }
                }
            }

            else -> {
                PanelLabel("Shape")
                Segmented(
                    options = AspectRatioOption.entries,
                    selected = settings.aspectRatio,
                    label = { it.label }
                ) { onShape(it) }
                PanelLabel("Timer")
                Segmented(
                    options = listOf(0, 3, 5, 10),
                    selected = settings.timerSeconds,
                    label = { if (it == 0) "Off" else "${it}s" }
                ) { settings.timerSeconds = it }
            }
        }
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            CircleIcon(Icons.Filled.GridOn, "Grid lines", active = settings.gridlines) {
                settings.gridlines = !settings.gridlines
            }
            Text("Grid lines", color = Color.White, fontSize = 13.sp)
        }
    }
}
