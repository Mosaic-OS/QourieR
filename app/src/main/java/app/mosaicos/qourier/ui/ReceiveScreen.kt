package app.mosaicos.qourier.ui

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PointF
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.net.Uri
import android.provider.Settings
import android.util.Range
import android.util.Size
import android.view.MotionEvent
import androidx.annotation.StringRes
import androidx.camera.camera2.interop.camera2Interop
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.SessionConfig
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.min
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mosaicos.qourier.R
import app.mosaicos.qourier.recv.ExposureController
import app.mosaicos.qourier.recv.QrAnalyzer
import app.mosaicos.qourier.recv.ReceiveSession
import app.mosaicos.qourier.recv.ReceivedFileStore
import app.mosaicos.qourier.recv.SaveException
import app.mosaicos.qourier.recv.SavedFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@Composable
fun ReceiveScreen(
    onBack: () -> Unit,
    keepScreenAwake: (Boolean) -> Unit
) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    var granted by remember { mutableStateOf(hasCameraPermission(context)) }
    var denied by remember { mutableStateOf(false) }
    // Denied, and Android will probably not show its dialog again. Probably: closing the dialog
    // without an answer looks the same.
    var blocked by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { ok ->
        granted = ok
        denied = !ok
        blocked = !ok &&
            activity?.shouldShowRequestPermissionRationale(Manifest.permission.CAMERA) != true
    }

    // The permission can also be granted in Settings, and then nothing calls back.
    LifecycleResumeEffect(Unit) {
        granted = hasCameraPermission(context)
        onPauseOrDispose { }
    }

    LaunchedEffect(Unit) {
        if (!granted) permissionLauncher.launch(Manifest.permission.CAMERA)
    }

    DisposableEffect(Unit) {
        keepScreenAwake(true)
        onDispose { keepScreenAwake(false) }
    }

    if (granted) {
        Scanner(onBack = onBack)
    } else {
        PermissionRequest(
            denied = denied,
            blocked = blocked,
            onBack = onBack,
            onAsk = { permissionLauncher.launch(Manifest.permission.CAMERA) }
        )
    }
}

@Composable
private fun PermissionRequest(
    denied: Boolean,
    blocked: Boolean,
    onBack: () -> Unit,
    onAsk: () -> Unit
) {
    val context = LocalContext.current
    Scaffold(
        topBar = { TopBar(stringResource(R.string.receive_title), onBack) },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { insets ->
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(insets)
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Icon(
                painterResource(R.drawable.ic_photo_camera),
                contentDescription = null,
                modifier = Modifier.size(48.dp),
                tint = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(16.dp))
            Text(
                stringResource(
                    when {
                        blocked -> R.string.receive_permission_denied
                        denied -> R.string.receive_permission_needed
                        else -> R.string.receive_permission_waiting
                    }
                ),
                style = MaterialTheme.typography.bodyLarge,
                textAlign = TextAlign.Center
            )
            Spacer(Modifier.height(24.dp))
            if (blocked) {
                Button(onClick = { context.tryStart(appSettingsIntent(context)) }) {
                    Text(stringResource(R.string.receive_permission_settings))
                }
                TextButton(onClick = onAsk) {
                    Text(stringResource(R.string.receive_permission_ask_again))
                }
            } else {
                Button(onClick = onAsk) {
                    Text(stringResource(R.string.receive_permission_ask_again))
                }
            }
        }
    }
}

@Composable
private fun Scanner(onBack: () -> Unit) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val session = remember { ReceiveSession() }
    val state by session.state.collectAsStateWithLifecycle()

    var detail by remember { mutableStateOf(false) }
    var cameraAttempt by remember { mutableStateOf(0) }
    var focus by remember { mutableStateOf(Focus.NONE) }
    var cameraError by remember { mutableStateOf<Int?>(null) } // string resources
    var saved by remember { mutableStateOf<SavedFile?>(null) }
    var saveError by remember { mutableStateOf<Int?>(null) }
    var saveAttempt by remember { mutableStateOf(0) }

    val workers = remember { decoderThreads() }

    // ImageAnalysis calls the analyzer on this thread; the analyzer only dispatches to its own
    // decoder pool, so one thread is plenty.
    val dispatcher = remember { Executors.newSingleThreadExecutor() }

    // The camera is bound to the Activity lifecycle, which outlives this screen, so leaving
    // has to release it explicitly or the preview keeps running in the background.
    val binding = remember { AtomicReference<CameraBinding?>(null) }
    DisposableEffect(Unit) {
        onDispose {
            binding.getAndSet(null)?.release()
            dispatcher.shutdown()
            session.close()
        }
    }

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.PERFORMANCE
            scaleType = PreviewView.ScaleType.FILL_CENTER
            isFocusable = true
        }
    }

    // Tap to focus, and keep it there. Autofocus hunting -- triggered by nothing more than hand
    // tremor -- is the biggest throughput killer at 10-15 cm; once the phones are propped up,
    // a locked focus stays sharp. Tapping again refocuses.
    val focusRequest = remember { AtomicReference<Any?>(null) } // the latest one
    fun focusOn(point: PointF) {
        val camera = binding.get()?.camera ?: return
        val target = previewView.meteringPointFactory.createPoint(point.x, point.y)
        // Asked on its own: together with exposure, a camera without autofocus reports success.
        val autofocus = FocusMeteringAction.Builder(target, FocusMeteringAction.FLAG_AF).build()
        val canFocus = camera.cameraInfo.isFocusMeteringSupported(autofocus)
        focus = if (canFocus) Focus.RUNNING else Focus.UNSUPPORTED
        val result = camera.cameraControl.startFocusAndMetering(
            FocusMeteringAction.Builder(
                target,
                FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
            ).disableAutoCancel().build()
        )
        focusRequest.set(result)
        result.addListener({
            // A newer tap cancels this one, and has the say from then on.
            if (canFocus && focusRequest.get() === result) {
                val locked = runCatching { result.get().isFocusSuccessful }.getOrDefault(false)
                focus = if (locked) Focus.LOCKED else Focus.FAILED
            }
        }, ContextCompat.getMainExecutor(context))
    }
    DisposableEffect(previewView) {
        var touched: PointF? = null
        previewView.setOnTouchListener { view, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                touched = PointF(event.x, event.y)
                view.performClick()
            }
            true
        }
        // A click without a touch comes from a screen reader or a keyboard: focus on the middle.
        previewView.setOnClickListener { view ->
            focusOn(touched ?: PointF(view.width / 2f, view.height / 2f))
            touched = null
        }
        onDispose {
            previewView.setOnTouchListener(null)
            previewView.setOnClickListener(null)
        }
    }
    val previewLabel = stringResource(R.string.receive_preview)
    val previewAction = stringResource(R.string.receive_preview_focus)
    LaunchedEffect(previewView, previewLabel, previewAction) {
        previewView.contentDescription = previewLabel
        ViewCompat.replaceAccessibilityAction(
            previewView, AccessibilityActionCompat.ACTION_CLICK, previewAction, null
        )
    }

    // Once a file is in there is nothing left to read, so the camera and the decoders stop until
    // the user goes for another one.
    val done = state.done
    val receiving = done == null
    LaunchedEffect(detail, cameraAttempt, receiving) {
        binding.getAndSet(null)?.release()
        focusRequest.set(null)
        focus = Focus.NONE
        if (!receiving) return@LaunchedEffect
        val provider = withContext(Dispatchers.IO) {
            runCatching { ProcessCameraProvider.getInstance(context).get() }.getOrNull()
        }
        if (provider == null) {
            // CameraX forgets a failed start, so trying again really does start over.
            cameraError = R.string.error_camera
            return@LaunchedEffect
        }

        // 4:3 is the sensor's native shape, so it is the full field of view. Resolution matters
        // less than frame rate here: 1280 wide resolves V40 codes at close range, and every
        // extra pixel is decode time.
        val target = if (detail) DETAIL_SIZE else STANDARD_SIZE
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            target,
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                        )
                    )
                    .build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_BLOCK_PRODUCER)
            .setImageQueueDepth(workers + 2)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .build()

        // The callbacks below only know this binding's own controller, so one that comes late
        // cannot disturb the next binding.
        val exposure = AtomicReference<ExposureController?>(null)

        // Every capture result goes to the exposure controller, which reads what auto-exposure
        // decided.
        val captureCallback = object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(
                session: CameraCaptureSession,
                request: CaptureRequest,
                result: TotalCaptureResult
            ) {
                exposure.get()?.onCaptureResult(result)
            }
        }

        val decoder = QrAnalyzer(
            workers = workers,
            onCodes = session::submit,
            onStats = session::reportCapture,
            onFrame = { frame -> exposure.get()?.onFrame(frame) }
        )
        if (!decoder.available) {
            decoder.shutdown()
            cameraError = R.string.error_decoder
            return@LaunchedEffect
        }
        analysis.setAnalyzer(dispatcher, decoder)

        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
            )
            .build()
            .also { it.setSurfaceProvider(previewView.surfaceProvider) }

        val selector = CameraSelector.DEFAULT_BACK_CAMERA
        fun sessionConfig(frameRate: Range<Int>?): SessionConfig =
            SessionConfig.Builder(preview, analysis)
                .apply { if (frameRate != null) setFrameRateRange(frameRate) }
                // Run inline on the camera's thread: the handler only reads a few values.
                .camera2Interop { setRepeatingCaptureCallback(Executor { it.run() }, captureCallback) }
                .build()
        val plain = sessionConfig(null)

        // Ask for the fastest fixed frame rate this exact stream combination supports --
        // usually 60 fps, else 30.
        val supportedRates = runCatching {
            provider.getCameraInfo(selector).getSupportedFrameRateRanges(plain)
        }.getOrNull()
        val frameRate = supportedRates?.let { pickFrameRate(it) }
        val config = if (frameRate != null) sessionConfig(frameRate) else plain

        val bound = runCatching {
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, selector, config)
        }.recoverCatching {
            provider.unbindAll()
            provider.bindToLifecycle(lifecycleOwner, selector, plain)
        }.getOrNull()

        if (bound == null) {
            decoder.shutdown()
            cameraError = R.string.error_camera
            return@LaunchedEffect
        }
        cameraError = null
        exposure.set(runCatching { ExposureController.create(bound, frameRate) }.getOrNull())
        binding.set(CameraBinding(provider, bound, decoder, exposure.get()))
    }

    // Writing to storage cannot be interrupted, so there is no starting over in the middle of it:
    // the file would still turn up, and then once more when it is received again.
    val saving = done != null && saved == null && saveError == null
    LaunchedEffect(done, saveAttempt) {
        val payload = done ?: return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching { ReceivedFileStore.save(context, payload.fileName, payload.bytes) }
        }
        result.onSuccess { saved = it }
            .onFailure { saveError = (it as? SaveException)?.messageRes ?: R.string.error_save }
    }

    Scaffold(
        topBar = {
            TopBar(stringResource(R.string.receive_title), onBack) {
                TextButton(
                    onClick = { session.reset(); saved = null; saveError = null },
                    enabled = !saving
                ) {
                    ButtonLabel(R.drawable.ic_restart_alt, stringResource(R.string.receive_restart))
                }
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { insets ->
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .padding(insets)
        ) {
            // Beside the panel in a wide window, above it otherwise. Gone once there is nothing
            // left to read. Same place in the composition either way, so it survives a rotation.
            val beside = maxWidth > maxHeight
            val preview = if (receiving) {
                previewSize(maxWidth, maxHeight, wide = isScreenWide(context))
            } else {
                DpSize.Zero
            }
            if (receiving) {
                AndroidView(
                    modifier = Modifier
                        .align(if (beside) Alignment.CenterStart else Alignment.TopCenter)
                        .size(preview),
                    factory = { previewView }
                )
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(
                        start = if (beside) preview.width else 0.dp,
                        top = if (beside) 0.dp else preview.height
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                when {
                    saved != null -> CompletedPanel(
                        saved = saved!!,
                        size = done?.bytes?.size ?: 0,
                        seconds = done?.seconds ?: 0.0,
                        onDone = onBack,
                        onAgain = {
                            saved = null
                            saveError = null
                            session.reset()
                        }
                    )

                    saveError != null -> ErrorPanel(stringResource(saveError!!)) {
                        saveError = null
                        saveAttempt++
                    }

                    saving -> SavingPanel()

                    cameraError != null -> ErrorPanel(stringResource(cameraError!!)) { cameraAttempt++ }

                    else -> ReceivingPanel(state, onRetry = { session.reset() })
                }

                if (receiving) {
                    ResolutionChoice(detail, onChange = { detail = it })

                    Hint(
                        R.drawable.ic_center_focus_strong,
                        stringResource(focus.hintRes),
                        Modifier
                            .padding(horizontal = 4.dp)
                            .semantics { liveRegion = LiveRegionMode.Polite }
                    )
                }
            }
        }
    }
}

/**
 * How big to show the preview in a window of [width] x [height]: the whole camera image, which is
 * 4:3 -- lying down if the screen is [wide], standing up otherwise -- as large as it gets while
 * leaving the panel half of a wide window, or [PANEL_MIN_HEIGHT] (at most half) of a tall one.
 */
internal fun previewSize(width: Dp, height: Dp, wide: Boolean): DpSize {
    val aspect = if (wide) 4f / 3f else 3f / 4f
    val roomWidth = if (width > height) width / 2 else width
    val roomHeight = if (width > height) height else max(height - PANEL_MIN_HEIGHT, height / 2)
    val fit = min(roomWidth, roomHeight * aspect)
    return DpSize(fit, fit / aspect)
}

private val PANEL_MIN_HEIGHT = 180.dp

/** The progress; and if the last attempt failed, why. */
@Composable
private fun ReceivingPanel(state: ReceiveSession.State, onRetry: () -> Unit) {
    val error = state.error?.let { stringResource(it.messageRes) }
    if (error != null && !state.hasStream) {
        ErrorPanel(error, onRetry)
        return
    }
    // The next attempt is already under way: a button to start over would only throw it away.
    if (error != null) ErrorCard(error) { Text(stringResource(R.string.receive_starting_over)) }
    ProgressPanel(state)
}

@Composable
private fun SavingPanel() {
    SectionCard {
        Text(stringResource(R.string.receive_saving), style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(Modifier.fillMaxWidth())
    }
}

@Composable
private fun ResolutionChoice(detail: Boolean, onChange: (Boolean) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        SegmentedButton(
            selected = !detail,
            onClick = { onChange(false) },
            shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2)
        ) {
            Text(stringResource(R.string.receive_standard, STANDARD_SIZE.width))
        }
        SegmentedButton(
            selected = detail,
            onClick = { onChange(true) },
            shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2)
        ) {
            Text(stringResource(R.string.receive_detail, DETAIL_SIZE.width))
        }
    }
}

/** One time the camera was bound, with what hangs off it. */
private class CameraBinding(
    private val provider: ProcessCameraProvider,
    val camera: Camera,
    private val decoder: QrAnalyzer,
    private val exposure: ExposureController?
) {
    /** In this order: the decoders have to be done with the camera's images before it goes. */
    fun release() {
        exposure?.release()
        decoder.shutdown()
        provider.unbindAll()
    }
}

/** What became of the last tap on the preview. */
private enum class Focus(@param:StringRes val hintRes: Int) {
    NONE(R.string.receive_focus_hint),
    RUNNING(R.string.receive_focusing),
    LOCKED(R.string.receive_focus_locked),
    FAILED(R.string.receive_focus_failed),
    UNSUPPORTED(R.string.receive_focus_unsupported)
}

private val STANDARD_SIZE = Size(1280, 960)
private val DETAIL_SIZE = Size(1920, 1440)

@get:StringRes
private val ReceiveSession.Error.messageRes: Int
    get() = when (this) {
        ReceiveSession.Error.SOLVE_FAILED -> R.string.error_solve
        ReceiveSession.Error.MALFORMED_HEADER -> R.string.error_malformed_header
        ReceiveSession.Error.CHECKSUM_MISMATCH -> R.string.error_checksum
        ReceiveSession.Error.DECOMPRESSION_FAILED -> R.string.error_decompress
    }

/** Leave a core or two for the camera pipeline and the UI; past four, decoders contend. */
private fun decoderThreads(): Int =
    (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)

/** The fastest fixed range up to 60 fps, else the fastest range with the highest floor. */
private fun pickFrameRate(ranges: Set<Range<Int>>): Range<Int>? {
    val usable = ranges.filter { it.upper in 24..60 }
    val top = usable.maxOfOrNull { it.upper } ?: return null
    return usable.filter { it.upper == top }.maxByOrNull { it.lower }
}

@Composable
private fun ProgressPanel(state: ReceiveSession.State) {
    SectionCard {
        if (!state.hasStream) {
            Text(
                stringResource(R.string.receive_point_camera),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.receive_point_camera_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Text(
                state.fileName ?: stringResource(R.string.receive_receiving),
                style = MaterialTheme.typography.titleMedium
            )
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(
                progress = { state.progress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(8.dp)
            )
            Spacer(Modifier.height(12.dp))

            StatRow(
                stringResource(R.string.receive_symbols),
                if (state.solving) {
                    stringResource(R.string.receive_solving)
                } else {
                    stringResource(R.string.receive_symbols_value, state.codesNew, state.blockCount)
                }
            )
            if (state.originalSize > 0) {
                val size = formatBytes(state.originalSize.toLong())
                StatRow(
                    stringResource(R.string.receive_file_size),
                    if (state.compressed) stringResource(R.string.receive_file_size_packed, size) else size
                )
            }
            StatRow(stringResource(R.string.receive_incoming), formatRate(state.bytesPerSecond))
            StatRow(stringResource(R.string.receive_repeated), state.codesRepeated.toString())
        }

        // Shown even before a stream locks on: "camera at 15 fps" or "decoding finds 0 codes"
        // explains a transfer that never starts.
        HorizontalDivider(Modifier.padding(vertical = 12.dp))
        CaptureRows(state.capture)
    }
}

@Composable
private fun CaptureRows(capture: ReceiveSession.CaptureStats) {
    if (capture.width <= 0) {
        StatRow(stringResource(R.string.receive_camera), stringResource(R.string.receive_camera_starting))
        return
    }
    StatRow(
        stringResource(R.string.receive_camera),
        stringResource(R.string.receive_camera_value, capture.width, capture.height, capture.cameraFps)
    )
    StatRow(
        stringResource(R.string.receive_decoding),
        pluralStringResource(
            R.plurals.receive_decoding_value,
            capture.workers,
            capture.decodesPerSecond,
            capture.decodeMillis,
            capture.workers
        )
    )
    StatRow(
        stringResource(R.string.receive_codes_per_frame),
        stringResource(R.string.receive_codes_per_frame_value, capture.codesPerCapture)
    )
    StatRow(
        stringResource(R.string.receive_skipped),
        stringResource(R.string.receive_skipped_value, capture.skipped * 100f)
    )
}

@Composable
private fun CompletedPanel(
    saved: SavedFile,
    size: Int,
    seconds: Double,
    onDone: () -> Unit,
    onAgain: () -> Unit
) {
    val context = LocalContext.current
    var problem by remember(saved) { mutableStateOf<Int?>(null) } // a string resource
    SectionCard {
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                painterResource(R.drawable.ic_check_circle),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
            Text(stringResource(R.string.received_title), style = MaterialTheme.typography.titleLarge)
        }
        Spacer(Modifier.height(12.dp))
        Text(saved.displayPath, style = MaterialTheme.typography.bodyLarge)
        Spacer(Modifier.height(4.dp))
        Text(
            if (seconds > 0.0 && size > 0) {
                stringResource(
                    R.string.received_verified_details,
                    formatBytes(size.toLong()),
                    seconds,
                    formatRate(size / seconds)
                )
            } else {
                stringResource(R.string.received_verified)
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(16.dp))
        val share = stringResource(R.string.received_share)
        // Wraps: the labels are longer in some languages.
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = {
                val opened = context.tryStart(ReceivedFileStore.openIntent(saved))
                problem = if (opened) null else R.string.received_open_failed
            }) { ButtonLabel(R.drawable.ic_open_in_new, stringResource(R.string.received_open)) }
            FilledTonalButton(onClick = {
                val shared = context.tryStart(
                    Intent.createChooser(ReceivedFileStore.shareIntent(saved), share)
                )
                problem = if (shared) null else R.string.received_share_failed
            }) { ButtonLabel(R.drawable.ic_share, share) }
            OutlinedButton(onClick = onAgain) { Text(stringResource(R.string.received_another)) }
            TextButton(onClick = onDone) { Text(stringResource(R.string.received_done)) }
        }
        problem?.let {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(it),
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        }
    }
}

@Composable
private fun ErrorPanel(message: String, onRetry: () -> Unit) {
    ErrorCard(message) {
        Button(
            onClick = onRetry,
            colors = ButtonDefaults.buttonColors(
                containerColor = MaterialTheme.colorScheme.error,
                contentColor = MaterialTheme.colorScheme.onError
            )
        ) { Text(stringResource(R.string.try_again)) }
    }
}

/** False if there is no app for it, or it may not be started from here. */
private fun Context.tryStart(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: Exception) {
    false
}

private fun appSettingsIntent(context: Context) = Intent(
    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
    Uri.fromParts("package", context.packageName, null)
)

private fun hasCameraPermission(context: Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
        PackageManager.PERMISSION_GRANTED
