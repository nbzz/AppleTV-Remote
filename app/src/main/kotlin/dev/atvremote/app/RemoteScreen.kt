package dev.atvremote.app

import android.content.res.Configuration
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.selected
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Tune
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.material.icons.filled.Backspace
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.foundation.Image
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.activity.compose.BackHandler
import dev.atvremote.protocol.mrp.NowPlaying
import dev.atvremote.protocol.mrp.PlaybackState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerEvent
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import dev.atvremote.protocol.companion.AppInfo
import dev.atvremote.protocol.companion.Button
import dev.atvremote.protocol.discovery.AppleTvDevice
import kotlinx.coroutines.delay
import kotlin.math.absoluteValue

// combinedClickable, for the power button's tap-versus-hold split.
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RemoteScreen(device: AppleTvDevice, state: UiState, vm: RemoteViewModel) {
    var padOptions by remember { mutableStateOf(false) }
    if (padOptions) {
        PadSettingsDialog(state.padSettings, vm::setPadSettings) { padOptions = false }
    }
    val landscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    val panel = state.panel.forLayout(landscape)
    val keyboardOpen = panel == RemotePanel.KEYBOARD
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    // Keep a draft across panel switches, never across TV fields or devices.
    var draft by remember(device.credentialKey, state.fieldToken) { mutableStateOf("") }

    fun switchTo(target: RemotePanel) {
        if (keyboardOpen) {
            focus.clearFocus()
            keyboard?.hide()
        }
        vm.togglePanel(target)
    }

    BackHandler(enabled = state.panel != RemotePanel.REMOTE) { vm.closePanel(state.panel) }
    LaunchedEffect(panel, state.offline, state.reconnecting) {
        if (panel == RemotePanel.APPS && state.apps.isEmpty() && !state.offline && !state.reconnecting) {
            vm.loadApps()
        }
    }
    // A hold has no on-screen feedback of its own, so the buzz is the only
    // signal that it registered rather than a tap.
    val haptics = LocalHapticFeedback.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.systemBars)
            .imePadding()
            .padding(horizontal = 20.dp, vertical = 12.dp),
    ) {
        // ---- header ----
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.cd_disconnect),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable { vm.disconnect() }
                    .padding(8.dp),
            )
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    device.name,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                val subtitle = when {
                    state.reconnecting -> stringResource(R.string.reconnecting)
                    state.offline -> stringResource(R.string.offline)
                    state.capabilities?.volume == true && state.volume != null ->
                        stringResource(R.string.volume_percent, (state.volume * 100).toInt())
                    else -> stringResource(R.string.connected)
                }
                Text(
                    subtitle,
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(
                Icons.Default.Tune,
                contentDescription = stringResource(R.string.pad_settings),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .clickable { padOptions = true }
                    .padding(8.dp),
            )
            PanelButton(Icons.Default.Keyboard, stringResource(R.string.cd_keyboard), keyboardOpen) {
                switchTo(RemotePanel.KEYBOARD)
            }
            if (!landscape) {
                Spacer(Modifier.width(4.dp))
                PanelButton(Icons.Default.Apps, stringResource(R.string.cd_apps), panel == RemotePanel.APPS) {
                    switchTo(RemotePanel.APPS)
                }
            }
            Spacer(Modifier.width(4.dp))
            // A tap opens Control Centre, which is what the remote's own power
            // button does — sleeping outright, with no confirmation and no way
            // back, is not what pressing power on a remote means. Sleep lives
            // inside that panel; waking does not, since a sleeping TV has no
            // panel to open, so it stays on the hold.
            Icon(
                Icons.Default.PowerSettingsNew,
                contentDescription = stringResource(R.string.cd_power),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .size(40.dp)
                    .clip(CircleShape)
                    .combinedClickable(
                        onClick = { vm.holdHome() },
                        onLongClick = {
                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                            vm.wake()
                        },
                    )
                    .padding(8.dp),
            )
        }

        state.error?.let { message ->
            Spacer(Modifier.height(8.dp))
            ErrorBanner(message) { vm.dismissError() }
        }

        when (panel) {
            RemotePanel.APPS -> AppGrid(
                state, vm, Modifier.weight(1f).padding(top = 16.dp),
                columns = if (landscape) 5 else 3,
            )
            RemotePanel.KEYBOARD -> BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                // Fill the area above the IME. Allow scrolling on shorter
                // displays instead of clipping the controls below the field.
                Column(
                    Modifier.verticalScroll(rememberScrollState()).heightIn(min = maxHeight)
                        .padding(top = 16.dp, bottom = 12.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    TextEntry(state, vm, draft) { draft = it }
                    if (!landscape) {
                        if (state.currentMedia != null) {
                            Spacer(Modifier.height(12.dp))
                            NowPlayingSection(device, state, vm)
                        }
                        Spacer(Modifier.height(12.dp))
                        TransportRow(state, vm)
                        if (state.capabilities?.volume == true) {
                            Spacer(Modifier.height(12.dp))
                            VolumeRow(vm)
                        }
                    }
                }
            }
            RemotePanel.REMOTE -> {
                // Let the gaps absorb the extra height of a full poster.
                val padWeight = if (state.currentMedia != null) 11.5f else 10f
                Spacer(Modifier.weight(1f))
                NowPlayingSection(device, state, vm)
                Spacer(Modifier.weight(1f))
                Box(
                    modifier = Modifier.weight(padWeight).fillMaxWidth().animateContentSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    TouchPad(
                        modifier = Modifier.fillMaxSize(),
                        settings = state.padSettings,
                        playing = state.activePlayer,
                        vm = vm,
                    )
                }
                Spacer(Modifier.weight(1f))
                TransportRow(state, vm)
                if (state.capabilities?.volume == true) {
                    Spacer(Modifier.weight(1f))
                    VolumeRow(vm)
                }
                Spacer(Modifier.weight(1f))
                Spacer(Modifier.height(12.dp))
            }
        }
    }
}

@Composable
private fun PanelButton(icon: ImageVector, label: String, active: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Icon(
        icon,
        contentDescription = label,
        tint = if (active) colors.primary else colors.onSurfaceVariant,
        modifier = Modifier.size(40.dp).clip(CircleShape)
            .background(if (active) colors.primary.copy(alpha = 0.10f) else Color.Transparent)
            .semantics { selected = active }
            .clickable(role = Role.Button, onClick = onClick)
            .padding(8.dp),
    )
}

@Composable
private fun NowPlayingSection(
    device: AppleTvDevice,
    state: UiState,
    vm: RemoteViewModel,
) {
    if (state.airplayPaired) NowPlayingCard(state, state.currentMedia ?: NowPlaying(), vm)
    else EnableNowPlaying(device, state, vm)
}

@Composable
private fun TransportRow(state: UiState, vm: RemoteViewModel) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        RoundButton(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.menu)) { vm.press(Button.MENU) }

        // One button toggles playback, so it shows the action it will
        // perform. Without now-playing there is no state to reflect, and
        // it falls back to the play glyph.
        val isPlaying = state.nowPlaying?.playbackState == PlaybackState.PLAYING
        RoundButton(
            icon = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
            description = stringResource(if (isPlaying) R.string.pause else R.string.play),
        ) { vm.press(Button.PLAY_PAUSE) }

        RoundButton(Icons.Default.Home, stringResource(R.string.home)) { vm.press(Button.HOME) }
    }
}

@Composable
private fun VolumeRow(vm: RemoteViewModel) {
    val haptics = LocalHapticFeedback.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // A touch taller than the icon alone so the row balances against the
        // 64 dp transport buttons above it instead of looking squeezed.
        PillButton(Icons.Default.VolumeDown, stringResource(R.string.volume_down), Modifier.weight(1f).height(52.dp)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            vm.volumeDown()
        }
        PillButton(Icons.Default.VolumeUp, stringResource(R.string.volume_up), Modifier.weight(1f).height(52.dp)) {
            haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            vm.volumeUp()
        }
    }
}

/** Sample the current dimensions and playback guard once per gesture. */
@Composable
private fun TouchPad(
    modifier: Modifier,
    settings: PadSettings,
    playing: Boolean,
    vm: RemoteViewModel,
) {
    val haptics = LocalHapticFeedback.current
    val guard by rememberUpdatedState(playing)
    val select = stringResource(R.string.pad_select)
    val directions = listOf(
        Button.UP to stringResource(R.string.cd_up),
        Button.DOWN to stringResource(R.string.cd_down),
        Button.LEFT to stringResource(R.string.cd_left),
        Button.RIGHT to stringResource(R.string.cd_right),
    )

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center,
    ) {
        val side = minOf(maxWidth, maxHeight)
        val chevron = (side * 0.09f).coerceAtMost(30.dp)

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(side)
                .clip(RoundedCornerShape(28.dp))
                .background(MaterialTheme.colorScheme.surface)
                .semantics {
                    role = Role.Button
                    onClick(select) { vm.padSender()(PadAction.Tap(Button.SELECT)); true }
                    onLongClick { vm.hold(Button.SELECT); true }
                    customActions = directions.map { (key, label) ->
                        CustomAccessibilityAction(label) { vm.padSender()(PadAction.Tap(key)); true }
                    }
                }
                .pointerInput(settings, vm) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val start = down.position
                        val key = padKey(start.x, start.y, size.width.toFloat(), size.height.toFloat())
                        val contact = PadContact(
                            size.width / density, size.height / density, start.x / density, start.y / density,
                        )
                        val sender = vm.padSender()
                        val gesture = PadGesture(key, down.uptimeMillis, settings, contact, guard) { action ->
                            sender(action)
                            if (action is PadAction.Tap || action is PadAction.Down) {
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                        down.consume()
                        var ended = false
                        var time = down.uptimeMillis
                        fun handle(event: PointerEvent) {
                            val change = event.changes.singleOrNull()
                            if (change == null || change.id != down.id || change.isConsumed) {
                                ended = true
                                return
                            }
                            time = change.uptimeMillis
                            val delta = (change.position - start) / density
                            gesture.move(delta.x, delta.y, time)
                            change.consume()
                            if (!change.pressed) {
                                gesture.finish(time)
                                ended = true
                            }
                        }
                        try {
                            val timeout = gesture.holdDelay(viewConfiguration.longPressTimeoutMillis)
                            val decided = withTimeoutOrNull(timeout) {
                                while (!ended && gesture.pending) handle(awaitPointerEvent())
                                true
                            }
                            if (decided == null) gesture.hold()
                            while (!ended) handle(awaitPointerEvent())
                        } finally {
                            // Includes keyboard/drawer transitions, multi-touch and system cancellation.
                            gesture.finish(time, cancelled = true)
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            // Visual affordances only: the centre circle and the rim chevrons.
            Box(
                modifier = Modifier
                    .size(side * 0.6f)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)),
            )
            Icon(
                Icons.Default.KeyboardArrowUp,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.TopCenter).padding(top = side * 0.02f).size(chevron),
            )
            Icon(
                Icons.Default.KeyboardArrowDown,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = side * 0.02f).size(chevron),
            )
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowLeft,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.CenterStart).padding(start = side * 0.02f).size(chevron),
            )
            Icon(
                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = side * 0.02f).size(chevron),
            )
        }
    }
}

/**
 * Fire [onStep] once on touch-down, then keep repeating while the finger stays
 * down — first repeat after [firstDelayMs], then every [stepDelayMs]. How the
 * volume keys step without being tapped over and over.
 */
private fun Modifier.repeatOnHold(
    firstDelayMs: Long = 400,
    stepDelayMs: Long = 150,
    onStep: () -> Unit,
): Modifier = pointerInput(Unit) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        onStep()
        var steps = 1
        while (true) {
            val event = awaitPointerEvent()
            val change = event.changes.firstOrNull() ?: break
            val heldFor = (change.uptimeMillis - down.uptimeMillis - firstDelayMs)
                .coerceAtLeast(0L)
            val target = 1 + (heldFor / stepDelayMs).toInt()
            while (steps < target) {
                onStep()
                steps++
            }
            if (!change.pressed) break
            change.consume()
        }
    }
}

@Composable
private fun RoundButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .size(64.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            icon,
            contentDescription = description,
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(26.dp),
        )
    }
}

/**
 * Text entry for the focused field on the Apple TV.
 *
 * Text is pushed on submit rather than per keystroke: each send restarts the
 * RTI session to read authoritative state, so per-character sends would be both
 * slow and racy.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TextEntry(state: UiState, vm: RemoteViewModel, draft: String, onDraft: (String) -> Unit) {
    val focusRequester = remember { FocusRequester() }
    val imeVisible = WindowInsets.isImeVisible
    var imeWasVisible by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { focusRequester.requestFocus() }
    LaunchedEffect(imeVisible) {
        if (imeVisible) imeWasVisible = true
        else if (imeWasVisible) vm.closePanel(RemotePanel.KEYBOARD)
    }

    val fieldText = state.fieldText
    val canSend = draft.isNotEmpty() && fieldText != null && !state.checkingField
    fun submit() {
        if (!canSend) return
        vm.handleRemoteCommand(RemoteCommand.SendText(draft), state.fieldToken)
        onDraft("")
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = draft,
                onValueChange = onDraft,
                modifier = Modifier
                    .weight(1f)
                    .focusRequester(focusRequester),
                singleLine = true,
                placeholder = { Text(stringResource(R.string.type_on_tv)) },
                keyboardOptions = KeyboardOptions(
                    imeAction = if (fieldText == null) ImeAction.Done else ImeAction.Send,
                ),
                keyboardActions = KeyboardActions(
                    onSend = { submit() },
                    onDone = { vm.closePanel(RemotePanel.KEYBOARD) },
                ),
            )
            if (canSend) {
                Spacer(Modifier.width(8.dp))
                TextAction(Icons.Default.Send, stringResource(R.string.send_text)) { submit() }
            }
            if (!fieldText.isNullOrEmpty() && !state.checkingField) {
                Spacer(Modifier.width(4.dp))
                TextAction(Icons.Default.Backspace, stringResource(R.string.clear_field)) {
                    vm.handleRemoteCommand(RemoteCommand.ClearText, state.fieldToken)
                }
            }
        }

        Spacer(Modifier.height(6.dp))
        val status = when {
            state.checkingField -> stringResource(R.string.checking_field)
            fieldText == null -> stringResource(R.string.no_field)
            fieldText.isEmpty() -> stringResource(R.string.field_empty)
            else -> stringResource(R.string.field_is, fieldText)
        }
        Text(
            status,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TextAction(icon: ImageVector, description: String, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.surface)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun NowPlayingCard(state: UiState, playing: NowPlaying, vm: RemoteViewModel) {
    val labels = remember(playing.title, playing.artist) { playing.mediaLabels() }
    val colors = MaterialTheme.colorScheme
    val artwork = state.artwork?.takeIf { playing.isActive }
    val buttonCount = listOf(state.canRewind, state.canForward, state.canPrevious, state.canNext).count { it }
    val fontScale = LocalDensity.current.fontScale
    BoxWithConstraints(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(colors.surface)
            .padding(vertical = if (buttonCount > 0) 10.dp else 12.dp),
    ) {
        val margin = 12.dp
        val inlineWidth = inlineArtworkWidth(maxWidth - margin * 2, buttonCount, fontScale)
        val inset = if (inlineWidth == null) 0.dp else mediaControlInset
        val imageSize = when {
            artwork != null -> artworkSize(artwork.width, artwork.height, inlineWidth)
            !playing.isActive -> DpSize(48.dp, 48.dp)
            labels.episodeNumber != null -> artworkSize(2, 3, inlineWidth)
            else -> DpSize(76.dp, 76.dp)
        }
        Column(Modifier.padding(start = margin, end = margin - inset)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(imageSize)
                        .clip(RoundedCornerShape(if (inlineWidth != null) 12.dp else 9.dp))
                        .background(colors.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    if (artwork != null) {
                        Image(
                            bitmap = artwork.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(Icons.Default.MusicNote, contentDescription = null, tint = colors.onSurfaceVariant)
                    }
                }
                Spacer(Modifier.width(mediaColumnGap - inset))
                Column(Modifier.weight(1f)) {
                    MediaHeading(playing, labels, Modifier.padding(horizontal = inset))
                    if (inlineWidth != null) PlaybackControls(state, vm)
                }
            }
            if (inlineWidth == null && buttonCount > 0) PlaybackControls(state, vm)
        }
    }
}

@Composable
private fun MediaHeading(playing: NowPlaying, labels: MediaLabels, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        val stateLabel = when (playing.playbackState) {
            PlaybackState.SEEKING -> stringResource(R.string.state_seeking)
            PlaybackState.INTERRUPTED -> stringResource(R.string.state_interrupted)
            else -> null
        }
        val caption = listOfNotNull(playing.appName, stateLabel, labels.episodeNumber).joinToString(" · ")
        if (caption.isNotBlank()) {
            Text(
                caption, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium,
                color = colors.onSurfaceVariant, maxLines = if (labels.episodeNumber != null) 2 else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            labels.title ?: stringResource(if (playing.isActive) R.string.now_playing else R.string.nothing_playing),
            fontSize = if (playing.isActive) 18.sp else 15.sp,
            lineHeight = 24.sp, fontWeight = FontWeight.SemiBold,
            color = colors.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        labels.detail?.let {
            Text(
                it, fontSize = 14.sp, lineHeight = 19.sp,
                color = colors.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PlaybackControls(state: UiState, vm: RemoteViewModel) {
    if (state.canRewind && state.canForward) {
        PlaybackProgress(state, vm, Modifier.fillMaxWidth().padding(horizontal = mediaControlInset))
    } else {
        Spacer(Modifier.height(6.dp))
    }
    fun send(button: MediaButton) = vm.handleRemoteCommand(button.command, state.mediaToken)
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
        if (state.canPrevious) {
            TransportButton(Icons.Default.SkipPrevious, stringResource(R.string.previous_track)) { send(MediaButton.PREVIOUS) }
        }
        if (state.canRewind) {
            TransportButton(Icons.Default.Replay10, stringResource(R.string.skip_back)) { send(MediaButton.REWIND) }
        }
        if (state.canForward) {
            TransportButton(Icons.Default.Forward10, stringResource(R.string.skip_forward)) { send(MediaButton.FORWARD) }
        }
        if (state.canNext) {
            TransportButton(Icons.Default.SkipNext, stringResource(R.string.next_track)) { send(MediaButton.NEXT) }
        }
    }
}

/** Tick only this row. A drag updates the preview and sends one command on release. */
@Composable
private fun PlaybackProgress(state: UiState, vm: RemoteViewModel, modifier: Modifier) {
    // Without duration there is no honest percentage to show. Keep a labelled
    // spring-centred relative control until the TV supplies a timeline.
    val duration = state.currentMedia?.position?.second?.takeIf { state.canSeek }
    var position by remember(state.mediaToken, state.playhead, state.playheadAt, state.playheadRate, duration) {
        mutableStateOf(state.positionNow())
    }
    LaunchedEffect(state.mediaToken, state.playhead, state.playheadAt, state.playheadRate, duration) {
        while (duration != null && state.playheadRate > 0) {
            delay(500)
            position = state.positionNow()
        }
    }

    fun commit(fraction: Float) {
        val command = if (duration == null) RemoteCommand.Skip(relativeSeconds(fraction).toDouble())
            else RemoteCommand.SeekTo(fraction.coerceIn(0f, 1f) * duration)
        vm.handleRemoteCommand(command, state.mediaToken)
    }
    var scrubbing by remember(state.mediaToken, duration) { mutableStateOf<Float?>(null) }
    val fraction = scrubbing ?: if (duration == null) 0.5f
        else ((position ?: return) / duration).toFloat().coerceIn(0f, 1f)
    val colors = MaterialTheme.colorScheme
    val trackColor = colors.onSurface.copy(alpha = 0.14f)
    val fillColor = colors.onSurface

    Column(
        modifier.heightIn(min = 48.dp)
            .semantics(mergeDescendants = true) {
                progressBarRangeInfo = if (duration == null)
                    ProgressBarRangeInfo(relativeSeconds(fraction).toFloat(), -60f..60f)
                else ProgressBarRangeInfo(fraction, 0f..1f)
                setProgress { value ->
                    commit(if (duration == null) value / 120f + 0.5f else value)
                    true
                }
            }
            .pointerInput(state.mediaToken, duration) {
                detectTapGestures {
                    commit(it.x / size.width)
                }
            }
            .pointerInput(state.mediaToken, duration) {
                detectHorizontalDragGestures(
                    onDragStart = { scrubbing = (it.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = {
                        scrubbing?.let { commit(it) }
                        scrubbing = null
                    },
                    onDragCancel = { scrubbing = null },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        scrubbing = (change.position.x / size.width).coerceIn(0f, 1f)
                    },
                )
            },
        verticalArrangement = Arrangement.Center,
    ) {
        Canvas(Modifier.fillMaxWidth().height(4.dp)) {
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(color = trackColor, cornerRadius = radius)
            val origin = if (duration == null) 0.5f else 0f
            drawRoundRect(
                color = fillColor, topLeft = Offset(size.width * minOf(origin, fraction), 0f),
                size = Size(size.width * kotlin.math.abs(fraction - origin), size.height), cornerRadius = radius,
            )
            drawCircle(
                color = fillColor, radius = (if (scrubbing == null) 5.dp else 7.dp).toPx(),
                center = Offset(size.width * fraction, size.height / 2),
            )
        }
        Spacer(Modifier.height(6.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            @Composable
            fun label(value: String) {
                Text(value, fontSize = 12.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
            }
            if (duration == null) {
                label(stringResource(R.string.relative_seconds, -60))
                label(if (scrubbing == null) stringResource(R.string.relative_seek)
                    else stringResource(R.string.relative_seconds, relativeSeconds(fraction)))
                label(stringResource(R.string.relative_seconds, 60))
            } else {
                val shown = scrubbing?.let { it * duration } ?: position ?: return@Row
                label(formatTime(shown))
                label("-" + formatTime(duration - shown))
            }
        }
    }
}

private fun formatTime(seconds: Double): String {
    val total = seconds.coerceAtLeast(0.0).toInt()
    val hours = total / 3600
    return if (hours > 0) "%d:%02d:%02d".format(hours, total % 3600 / 60, total % 60)
    else "%d:%02d".format(total / 60, total % 60)
}

@Composable
private fun RowScope.TransportButton(icon: ImageVector, description: String, onClick: () -> Unit) {
    val ink = MaterialTheme.colorScheme.onSurface
    // Keep 48 dp of touch height around the lighter, inset button face.
    Box(
        Modifier.weight(1f).height(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = mediaControlInset, vertical = 2.dp)
            .background(ink.copy(alpha = 0.06f), RoundedCornerShape(12.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, description, tint = ink, modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun PillButton(
    icon: ImageVector,
    label: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.primaryContainer)
            .repeatOnHold(onStep = onClick)
            .semantics {
                role = Role.Button
                onClick { onClick(); true }
            }
            .padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = label,
            tint = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.size(24.dp),
        )
    }
}

@Composable
private fun EnableNowPlaying(
    device: dev.atvremote.protocol.discovery.AppleTvDevice,
    state: UiState,
    vm: RemoteViewModel,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surface)
            .clickable(enabled = !state.busy) { vm.startAirPlayPairing(device) }
            .padding(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            Icons.Default.MusicNote,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(18.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.show_playing),
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Text(
                stringResource(R.string.needs_second_pairing),
                fontSize = 11.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Text(
            if (state.busy) "…" else stringResource(R.string.set_up),
            fontSize = 12.sp,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun AppGrid(state: UiState, vm: RemoteViewModel, modifier: Modifier = Modifier, columns: Int = 3) {
    if (state.apps.isEmpty()) {
        Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            Text(
                stringResource(R.string.loading_apps),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    LazyVerticalGrid(
        columns = GridCells.Fixed(columns),
        modifier = modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        items(state.apps, key = { it.bundleId }) { app ->
            AppTile(app) { vm.launchApp(app.bundleId) }
        }
    }
}

/**
 * One app, drawn as a tvOS-shaped tile.
 *
 * Real artwork is fetched in the background and takes a moment to arrive, so
 * every tile starts as initials over a colour derived from its bundle id. That
 * stand-in is also the permanent answer for anything the store does not know,
 * which covers the built-in apps.
 */
@Composable
private fun AppTile(app: AppInfo, onClick: () -> Unit) {
    // tvOS icons are landscape, 400x240, and the shelf reads wrong at 1:1.
    val hue = (app.bundleId.hashCode().absoluteValue % 360).toFloat()
    val tile = Brush.linearGradient(
        listOf(Color.hsv(hue, 0.45f, 0.62f), Color.hsv((hue + 26f) % 360f, 0.55f, 0.42f))
    )

    // Apple's own apps are drawn from bundled artwork and never fetched; they
    // are in no catalogue, and the tile is the same 5:3 either way.
    val bundled = remember(app.bundleId) { appleIcon(app.bundleId) }
    val lookupId = remember(app.bundleId) { storeBundleId(app.bundleId) }
    val context = LocalContext.current
    var artwork by remember(app.bundleId) { mutableStateOf<AppArtwork?>(null) }
    LaunchedEffect(app.bundleId) {
        if (lookupId != null) artwork = AppIcons.load(context, app.name, lookupId)
    }

    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(5f / 3f)
                .clip(RoundedCornerShape(10.dp))
                .background(tile)
                .clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) {
            val icon = artwork
            when {
                bundled != null -> Image(
                    painter = painterResource(bundled),
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )

                // Fetched artwork replaces the initials once it lands.
                icon != null -> Image(
                    bitmap = icon.bitmap.asImageBitmap(),
                    contentDescription = null,
                    contentScale = if (icon.wide) ContentScale.Crop else ContentScale.Fit,
                    modifier = if (icon.wide) Modifier.fillMaxSize()
                    else Modifier.fillMaxHeight().padding(vertical = 7.dp),
                )

                else -> Text(
                    initials(app.name),
                    fontSize = 20.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                )
            }
        }

        Spacer(Modifier.height(5.dp))

        Text(
            app.name,
            fontSize = 11.sp,
            lineHeight = 16.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
        )
    }
}

/** Up to two letters, the way a contact avatar reduces a name. */
private fun initials(name: String): String {
    val words = name.split(' ', '-', '+').filter { it.isNotBlank() }
    return when {
        words.isEmpty() -> "?"
        words.size == 1 -> words[0].take(2).uppercase()
        else -> (words[0].take(1) + words[1].take(1)).uppercase()
    }
}
