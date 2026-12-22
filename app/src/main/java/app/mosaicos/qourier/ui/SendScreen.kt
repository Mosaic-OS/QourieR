package app.mosaicos.qourier.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import app.mosaicos.qourier.R
import app.mosaicos.qourier.core.Preset
import app.mosaicos.qourier.core.Presets
import app.mosaicos.qourier.send.PickedFile
import app.mosaicos.qourier.send.QrCanvasView
import app.mosaicos.qourier.send.SendError
import app.mosaicos.qourier.send.SendException
import app.mosaicos.qourier.send.SendSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicReference

@Composable
fun SendScreen(
    initialUri: Uri?,
    onBack: () -> Unit,
    keepScreenAwake: (Boolean) -> Unit,
    setBroadcastMode: (Boolean) -> Unit
) {
    val context = LocalContext.current

    var picked by remember { mutableStateOf<PickedFile?>(null) }
    var preset by remember { mutableStateOf(Presets.DEFAULT) }
    var session by remember { mutableStateOf<SendSession?>(null) }
    var preparing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<SendFailure?>(null) }

    // Chosen, but its name and size are still to be read. Starts out as the file of a "Share to
    // QourieR" intent, if that is how we got here.
    var incoming by remember { mutableStateOf(initialUri) }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            error = null
            preparing = false // drops a preparation that is still running for the previous file
            incoming = uri
        }
    }

    // Asks the app the file belongs to, which can take its time: a cloud drive, say.
    LaunchedEffect(incoming) {
        val uri = incoming ?: return@LaunchedEffect
        val result = withContext(Dispatchers.IO) {
            runCatching { SendSession.readMetadata(context, uri) }
        }
        picked = result.getOrNull()
        if (result.isFailure) error = SendFailure(SendError.CANNOT_OPEN, preset)
        incoming = null
    }
    val busy = preparing || incoming != null

    DisposableEffect(Unit) {
        onDispose {
            session?.stop()
            keepScreenAwake(false)
            setBroadcastMode(false)
        }
    }

    val active = session
    if (active != null) {
        BroadcastView(
            session = active,
            onStop = {
                active.stop()
                session = null
                keepScreenAwake(false)
                setBroadcastMode(false)
            }
        )
        return
    }

    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = { TopBar(stringResource(R.string.send_title), onBack, scrollBehavior) },
        bottomBar = {
            StartBar(
                busy = busy,
                enabled = picked != null && !busy,
                onStart = {
                    if (picked != null) {
                        error = null
                        preparing = true
                    }
                }
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing
    ) { insets ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(insets)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            SectionCard {
                Text(stringResource(R.string.send_step_file), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(16.dp))
                FileSummary(picked)
                Spacer(Modifier.height(16.dp))
                FilledTonalButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !preparing) {
                    ButtonLabel(
                        R.drawable.ic_folder_open,
                        stringResource(if (picked == null) R.string.send_browse else R.string.send_choose_different)
                    )
                }
            }

            SectionCard {
                Text(stringResource(R.string.send_step_speed), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                // Wraps: the names are longer in some languages.
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Presets.ALL.forEach { option ->
                        val selected = preset.id == option.id
                        FilterChip(
                            selected = selected,
                            onClick = { preset = option },
                            enabled = !preparing,
                            label = { Text(stringResource(option.labelRes)) },
                            leadingIcon = if (selected) {
                                {
                                    Icon(
                                        painterResource(R.drawable.ic_check),
                                        contentDescription = null,
                                        modifier = Modifier.size(FilterChipDefaults.IconSize)
                                    )
                                }
                            } else {
                                null
                            }
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(preset.descriptionRes),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HorizontalDivider(Modifier.padding(vertical = 16.dp))
                PresetSummary(preset, picked?.size)
            }

            error?.let { ErrorCard(it.text()) }

            Hint(
                R.drawable.ic_lightbulb,
                stringResource(R.string.send_tip),
                Modifier.padding(horizontal = 4.dp)
            )
        }
    }

    // Reading + deflating a file can take a moment; keep it off the main thread.
    LaunchedEffect(preparing) {
        if (!preparing) return@LaunchedEffect
        val file = picked
        if (file == null) {
            preparing = false
            return@LaunchedEffect
        }
        val chosen = preset
        val result = withContext(Dispatchers.IO) {
            runCatching { SendSession.prepare(context, file, chosen) }
        }
        if (!preparing) return@LaunchedEffect // another file was chosen just now
        preparing = false
        result.onSuccess {
            picked = file.copy(size = it.originalSize.toLong()) // read in full, so known for sure
            it.start()
            keepScreenAwake(true)
            setBroadcastMode(true)
            session = it
        }.onFailure {
            error = SendFailure((it as? SendException)?.error ?: SendError.CANNOT_PREPARE, chosen)
        }
    }
}

/** The chosen file, or that there is none yet. */
@Composable
private fun FileSummary(file: PickedFile?) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer
        ) {
            Icon(
                painterResource(R.drawable.ic_draft),
                contentDescription = null,
                modifier = Modifier.padding(8.dp)
            )
        }
        if (file == null) {
            Text(
                stringResource(R.string.send_nothing_selected),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            Column {
                Text(file.name, style = MaterialTheme.typography.bodyLarge)
                Text(
                    file.size?.let { formatBytes(it) } ?: stringResource(R.string.size_unknown),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

/** The bar at the bottom of the screen: one wide button, which shows when it is [busy]. */
@Composable
private fun StartBar(busy: Boolean, enabled: Boolean, onStart: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
        Button(
            onClick = onStart,
            enabled = enabled,
            // A disabled button is faint on purpose, but while it is busy it has something to say.
            colors = if (busy) {
                ButtonDefaults.buttonColors(
                    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                    disabledContentColor = MaterialTheme.colorScheme.onSurface
                )
            } else {
                ButtonDefaults.buttonColors()
            },
            modifier = Modifier
                .semantics { liveRegion = LiveRegionMode.Polite } // screen readers hear it change
                .windowInsetsPadding(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)
                )
                .padding(16.dp)
                .fillMaxWidth()
                .heightIn(min = 56.dp)
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = LocalContentColor.current,
                    strokeWidth = 2.dp
                )
                Spacer(Modifier.width(12.dp))
                Text(stringResource(R.string.send_preparing))
            } else {
                ButtonLabel(R.drawable.ic_send, stringResource(R.string.send_start))
            }
        }
    }
}

/** An error, and the preset it happened with. */
private data class SendFailure(val error: SendError, val preset: Preset)

@Composable
private fun SendFailure.text(): String = when (error) {
    SendError.FILE_TOO_LARGE -> stringResource(R.string.error_file_too_large, SendSession.MAX_FILE_MEGABYTES)
    SendError.CANNOT_OPEN -> stringResource(R.string.error_open_file)
    SendError.EMPTY -> stringResource(R.string.error_file_empty)
    SendError.TOO_LARGE_FOR_PRESET ->
        stringResource(R.string.error_too_large_for_preset, stringResource(preset.labelRes))
    SendError.CANNOT_PREPARE -> stringResource(R.string.error_prepare)
}

@Composable
private fun PresetSummary(preset: Preset, fileSize: Long?) {
    // The broadcast switches the panel to its fastest mode, so that is the rate to quote.
    val maxRefresh = broadcastRefreshRate()
    val peak = preset.rawBytesPerSecond(maxRefresh)
    Column {
        StatRow(
            stringResource(R.string.summary_qr_code),
            stringResource(
                R.string.summary_qr_code_value,
                preset.qrVersion,
                preset.ecc.name,
                preset.blockSize
            )
        )
        StatRow(stringResource(R.string.codes_on_screen), preset.codesPerFrame.toString())
        StatRow(
            stringResource(R.string.summary_code_rate),
            stringResource(R.string.summary_code_rate_value, preset.codeFpsOn(maxRefresh), maxRefresh)
        )
        StatRow(stringResource(R.string.summary_peak), formatRate(peak))
        if (fileSize != null && fileSize > 0) {
            StatRow(stringResource(R.string.summary_best_time), formatDuration(fileSize / peak))
        }
    }
}

@Composable
private fun BroadcastView(session: SendSession, onStop: () -> Unit) {
    var refreshHz by remember { mutableStateOf(0f) }
    var hold by remember { mutableStateOf(0) }
    var codesPerSecond by remember { mutableStateOf(0f) }
    var shown by remember { mutableStateOf(0L) }
    var buffered by remember { mutableStateOf(0) }
    var codesFit by remember { mutableStateOf(true) }
    // Off by default: every row of stats is screen height the codes cannot use.
    var showStats by remember { mutableStateOf(false) }

    // Deliberately not Compose state: the view reference is written from AndroidView's factory
    // and only ever read from the polling loop below.
    val canvas = remember { AtomicReference<QrCanvasView?>(null) }

    LaunchedEffect(session) {
        while (true) {
            canvas.get()?.let {
                refreshHz = it.refreshHz
                hold = it.holdRefreshes
                codesPerSecond = it.codesPerSecond
                shown = it.codesShown
                codesFit = it.codesFit
            }
            buffered = session.factory.queueDepth()
            delay(400)
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
    ) {
        CodesAndDetails(Modifier.weight(1f)) {
            // White whatever the theme: the codes need the contrast, and a light margin around them.
            Box(Modifier.background(Color.White), contentAlignment = Alignment.Center) {
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        QrCanvasView(ctx).also { view ->
                            view.codesPerFrame = session.preset.codesPerFrame
                            view.maxCodeFps = session.preset.maxCodeFps
                            view.source = { session.factory.poll() }
                            view.recycler = { session.factory.recycle(it) }
                            canvas.set(view)
                        }
                    }
                )
                if (!codesFit) {
                    Text(
                        stringResource(R.string.broadcast_no_room),
                        modifier = Modifier.padding(16.dp),
                        color = Color.Black, // on the white above
                        textAlign = TextAlign.Center
                    )
                }
            }

            if (showStats) {
                Column(
                    Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    Text(session.file.name, style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    StatRow(
                        stringResource(R.string.broadcast_size),
                        if (session.compressed) {
                            stringResource(
                                R.string.broadcast_size_packed,
                                formatBytes(session.originalSize.toLong()),
                                formatBytes(session.payloadSize.toLong())
                            )
                        } else {
                            formatBytes(session.originalSize.toLong())
                        }
                    )
                    StatRow(
                        stringResource(R.string.broadcast_qr),
                        pluralStringResource(
                            R.plurals.broadcast_qr_value,
                            session.blockCount,
                            session.preset.qrVersion,
                            session.preset.ecc.name,
                            session.preset.codesPerFrame,
                            session.blockCount
                        )
                    )
                    StatRow(
                        stringResource(R.string.broadcast_display),
                        pluralStringResource(R.plurals.broadcast_display_value, hold, refreshHz, hold)
                    )
                    StatRow(
                        stringResource(R.string.codes_on_screen),
                        stringResource(R.string.broadcast_codes_value, codesPerSecond, shown)
                    )
                    StatRow(
                        stringResource(R.string.broadcast_raw_rate),
                        formatRate(codesPerSecond.toDouble() * session.preset.blockSize)
                    )
                    StatRow(
                        stringResource(R.string.broadcast_buffer),
                        stringResource(R.string.broadcast_buffer_value, buffered)
                    )
                    StatRow(
                        stringResource(R.string.broadcast_full_pass),
                        formatDuration(session.secondsPerPass(codesPerSecond))
                    )
                }
            }
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = { showStats = !showStats },
                modifier = Modifier.weight(1f)
            ) {
                Text(
                    stringResource(
                        if (showStats) R.string.broadcast_hide_details else R.string.broadcast_show_details
                    )
                )
            }
            Button(onClick = onStop, modifier = Modifier.weight(1f)) {
                ButtonLabel(R.drawable.ic_stop, stringResource(R.string.broadcast_stop))
            }
        }
    }
}

/**
 * The codes, and below them the details if there are any -- or beside them in a wide window, where
 * height is what the codes are short of. The details get two fifths of the room at most, and have
 * to scroll within that.
 */
@Composable
private fun CodesAndDetails(modifier: Modifier, content: @Composable () -> Unit) {
    Layout(content, modifier) { measurables, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val beside = width > height
        val details = measurables.getOrNull(1)?.measure(
            if (beside) {
                Constraints(minWidth = width * 2 / 5, maxWidth = width * 2 / 5, maxHeight = height)
            } else {
                Constraints(minWidth = width, maxWidth = width, maxHeight = height * 2 / 5)
            }
        )
        val codes = measurables[0].measure(
            Constraints.fixed(
                if (beside) width - (details?.width ?: 0) else width,
                if (beside) height else height - (details?.height ?: 0)
            )
        )
        layout(width, height) {
            codes.placeRelative(0, 0)
            details?.placeRelative(if (beside) codes.width else 0, if (beside) 0 else codes.height)
        }
    }
}
