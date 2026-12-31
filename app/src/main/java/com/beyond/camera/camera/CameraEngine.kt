package com.beyond.camera.camera

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.os.Handler
import android.os.Looper
import android.location.Location
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.camera.camera2.interop.Camera2CameraControl
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.CaptureRequestOptions
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.AspectRatio
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CompositionSettings
import androidx.camera.core.ConcurrentCamera
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.UseCaseGroup
import androidx.camera.core.ZoomState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.MediaStoreOutputOptions
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.Recording
import androidx.camera.video.VideoCapture
import androidx.camera.video.VideoRecordEvent
import androidx.camera.view.PreviewView
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LiveData
import androidx.lifecycle.Observer
import com.beyond.camera.MediaStoreSaver
import com.beyond.camera.await
import com.beyond.camera.engine.BurstEngine
import com.beyond.camera.settings.AntiBanding
import com.beyond.camera.settings.VideoResolution
import com.google.common.util.concurrent.ListenableFuture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/** Owns the CameraX session: binds the right use cases for each mode and exposes capture controls. */
@SuppressLint("UnsafeOptInUsageError")
@androidx.annotation.OptIn(markerClass = [ExperimentalCamera2Interop::class])
class CameraEngine(private val context: Context) {
    private val mainExecutor: Executor = ContextCompat.getMainExecutor(context)
    val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()
    private val captureExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var provider: ProcessCameraProvider? = null
    private var extensions: ExtensionsManager? = null
    private var zoomLiveData: LiveData<ZoomState>? = null
    private val zoomObserver = Observer<ZoomState> { z ->
        // Zoom is always told relative to the main lens, so 1x means the same on a separate wide lens.
        zoomRatio = z.zoomRatio * lensZoom
        minZoom = if (useWideLens) z.minZoomRatio * lensZoom else wideLensZoom ?: z.minZoomRatio
        if (!useWideLens) maxZoom = z.maxZoomRatio
    }

    /** Whether the wide lens is wanted. Changing it needs a new [bind]. */
    var useWideLens by mutableStateOf(false)
        private set

    /** Zoom of a wide lens that is a camera of its own, or null when there is none. */
    private var wideLensZoom: Float? = null
    private var lensZoom = 1f
    private var zoomAfterBind: Float? = null

    /** Set while a photo or video is being taken: the lens can't change then. */
    var lensLocked = false

    /** Photos from this camera have few pixels, so several frames are combined to show more detail. */
    var lowResolution by mutableStateOf(false)
        private set

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var photoFrames: PhotoFrames? = null
    private var uprightAnalysis: ImageAnalysis? = null
    private var rotation = Surface.ROTATION_0
    private var dual = false
    private var videoCapture: VideoCapture<Recorder>? = null

    var zoomRatio by mutableFloatStateOf(1f)
        private set
    var minZoom by mutableFloatStateOf(1f)
        private set
    var maxZoom by mutableFloatStateOf(1f)
        private set
    var hasFlash by mutableStateOf(false)
        private set
    var canSwitch by mutableStateOf(false)
        private set

    /** True when this phone can run the front and back cameras at the same time (Android 11+). */
    var dualSupported by mutableStateOf(false)
        private set
    var bound by mutableStateOf(false)
        private set

    /** True when the phone maker's own HDR / Night / Bokeh processing is active for this session. */
    var usingExtension by mutableStateOf(false)
        private set
    var stabilized by mutableStateOf(false)
        private set
    var videoReady by mutableStateOf(false)
        private set
    var photoReady by mutableStateOf(false)
        private set
    internal fun photoSnapshot(): PhotoFrames.Snapshot? =
        photoFrames?.snapshot(SystemClock.elapsedRealtimeNanos())
    var proCaps by mutableStateOf<ProCaps?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set

    // ---- Scene awareness ------------------------------------------------------------------------
    // The live view reports how hard the camera is working (ISO, exposure time) and how much of the
    // frame is blown out or crushed. Capture uses this to pick low-light merging or HDR automatically.

    /** Current scene, updated a few times a second with hysteresis so it doesn't flicker. */
    var scene by mutableStateOf(Scene.NORMAL)
        private set

    @Volatile private var liveIso = 0
    @Volatile private var liveExposureNs = 0L
    @Volatile private var liveClipped = 0f
    @Volatile private var liveShadows = 0f
    @Volatile private var sceneCheckedAt = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    /** AE frame-rate range that lets exposure lengthen in the dark, but not so far that hands blur it. */
    private var lowLightFps: Range<Int>? = null

    // Last settled auto-exposure reading (never a manual one), used to plan the Night exposure.
    @Volatile private var meteredIso = 0
    @Volatile private var meteredNs = 0L
    private var opticalStabilization = false
    private var nightPlan: NightExposure.Plan? = null
    private var bracketPlan: BracketPlan.Exposure? = null
    private var controlsPro: ProState? = null
    private var controlsAntiBanding = AntiBanding.AUTO

    private val sceneCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { liveIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { liveExposureNs = it }
            noteMetering(result)
            updateScene()
        }
    }

    private fun noteMetering(result: TotalCaptureResult) {
        if (result.get(CaptureResult.CONTROL_AE_MODE) == CameraMetadata.CONTROL_AE_MODE_OFF) return
        val settled = when (result.get(CaptureResult.CONTROL_AE_STATE)) {
            null, CameraMetadata.CONTROL_AE_STATE_CONVERGED, CameraMetadata.CONTROL_AE_STATE_LOCKED,
            CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED -> true
            else -> false
        }
        if (!settled) return
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
        val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
        val boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
        meteredIso = (iso.toLong() * boost / 100).toInt()
        meteredNs = exposure
    }

    private fun noteTones(quality: FrameQuality) {
        liveClipped = quality.clippedShare()
        liveShadows = quality.shadowShare()
        updateScene()
    }

    private fun updateScene() {
        val now = SystemClock.elapsedRealtime()
        if (now - sceneCheckedAt < 400) return
        sceneCheckedAt = now
        val iso = liveIso
        val exposure = liveExposureNs
        val current = scene
        val dark = if (current == Scene.LOW_LIGHT) {
            iso >= 600 || exposure >= 30_000_000L
        } else {
            iso >= 800 || exposure >= 40_000_000L
        }
        val contrast = if (current == Scene.HIGH_CONTRAST) {
            liveClipped >= 0.01f && liveShadows >= 0.05f
        } else {
            liveClipped >= 0.02f && liveShadows >= 0.08f
        }
        val next = when {
            dark -> Scene.LOW_LIGHT
            contrast -> Scene.HIGH_CONTRAST
            else -> Scene.NORMAL
        }
        if (next != current) mainHandler.post { scene = next }
    }

    /** Tells the camera how the phone is held. Videos take it over when they start. */
    fun turned(degrees: Int) {
        val next = PhoneTurn.rotation(degrees, rotation)
        if (next == rotation) return
        rotation = next
        imageCapture?.targetRotation = next
        uprightAnalysis?.targetRotation = next
    }

    suspend fun bind(
        owner: LifecycleOwner,
        previewView: PreviewView,
        cfg: BindConfig,
        analyzer: ImageAnalysis.Analyzer
    ) {
        bound = false
        videoReady = false
        photoReady = false
        photoFrames = null
        dual = false
        error = null
        try {
            val p = provider ?: ProcessCameraProvider.getInstance(context).await(mainExecutor).also { provider = it }
            val dualPair = frontBackPair(p)
            dualSupported = dualPair != null
            if (cfg.mode == CameraMode.DUAL) {
                bindDual(p, owner, previewView, cfg, dualPair)
                return
            }
            val hasBack = runCatching { p.hasCamera(CameraSelector.DEFAULT_BACK_CAMERA) }.getOrDefault(false)
            val hasFront = runCatching { p.hasCamera(CameraSelector.DEFAULT_FRONT_CAMERA) }.getOrDefault(false)
            canSwitch = hasBack && hasFront
            val front = (cfg.front && hasFront) || !hasBack
            val main = if (front) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
            val wide = widerLens(p, main)
            wideLensZoom = wide?.first
            if (wide == null) useWideLens = false
            lensZoom = if (useWideLens && wide != null) wide.first else 1f
            val base = if (useWideLens && wide != null) wide.second else main

            var selector = base
            var extensionOn = false
            val extMode = when {
                cfg.mode == CameraMode.NIGHT -> ExtensionMode.NIGHT
                cfg.mode == CameraMode.PORTRAIT -> ExtensionMode.BOKEH
                // The phone maker's HDR merges in the camera's own processor, before JPEG, and needs no brackets
                // from the app: on phones that have it (many Samsung and Pixel models), it is both better and quicker.
                cfg.mode == CameraMode.PHOTO && cfg.hdr -> ExtensionMode.HDR
                else -> null
            }
            var analysisWithExtension = false
            if (extMode != null) {
                val manager = extensions ?: extensionsManager(p)
                if (manager != null && runCatching { manager.isExtensionAvailable(base, extMode) }.getOrDefault(false)) {
                    selector = manager.getExtensionEnabledCameraSelector(base, extMode)
                    extensionOn = true
                    analysisWithExtension = runCatching {
                        manager.isImageAnalysisSupported(base, extMode)
                    }.getOrDefault(false)
                }
            }

            p.unbindAll()
            zoomLiveData?.removeObserver(zoomObserver)
            imageCapture = null
            videoCapture = null
            stabilized = false

            val ratio = if (cfg.wide) AspectRatio.RATIO_16_9 else AspectRatio.RATIO_4_3
            val aspect = AspectRatioStrategy(ratio, AspectRatioStrategy.FALLBACK_RULE_AUTO)
            val previewBuilder = Preview.Builder()
                .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            // Read ISO / exposure from the live view (not available with the phone maker's extensions).
            if (!extensionOn) Camera2Interop.Extender(previewBuilder).setSessionCaptureCallback(sceneCallback)
            val preview = previewBuilder.build()
            liveIso = 0
            liveExposureNs = 0L
            meteredIso = 0
            meteredNs = 0L
            nightPlan = null
            bracketPlan = null
            liveClipped = 0f
            liveShadows = 0f
            scene = Scene.NORMAL

            uprightAnalysis = null
            val cases = ArrayList<UseCase>()
            cases.add(preview)
            var optionalAnalysis: ImageAnalysis? = null

            when (cfg.mode) {
                CameraMode.PHOTO, CameraMode.PRO, CameraMode.PORTRAIT, CameraMode.NIGHT -> {
                    // The shutter feels instant through the frame buffer, and the full-resolution still
                    // arrives in the background, so the still can use the best quality mode. Zero shutter
                    // lag (where supported) also makes the still match the moment of the tap.
                    val zsl = !extensionOn && cfg.mode != CameraMode.NIGHT &&
                        runCatching { p.getCameraInfo(selector).isZslSupported }.getOrDefault(false)
                    val captureMode = if (zsl) {
                        ImageCapture.CAPTURE_MODE_ZERO_SHUTTER_LAG
                    } else {
                        ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
                    }
                    val capture = ImageCapture.Builder()
                        .setTargetRotation(rotation)
                        .setCaptureMode(captureMode)
                        .setJpegQuality(cfg.jpegQuality)
                        .setResolutionSelector(
                            ResolutionSelector.Builder()
                                .setAspectRatioStrategy(aspect)
                                .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                                .build()
                        )
                        .build()
                    imageCapture = capture
                    cases.add(capture)
                    // Instant capture buffer for Photo, Pro and Portrait. Not with the phone maker's
                    // extensions (they don't support frame analysis) or Night (needs merged frames).
                    val instantModes = (cfg.mode == CameraMode.PHOTO && (!extensionOn || analysisWithExtension)) ||
                        ((cfg.mode == CameraMode.PRO || cfg.mode == CameraMode.PORTRAIT) && !extensionOn)
                    if (instantModes) {
                        val info = Camera2CameraInfo.from(p.getCameraInfo(base))
                        val elapsedClock = info.getCameraCharacteristic(
                            CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE
                        ) == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
                        val frames = PhotoFrames(elapsedClock)
                        photoFrames = frames
                        val scan = cfg.mode == CameraMode.PHOTO && cfg.scanInPhoto && !front
                        optionalAnalysis = buildAnalysis(aspect, Size(1920, 1440), ImageAnalysis.Analyzer { image ->
                            try {
                                frames.update(image)?.let { noteTones(it) }
                            } catch (_: RuntimeException) {
                                // Some vendor buffers are unavailable during camera reconfiguration.
                            } finally {
                                if (scan) analyzer.analyze(image) else image.close()
                            }
                        }, ImageAnalysis.OUTPUT_IMAGE_FORMAT_NV21)
                        cases.add(optionalAnalysis)
                        uprightAnalysis = optionalAnalysis
                    }
                }

                CameraMode.SCAN -> cases.add(buildAnalysis(aspect, Size(1280, 720), analyzer))

                CameraMode.TIMELAPSE -> cases.add(buildAnalysis(aspect, Size(1920, 1080), analyzer).also { uprightAnalysis = it })

                // DUAL never reaches here (bindDual handles it); listed so the `when` stays exhaustive.
                CameraMode.VIDEO, CameraMode.CLIP, CameraMode.DUAL -> {
                    val fhd = cfg.videoRes == VideoResolution.FHD
                    val quality = if (fhd) Quality.FHD else Quality.HD
                    val recorder = Recorder.Builder()
                        .setQualitySelector(
                            QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(quality))
                        )
                        .setTargetVideoEncodingBitRate(if (fhd) 20_000_000 else 12_000_000)
                        .build()
                    val builder = VideoCapture.Builder(recorder)
                    val canStabilize = runCatching {
                        Recorder.getVideoCapabilities(p.getCameraInfo(selector)).isStabilizationSupported
                    }.getOrDefault(false)
                    if (canStabilize) builder.setVideoStabilizationEnabled(true)
                    val video = builder.build()
                    videoCapture = video
                    stabilized = canStabilize
                    cases.add(video)
                }
            }

            val cam = try {
                p.bindToLifecycle(owner, selector, *cases.toTypedArray())
            } catch (first: Exception) {
                // Some phones can't run every stream together: retry with the essentials only. The phone maker's
                // processing is worth more than the frame analysis, so it goes last.
                p.unbindAll()
                val extra = optionalAnalysis
                if (extra == null && !extensionOn) throw first
                if (extra != null) {
                    cases.remove(extra)
                    photoFrames = null
                    uprightAnalysis = null
                }
                val kept = if (extensionOn && extra != null) {
                    runCatching { p.bindToLifecycle(owner, selector, *cases.toTypedArray()) }
                        .onFailure { p.unbindAll() }.getOrNull()
                } else {
                    null
                }
                kept ?: run {
                    extensionOn = false
                    p.bindToLifecycle(owner, base, *cases.toTypedArray())
                }
            }
            preview.setSurfaceProvider(previewView.surfaceProvider)

            camera = cam
            usingExtension = extensionOn
            hasFlash = cam.cameraInfo.hasFlashUnit()
            cam.cameraInfo.zoomState.also { zoomLiveData = it }.observe(owner, zoomObserver)
            proCaps = readCaps(cam, extensionOn)
            // In the dark, let auto-exposure drop to a lower frame rate (longer exposure) instead of
            // cranking ISO: brighter, cleaner preview, instant photos and video. Bright scenes stay at 30 fps.
            lowLightFps = if (extensionOn) null else runCatching {
                Camera2CameraInfo.from(cam.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                    ?.let { ranges -> NightExposure.dimFrameRate(ranges.map { it.lower..it.upper }) }
                    ?.let { Range(it.first, it.last) }
            }.getOrNull()
            opticalStabilization = runCatching {
                Camera2CameraInfo.from(cam.cameraInfo)
                    .getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
                    ?.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON) == true
            }.getOrDefault(false)
            lowResolution = imageCapture?.resolutionInfo?.resolution
                ?.let { it.width * it.height <= BurstEngine.LOW_RESOLUTION } == true
            zoomAfterBind?.let { setZoom(it) }
            zoomAfterBind = null
            videoReady = videoCapture != null
            photoReady = imageCapture != null
            bound = true
        } catch (e: Exception) {
            camera = null
            error = e.message ?: "Camera could not start"
        }
    }

    /** Zoom and selector of a wide lens facing the same way as [main] that zooming out can't reach. */
    private fun widerLens(p: ProcessCameraProvider, main: CameraSelector): Pair<Float, CameraSelector>? = runCatching {
        val mainInfo = p.getCameraInfo(main)
        val others = p.availableCameraInfos.filter { it.lensFacing == mainInfo.lensFacing }
        val lenses = others.map { info ->
            val sensor = Camera2CameraInfo.from(info)
            val size = sensor.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
            val filter = sensor.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)
            val grey = filter == CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_MONO ||
                filter == CameraMetadata.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT_NIR
            Lenses.Lens(info.intrinsicZoomRatio, size?.let { it.width * it.height } ?: 0, !grey)
        }
        Lenses.widest(lenses, mainInfo.zoomState.value?.minZoomRatio ?: 1f)
            ?.let { lenses[it].zoom to others[it].cameraSelector }
    }.getOrNull()

    private suspend fun extensionsManager(p: ProcessCameraProvider): ExtensionsManager? = runCatching {
        ExtensionsManager.getInstanceAsync(context, p).await(mainExecutor)
    }.getOrNull()?.also { extensions = it }

    /** A back + front camera pair this phone can run at the same time, or null (needs Android 11+). */
    private fun frontBackPair(p: ProcessCameraProvider): Pair<CameraSelector, CameraSelector>? {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R) return null
        return runCatching {
            p.availableConcurrentCameraInfos.firstNotNullOfOrNull { infos ->
                val back = infos.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_BACK }
                val front = infos.firstOrNull { it.lensFacing == CameraSelector.LENS_FACING_FRONT }
                if (back != null && front != null) back.cameraSelector to front.cameraSelector else null
            }
        }.getOrNull()
    }

    /**
     * Dual video: both cameras feed one preview and one recording. CameraX composites them:
     * the main camera full frame, the other as a picture-in-picture in the bottom-right corner.
     * [BindConfig.front] picks which camera is the main one.
     */
    private fun bindDual(
        p: ProcessCameraProvider,
        owner: LifecycleOwner,
        previewView: PreviewView,
        cfg: BindConfig,
        pair: Pair<CameraSelector, CameraSelector>?
    ) {
        if (pair == null) {
            error = "This phone can't use the front and back cameras at the same time"
            return
        }
        p.unbindAll()
        zoomLiveData?.removeObserver(zoomObserver)
        dual = true
        uprightAnalysis = null
        useWideLens = false
        wideLensZoom = null
        lensZoom = 1f
        zoomAfterBind = null
        lowResolution = false
        imageCapture = null
        videoCapture = null
        photoFrames = null
        stabilized = false
        lowLightFps = null
        scene = Scene.NORMAL

        val aspect = AspectRatioStrategy(AspectRatio.RATIO_16_9, AspectRatioStrategy.FALLBACK_RULE_AUTO)
        val preview = Preview.Builder()
            .setResolutionSelector(ResolutionSelector.Builder().setAspectRatioStrategy(aspect).build())
            .build()
        val quality = if (cfg.videoRes == VideoResolution.FHD) Quality.FHD else Quality.HD
        val recorder = Recorder.Builder()
            .setQualitySelector(QualitySelector.from(quality, FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)))
            .build()
        val video = VideoCapture.withOutput(recorder)
        val group = UseCaseGroup.Builder().addUseCase(preview).addUseCase(video).build()

        val (back, front) = pair
        val main = if (cfg.front) front else back
        val inset = if (cfg.front) back else front
        val full = CompositionSettings.Builder().setAlpha(1f).setOffset(0f, 0f).setScale(1f, 1f).build()
        // Normalized device coordinates: a third of the frame, near the bottom-right corner.
        val corner = CompositionSettings.Builder()
            .setAlpha(1f)
            .setOffset(2f / 3f - 0.1f, -2f / 3f + 0.1f)
            .setScale(1f / 3f, 1f / 3f)
            .build()
        val concurrent = p.bindToLifecycle(
            listOf(
                ConcurrentCamera.SingleCameraConfig(main, group, full, owner),
                ConcurrentCamera.SingleCameraConfig(inset, group, corner, owner)
            )
        )
        preview.setSurfaceProvider(previewView.surfaceProvider)

        val cam = concurrent.cameras.first()
        camera = cam
        videoCapture = video
        usingExtension = false
        hasFlash = cam.cameraInfo.hasFlashUnit()
        cam.cameraInfo.zoomState.also { zoomLiveData = it }.observe(owner, zoomObserver)
        proCaps = readCaps(cam, false)
        videoReady = true
        photoReady = false
        bound = true
    }

    private fun buildAnalysis(
        aspect: AspectRatioStrategy, target: Size, analyzer: ImageAnalysis.Analyzer,
        format: Int = ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888
    ): ImageAnalysis {
        val analysis = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(format)
            .setTargetRotation(rotation)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(aspect)
                    .setResolutionStrategy(
                        ResolutionStrategy(target, ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER)
                    )
                    .build()
            )
            .build()
        analysis.setAnalyzer(analysisExecutor, analyzer)
        return analysis
    }

    private fun readCaps(cam: Camera, extensionOn: Boolean): ProCaps {
        val exposure = cam.cameraInfo.exposureState
        val evRange = if (exposure.isExposureCompensationSupported) {
            exposure.exposureCompensationRange.lower..exposure.exposureCompensationRange.upper
        } else {
            0..0
        }
        val evStep = exposure.exposureCompensationStep.toFloat()
        var manual = false
        var iso: IntRange? = null
        var shutter: LongRange? = null
        var minFocus = 0f
        var awb: List<Int> = listOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
        if (!extensionOn) {
            runCatching {
                val info = Camera2CameraInfo.from(cam.cameraInfo)
                val caps = info.getCameraCharacteristic(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                manual = caps?.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR) == true
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let {
                    iso = it.lower..it.upper
                }
                info.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let {
                    shutter = it.lower..it.upper
                }
                minFocus = info.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
                info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.let {
                    awb = it.toList()
                }
            }
        }
        return ProCaps(manual, iso, shutter, minFocus, awb, evRange, evStep)
    }

    /** Applies anti-banding and, in Pro mode, the manual values. */
    fun applyControls(pro: ProState?, antiBanding: AntiBanding) {
        controlsPro = pro
        controlsAntiBanding = antiBanding
        val cam = camera ?: return
        runCatching { cam.cameraControl.setExposureCompensationIndex(pro?.ev ?: 0) }
        pushOptions()
    }

    /**
     * Switches to the planned Night exposure and returns how many frames to merge. Stays on automatic exposure
     * when the phone has no manual control, the flash is in use, or automatic is already the better choice.
     * Always pair with [endNight].
     */
    suspend fun beginNight(flashOff: Boolean): Int {
        val caps = proCaps
        val iso = caps?.isoRange
        val shutter = caps?.exposureRangeNs
        if (!flashOff || usingExtension || caps?.manualSensor != true || iso == null || shutter == null) {
            return NightExposure.AUTO_FRAMES
        }
        val plan = NightExposure.plan(meteredIso, meteredNs, iso, shutter, opticalStabilization)
            ?: return NightExposure.AUTO_FRAMES
        nightPlan = plan
        return try {
            withTimeoutOrNull(1_500) { pushOptions()?.await(mainExecutor) }
            plan.frames
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            endNight()
            NightExposure.AUTO_FRAMES
        }
    }

    /** Back to automatic exposure after a Night capture. */
    fun endNight() {
        if (nightPlan == null) return
        nightPlan = null
        pushOptions()
    }

    private fun pushOptions(): ListenableFuture<Void?>? {
        val cam = camera ?: return null
        if (usingExtension) return null
        val pro = controlsPro
        val antiBanding = controlsAntiBanding
        val night = nightPlan
        return runCatching {
            val options = CaptureRequestOptions.Builder()
            if (photoFrames != null) {
                val info = Camera2CameraInfo.from(cam.cameraInfo)
                val fps = Range(30, 30)
                // Prefer a short frame period for handheld Photo when the HAL offers it.
                if (info.getCameraCharacteristic(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                        ?.contains(fps) == true
                ) {
                    options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                }
            }
            // Every photo mode, Night included: its longer exposures need the steadier lens most.
            if (imageCapture != null && opticalStabilization) {
                options.setCaptureRequestOption(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                )
            }
            options.setCaptureRequestOption(
                CaptureRequest.CONTROL_AE_ANTIBANDING_MODE,
                when (antiBanding) {
                    AntiBanding.AUTO -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO
                    AntiBanding.HZ50 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ
                    AntiBanding.HZ60 -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ
                    AntiBanding.OFF -> CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF
                }
            )
            val manualExposure = pro != null && (pro.iso != null || pro.shutterNs != null)
            lowLightFps?.let { range ->
                if (!manualExposure) options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, range)
            }
            val caps = proCaps
            if (pro != null && caps != null) {
                if (pro.awb != CameraMetadata.CONTROL_AWB_MODE_AUTO && pro.awb in caps.awbModes) {
                    options.setCaptureRequestOption(CaptureRequest.CONTROL_AWB_MODE, pro.awb)
                }
                if (pro.focus != null && caps.minFocusDistance > 0f) {
                    options.setCaptureRequestOption(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                    options.setCaptureRequestOption(CaptureRequest.LENS_FOCUS_DISTANCE, pro.focus)
                }
                if ((pro.iso != null || pro.shutterNs != null) && caps.manualSensor) {
                    options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                    options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, pro.iso ?: 400)
                    options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, pro.shutterNs ?: 20_000_000L)
                }
            }
            if (night != null) {
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, night.iso)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, night.exposureNs)
            }
            bracketPlan?.let { b ->
                options.setCaptureRequestOption(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_SENSITIVITY, b.iso)
                options.setCaptureRequestOption(CaptureRequest.SENSOR_EXPOSURE_TIME, b.exposureNs)
            }
            Camera2CameraControl.from(cam.cameraControl).setCaptureRequestOptions(options.build())
        }.getOrNull()
    }

    fun setFlashMode(mode: Int) {
        imageCapture?.flashMode = mode
    }

    fun setTorch(on: Boolean) {
        runCatching { camera?.cameraControl?.enableTorch(on) }
    }

    fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val target = ratio.coerceIn(minZoom, maxZoom)
        val wide = wideLensZoom != null && target < 0.99f
        if (wide != useWideLens && !lensLocked) {
            zoomAfterBind = target
            useWideLens = wide
            return
        }
        val range = cam.cameraInfo.zoomState.value ?: return
        runCatching {
            cam.cameraControl.setZoomRatio((target / lensZoom).coerceIn(range.minZoomRatio, range.maxZoomRatio))
        }
    }

    /** Back to the main lens, for a new mode or the other camera. */
    fun useMainLens() {
        zoomAfterBind = null
        useWideLens = false
    }

    /** True when the camera can take darker and brighter frames for HDR. */
    val canBracket: Boolean
        get() = !usingExtension && proCaps?.let {
            it.manualSensor || (it.evRange.first * it.evStep <= -1f && it.evRange.last * it.evStep >= 1f)
        } == true

    /** Share of blown-out and of crushed pixels in the live view, 0..1 each. */
    fun toneShares(): Pair<Float, Float> = liveClipped to liveShadows

    /**
     * Sets the next photos [stops] brighter or darker for an HDR frame, straight on the sensor when the phone allows it
     * (a few frames), else through exposure compensation (auto-exposure has to walk there). 0 goes back to normal.
     * Returns false when the camera didn't take the new exposure.
     */
    suspend fun bracket(stops: Float): Boolean {
        val caps = proCaps
        val iso = caps?.isoRange
        val shutter = caps?.exposureRangeNs
        if (stops == 0f) {
            val wasManual = bracketPlan != null
            bracketPlan = null
            return if (wasManual) awaitOptions() else shiftExposure(0f)
        }
        val plan = if (caps?.manualSensor == true && iso != null && shutter != null && !usingExtension) {
            BracketPlan.plan(meteredIso, meteredNs, stops, iso, shutter, opticalStabilization)
        } else {
            null
        }
        if (plan == null) {
            if (bracketPlan != null) {
                bracketPlan = null
                awaitOptions()
            }
            return shiftExposure(stops)
        }
        bracketPlan = plan
        return awaitOptions()
    }

    /** Pushes the current options and waits until the camera reports them in use. */
    private suspend fun awaitOptions(): Boolean = try {
        withTimeoutOrNull(700) { pushOptions()?.await(mainExecutor); true } == true
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

    /**
     * Makes the next photos [stops] brighter (or darker, below 0) and waits until the camera has settled on it.
     * Returns false when it didn't.
     */
    suspend fun shiftExposure(stops: Float): Boolean {
        val cam = camera ?: return false
        val caps = proCaps ?: return false
        if (caps.evStep <= 0f) return false
        val index = (stops / caps.evStep).roundToInt().coerceIn(caps.evRange)
        return try {
            val settled = withTimeoutOrNull(1_500) {
                cam.cameraControl.setExposureCompensationIndex(index).await(mainExecutor)
                delay(250) // instant-shutter mode hands out frames up to three old, about 200 ms in dim light
                true
            }
            settled == true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    fun focusAt(previewView: PreviewView, x: Float, y: Float) {
        val cam = camera ?: return
        runCatching {
            val point = previewView.meteringPointFactory.createPoint(x, y)
            val action = FocusMeteringAction.Builder(
                point,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).setAutoCancelDuration(4, TimeUnit.SECONDS).build()
            cam.cameraControl.startFocusAndMetering(action)
        }
    }

    /** Takes one full-resolution JPEG into memory. */
    suspend fun capture(): Frame {
        val capture = imageCapture ?: throw IllegalStateException("Camera not ready")
        return suspendCancellableCoroutine { cont ->
            capture.takePicture(captureExecutor, object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val frame = try {
                        if (!cont.isActive) return
                        val buffer = image.planes[0].buffer
                        val bytes = ByteArray(buffer.remaining())
                        buffer.get(bytes)
                        Frame(bytes, image.imageInfo.rotationDegrees)
                    } catch (e: Exception) {
                        cont.resumeWithException(e)
                        return
                    } finally {
                        image.close()
                    }
                    cont.resume(frame)
                }

                override fun onError(exception: ImageCaptureException) {
                    cont.resumeWithException(exception)
                }
            })
        }
    }

    @SuppressLint("MissingPermission")
    fun startRecording(withAudio: Boolean, location: Location?, onEvent: (VideoRecordEvent) -> Unit): Recording? {
        val video = videoCapture ?: return null
        if (!dual) video.targetRotation = rotation // Dual places its small picture for an upright phone
        val builder = MediaStoreOutputOptions.Builder(
            context.contentResolver,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        ).setContentValues(MediaStoreSaver.videoValues(context))
        if (location != null) builder.setLocation(location)
        var pending = video.output.prepareRecording(context, builder.build())
        if (withAudio) pending = pending.withAudioEnabled()
        return pending.start(mainExecutor) { event -> onEvent(event) }
    }

    fun release() {
        zoomLiveData?.removeObserver(zoomObserver)
        runCatching { provider?.unbindAll() }
        analysisExecutor.shutdown()
        captureExecutor.shutdown()
        photoFrames = null
        bound = false
    }
}
