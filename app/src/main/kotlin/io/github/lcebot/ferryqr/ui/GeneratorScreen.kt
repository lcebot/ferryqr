@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.constrainWidth
import androidx.compose.ui.unit.dp
import androidx.compose.ui.util.lerp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.ferryqr.LongCodeEnlarge
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.generate.CodeDrawing
import io.github.lcebot.ferryqr.generate.CodeProblem
import io.github.lcebot.ferryqr.generate.CodeType
import io.github.lcebot.ferryqr.generate.Generated
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long the format picker waits for the keyboard to start going down before it opens anyway. */
private const val KEYBOARD_CLOSE_TIMEOUT_MS = 300L

private val GAP = 12.dp

/** The page's margin at its sides and at its bottom. */
private val PAGE_PADDING = 16.dp

/** The space between format chips. */
private val CHIP_GAP = 8.dp

/** How far the preview's frame keeps the code's white card inside it. */
private val PREVIEW_INSET = 12.dp

@Composable
fun GeneratorScreen(onBack: () -> Unit) {
    val activity = LocalActivity.current
    val haptics = rememberHaptics()
    val snackbar = remember { SnackbarHostState() }
    // Handing the text to an app is followed as a result card's actions are, though the page stays.
    // An app waiting for the module only says why it cannot take the text.
    val results = rememberActionResultHandler(snackbar)
    val onSend: (SendApp) -> Unit = { app ->
        val refusal = app.refusal
        if (refusal != null) results.refuse(refusal) else activity?.let { results.run(it, app.action) }
    }
    val settings = rememberAppSettings()
    val state = rememberGeneratorState(settings)
    val enlarge by settings.longCodeEnlarge.flow.collectAsStateWithLifecycle()
    var picking by remember { mutableStateOf(false) }
    val openAfterKeyboard = rememberOpenAfterKeyboard()
    val openPicker = { openAfterKeyboard { picking = true } }

    if (picking) {
        FormatPickerSheet(
            text = state.field.text.toString(),
            selected = state.chosen,
            original = null,
            onPick = { picked -> state.choose(picked) },
            onDismiss = { picking = false },
        )
    }

    val clearButton: @Composable () -> Unit = {
        IconButton(onClick = { haptics.tap(); state.field.clearText() }, shapes = IconButtonDefaults.shapes()) {
            Icon(painterResource(R.drawable.ic_close), stringResource(R.string.generate_clear))
        }
    }
    // The clear button fades and grows in with the first character and goes the same way when the
    // text is cleared, keeping its place in the field until it has gone.
    val clearShown = updateTransition(state.hasText, label = "clear")
    val clearPlace = clearShown.currentState || clearShown.targetState
    val clearFade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val clearScale = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    val clearArriving: @Composable () -> Unit = {
        clearShown.AnimatedVisibility(
            visible = { it },
            enter = fadeIn(clearFade) + scaleIn(clearScale),
            exit = fadeOut(clearFade) + scaleOut(clearScale),
        ) {
            clearButton()
        }
    }
    // The text field one line tall or more, measured but never shown, which tells how much room the
    // field takes at the current font size.
    val probeState = remember { TextFieldState() }

    // How far the snackbar rises above the bottom of the layout so it stays clear of the toolbar,
    // which the layout works out as it places it; the snackbar's own padding then keeps it apart.
    val snackbarLift = remember { mutableIntStateOf(0) }
    Scaffold(
        topBar = {
            // The page never scrolls, so a collapsing app bar would only take space away from the code.
            TopAppBar(
                title = { Text(stringResource(R.string.generate_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                navigationIcon = {
                    IconButton(onClick = { haptics.tap(); onBack() }, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
            )
        },
    ) { padding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .padding(horizontal = PAGE_PADDING)
                .padding(bottom = PAGE_PADDING),
        ) {
            // Turned sideways, the screen has too little height for the code above the controls, so the
            // code takes one half of the width, as tall as the screen lets it be, and the controls the other.
            val sideBySide = maxWidth > maxHeight
            // The width of the controls, and sideways also of the code beside them.
            val toolbarRoom = if (sideBySide) (maxWidth - GAP) / 2 else maxWidth
            val fieldError = unfitMessage(state.unfit, state.made?.type ?: state.type)
            GeneratorLayout(
                sideBySide = sideBySide,
                gap = GAP,
                // The chips scroll to the screen's edge on each side they reach it: upright on both,
                // and sideways only at the end, since the code is beside them at the start.
                chips = {
                    FormatChips(state, edgeStart = if (sideBySide) 0.dp else PAGE_PADDING, edgeEnd = PAGE_PADDING, onMore = openPicker)
                },
                code = { GeneratorCodeArea(state, enlarge, onChangeFormat = openPicker) },
                toolbar = { GeneratorToolbar(state, toolbarRoom, onSend, results::message) },
                field = { lines ->
                    GeneratorField(
                        state = state.field,
                        lines = lines,
                        error = fieldError,
                        trailing = if (clearPlace) clearArriving else null,
                    )
                },
                fieldProbe = { lines ->
                    GeneratorField(
                        state = probeState,
                        lines = lines,
                        error = fieldError,
                        trailing = if (clearPlace) clearButton else null,
                        probe = true,
                    )
                },
                onSnackbarLift = { snackbarLift.intValue = it },
                modifier = Modifier.fillMaxSize(),
            )
            // Over the page rather than in the scaffold's slot, so it can keep to the code's half when
            // the code is beside the controls: that half has nothing along its bottom edge, while the
            // controls end in the text field there. Upright, it rises above the toolbar. The keyboard
            // would cover it, so it rises with the keyboard too.
            SnackbarHost(
                snackbar,
                Modifier
                    .align(if (sideBySide) Alignment.BottomStart else Alignment.BottomCenter)
                    .then(if (sideBySide) Modifier.width(toolbarRoom) else Modifier)
                    .windowInsetsPadding(WindowInsets.ime)
                    .offset { IntOffset(0, -snackbarLift.intValue) },
            )
        }
    }
}

/**
 * Runs what it is given with the keyboard sent down first, as the format picker opens. The picker is
 * a sheet in a window of its own: opened over the keyboard, it would take focus from the page, and
 * the keyboard would leave without the page following it, so the code would jump to its new size.
 * Closed from the page while it still has focus, the keyboard goes down with the page settling as
 * usual, and the sheet rises as soon as the keyboard is on its way, so both move at once.
 */
@Composable
private fun rememberOpenAfterKeyboard(): (open: () -> Unit) -> Unit {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val ime = WindowInsets.ime
    val imeTarget = WindowInsets.imeAnimationTarget
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    return remember<(() -> Unit) -> Unit>(keyboard, focus, ime, imeTarget, density, scope) {
        { open ->
            if (ime.getBottom(density) == 0) {
                open()
            } else {
                focus.clearFocus()
                keyboard?.hide()
                scope.launch {
                    withTimeoutOrNull(KEYBOARD_CLOSE_TIMEOUT_MS) {
                        snapshotFlow { imeTarget.getBottom(density) }.first { it == 0 }
                    }
                    open()
                }
            }
        }
    }
}

/**
 * The format chips, in a row that scrolls when they do not fit. It reaches past its own bounds by
 * [edgeStart] and [edgeEnd] to the screen's edges, keeping that much space inside the scroll, so the
 * chips rest where they would without it but scroll on to the edge rather than being cut off short
 * of it. [onMore] opens the picker with the other formats.
 */
@Composable
private fun FormatChips(state: GeneratorState, edgeStart: Dp, edgeEnd: Dp, onMore: () -> Unit) {
    val haptics = rememberHaptics()
    val chipFade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val chipResize = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
    val chosen = state.chosen
    val formatChip: @Composable (CodeType) -> Unit = { option ->
        FilterChip(
            selected = option == chosen,
            onClick = { haptics.step(); state.choose(option) },
            label = { Text(stringResource(option.label)) },
            modifier = Modifier.padding(start = CHIP_GAP).semantics { role = Role.RadioButton },
        )
    }
    // The format picked from the rest, which takes a chip of its own beside the common ones.
    val picked = updateTransition(chosen?.takeIf { it !in CodeType.COMMON }, label = "picked-format")
    val more = remember { BringIntoViewRequester() }
    // A format picked from the sheet opens its chip just before More, near the end of a row that
    // may already scroll, so the row follows More, and the chip with it, while the chip opens its
    // place. A chip shown from the start, as the format remembered, leaves the row where it is.
    LaunchedEffect(picked.targetState) {
        if (picked.targetState == null || picked.currentState == picked.targetState) return@LaunchedEffect
        do {
            more.bringIntoView()
            withFrameNanos {}
        } while (picked.isRunning)
    }
    // The automatic choice leads and names the format it uses; the common formats follow, with one
    // picked from the rest beside them while it is in use, and the rest one tap away. Only one
    // format is chosen at a time, so the chips are one group of radio buttons to screen readers, as
    // the picker's tiles are. Each chip after the first keeps its gap before it, so one that comes
    // and goes brings its gap along.
    Row(
        modifier = Modifier
            .layout { measurable, constraints ->
                val start = edgeStart.roundToPx()
                val end = edgeEnd.roundToPx()
                val maxWidth = if (constraints.hasBoundedWidth) constraints.maxWidth + start + end else Constraints.Infinity
                val row = measurable.measure(constraints.copy(maxWidth = maxWidth))
                layout(constraints.constrainWidth(row.width - start - end), row.height) {
                    row.placeRelative(-start, 0)
                }
            }
            .horizontalScroll(rememberScrollState())
            .padding(start = edgeStart)
            .selectableGroup(),
    ) {
        Labeled(R.string.format_auto_desc) {
            FilterChip(
                selected = chosen == null,
                onClick = { haptics.step(); state.choose(null) },
                label = {
                    // A new format's name fades in over the last as the chip takes its width, so the
                    // chips after it slide along rather than jump.
                    AnimatedContent(
                        targetState = state.automatic,
                        transitionSpec = { crossfadeResizing(chipFade, chipResize) },
                        contentAlignment = Alignment.CenterStart,
                        label = "auto-format",
                    ) { format ->
                        Text(stringResource(R.string.format_auto, stringResource(format.label)))
                    }
                },
                leadingIcon = {
                    Icon(painterResource(R.drawable.ic_lightbulb), contentDescription = null, modifier = Modifier.size(FilterChipDefaults.IconSize))
                },
                modifier = Modifier.semantics {
                    liveRegion = LiveRegionMode.Polite
                    role = Role.RadioButton
                },
            )
        }
        CodeType.COMMON.forEach { formatChip(it) }
        // The format picked from the rest fades in as it opens its place, and out as it closes it,
        // so the chip after it slides along rather than jumps.
        picked.AnimatedContent(
            transitionSpec = {
                (fadeIn(chipFade) + expandHorizontally(chipResize)) togetherWith
                    (fadeOut(chipFade) + shrinkHorizontally(chipResize)) using null
            },
            contentAlignment = Alignment.CenterStart,
        ) { extra ->
            if (extra != null) formatChip(extra)
        }
        // It opens the picker rather than being chosen, so it is an assist chip, which screen
        // readers announce as a button rather than as an unchecked option. Its label and icon take
        // the colour of the unselected formats beside it rather than an assist chip's own, so the
        // row reads as one set of options. As the last chip it holds the space at the row's end, so
        // bringing it into view brings that space too.
        AssistChip(
            onClick = { haptics.tap(); onMore() },
            modifier = Modifier
                .bringIntoViewRequester(more)
                .padding(start = CHIP_GAP, end = edgeEnd),
            label = { Text(stringResource(R.string.format_more)) },
            colors = AssistChipDefaults.assistChipColors(
                labelColor = MaterialTheme.colorScheme.onSurfaceVariant,
                trailingIconContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
            ),
            trailingIcon = {
                Icon(painterResource(R.drawable.ic_expand), contentDescription = null, modifier = Modifier.size(AssistChipDefaults.IconSize))
            },
        )
    }
}

/**
 * The code made from the text, or why there is none, with the hint under it, in the slot a result
 * card's code takes too. A tap opens the code over the whole window, as large as the window lets it
 * be, and a long press offers another format through [onChangeFormat], as on a result card; with too
 * little room, as with the keyboard up, a button stands in for the code. [enlarge] is how the
 * settings show a long code.
 */
@Composable
private fun GeneratorCodeArea(state: GeneratorState, enlarge: LongCodeEnlarge, onChangeFormat: () -> Unit) {
    val codeFade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val codeShape = MaterialTheme.shapes.large
    val drawing = state.made?.drawing
    // The format of the code shown, which the format chosen may have moved on from.
    val long = drawing?.type?.long == true
    val look = when {
        drawing == null || !long -> CodeLook.SQUARE
        enlarge == LongCodeEnlarge.TILT -> CodeLook.TILTED
        enlarge == LongCodeEnlarge.STRETCH -> CodeLook.STRETCHED
        // A long code that opens over the whole window when tapped is shown here as the strip it
        // is, as on a result card.
        else -> CodeLook.SQUARE
    }
    // The hint sits under the code: under the square a code takes at its own shape, or under the
    // whole area that a tilted or stretched code fills, moving between the two as the code changes
    // how it is drawn.
    val filling by animateFloatAsState(
        if (look == CodeLook.SQUARE) 0f else 1f,
        MaterialTheme.motionScheme.defaultSpatialSpec(),
        label = "hint-place",
    )
    val hintAlpha by animateFloatAsState(if (drawing != null) 1f else 0f, codeFade, label = "code-hint")
    // Kept from the hint's last measure, so the room left for the code is known while the button
    // stands in for both.
    var hintHeight by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val hintRoom = with(LocalDensity.current) { hintHeight.toDp() }
        // The code's white card sits inside the preview's frame.
        val side = minOf(maxWidth, maxHeight - CODE_HINT_GAP - hintRoom) - PREVIEW_INSET * 2
        CodeSlot(
            code = drawing?.base,
            long = long,
            side = side,
            shape = codeShape,
            tapLabel = stringResource(R.string.code_enlarge),
            onChangeFormat = onChangeFormat,
            modifier = Modifier.fillMaxSize(),
        ) { taps, place ->
            Layout(
                content = {
                    // A code drawn another way crossfades into the new one; drawn the same way, it is
                    // simply drawn again.
                    AnimatedContent(
                        targetState = ShownCode(look, drawing),
                        contentKey = { it.look },
                        transitionSpec = { fadeIn(codeFade) togetherWith fadeOut(codeFade) },
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.fillMaxSize(),
                        label = "code",
                    ) { shown ->
                        val code = shown.drawing
                        val placeholder = if (state.unfit != null) R.string.generate_empty_unfit else R.string.generate_empty
                        // The transition hands its content the area's exact size; inside a box the
                        // square preview is free to be smaller, as large as the shorter side.
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            // What the full-window code grows out of and returns to: the white card
                            // that takes the taps, or the tilted code itself, which has none.
                            when {
                                // The code turns with its area as the keyboard resizes it.
                                shown.look == CodeLook.TILTED && code != null -> BoxWithConstraints(place.fillMaxSize()) {
                                    TiltedCode(code.base, DpSize(maxWidth, maxHeight), codeShape, Modifier.fillMaxSize(), taps)
                                }
                                shown.look == CodeLook.STRETCHED && code != null ->
                                    CodePreview(code, placeholder, codeShape, taps, Modifier.fillMaxSize(), card = place, stretched = true)
                                else -> CodePreview(
                                    code,
                                    placeholder,
                                    codeShape,
                                    taps,
                                    Modifier.aspectRatio(1f, matchHeightConstraintsFirst = true),
                                    card = place,
                                )
                            }
                        }
                    }
                    // There is nothing to tap without a code, so the hint shows and is read only with one.
                    CodeHint(
                        R.string.code_tap_enlarge_switch,
                        Modifier
                            .onSizeChanged { hintHeight = it.height }
                            .graphicsLayer { alpha = hintAlpha }
                            .then(if (drawing == null) Modifier.clearAndSetSemantics {} else Modifier),
                    )
                },
            ) { measurables, constraints ->
                val width = constraints.maxWidth
                val height = constraints.maxHeight
                val gap = CODE_HINT_GAP.roundToPx()
                val hint = measurables[1].measure(Constraints(maxWidth = width))
                val codeHeight = (height - gap - hint.height).coerceAtLeast(0)
                val code = measurables[0].measure(Constraints.fixed(width, codeHeight))
                // The square sits in the middle of the area, so the hint under it leaves as much room
                // below as the square leaves above, and the two stay centred together.
                val square = minOf(width, codeHeight)
                val hintY = lerp((codeHeight + square) / 2, codeHeight, filling.coerceIn(0f, 1f)) + gap
                layout(width, height) {
                    code.place(0, 0)
                    hint.place((width - hint.width) / 2, hintY)
                }
            }
        }
    }
}

/**
 * What is done with the code, in one toolbar under it: actions on the code itself, then the apps
 * that can open the text in a toolbar [room] wide, with sharing as the main way out. Saving,
 * copying, sharing and the favorite all act on the code shown, its text and format, which the text
 * typed since moves on from only once a new code is made.
 */
@Composable
private fun GeneratorToolbar(
    state: GeneratorState,
    room: Dp,
    onSend: (SendApp) -> Unit,
    onMessage: (Int) -> Unit,
) {
    val apps = rememberToolbarApps(state.field, room)
    val drawing = state.made?.drawing
    CodeToolbar(
        code = drawing?.base,
        onMessage = onMessage,
        favorite = {
            // Kept codes are shown again from history, drawn the same way as here. Unstarred, the
            // toggle takes the toolbar's own content colour, like save and copy beside it; starred,
            // it fills like the favorite on result cards.
            Labeled(R.string.favorite) {
                FavoriteToggle(
                    drawing?.text.orEmpty(),
                    drawing?.type?.format?.name.orEmpty(),
                    enabled = drawing != null,
                    colors = IconButtonDefaults.iconToggleButtonColors(
                        checkedContainerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        checkedContentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    ),
                )
            }
        },
    ) {
        GeneratorAppGroup(apps, enabled = state.hasText, onSend = onSend)
    }
}

/**
 * The field for the text of the code, [lines] tall, with [error] under it when there is one. The
 * page also measures it through a [probe] that is never shown, and both are drawn here, so the probe
 * always has the field's label, supporting text and icon, and its height stays true. The page may
 * measure it taller than its lines while it springs to a new height; the outline then stretches,
 * with the supporting text kept under it.
 *
 * The field shown crossfades a new error in while the error's height springs to its own on the
 * spring the page moves the field's height on, so a longer or shorter error moves the page in the
 * same motion as a change of lines. The probe takes the new error's height at once, as it gives the
 * height the field is heading for.
 */
@Composable
private fun GeneratorField(
    state: TextFieldState,
    lines: Int,
    error: String?,
    trailing: (@Composable () -> Unit)?,
    probe: Boolean = false,
) {
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val resize = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    OutlinedTextField(
        state = state,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.generate_input)) },
        placeholder = { Text(stringResource(R.string.generate_placeholder)) },
        isError = error != null,
        supportingText = {
            if (probe) {
                Text(error.orEmpty())
            } else {
                AnimatedContent(
                    targetState = error,
                    transitionSpec = { crossfadeResizing(fade, resize) },
                    label = "field-error",
                ) { shown ->
                    Text(shown.orEmpty())
                }
            }
        },
        trailingIcon = trailing,
        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = lines, maxHeightInLines = lines),
    )
}

/**
 * Why the text does not fit [type], naming the common formats that would hold it, or null when
 * nothing is [unfit].
 */
@Composable
private fun unfitMessage(unfit: Generated.Unfit?, type: CodeType): String? {
    if (unfit == null) return null
    val typeLabel = stringResource(type.label)
    val separator = stringResource(R.string.list_separator)
    val alternatives = unfit.alternatives.map { stringResource(it.label) }.joinToString(separator)
    return when (val problem = unfit.problem) {
        CodeProblem.TooLong ->
            if (alternatives.isEmpty()) stringResource(R.string.generate_too_long_all)
            else stringResource(R.string.generate_too_long, typeLabel, alternatives)
        else -> {
            val reason = problemText(problem)
            if (alternatives.isEmpty()) stringResource(R.string.generate_unfit_all, typeLabel, reason)
            else stringResource(R.string.generate_unfit, typeLabel, reason, alternatives)
        }
    }
}

/** How the create page's preview draws a code. */
private enum class CodeLook { SQUARE, TILTED, STRETCHED }

/** The code the preview shows, null before one is made, and how it is drawn. */
private data class ShownCode(val look: CodeLook, val drawing: CodeDrawing?)

/**
 * The code always sits on white, whatever the theme, because readers expect dark modules on light,
 * on a card of [shape] with a white [CODE_BORDER] around the code, where [taps] land, and which takes
 * the modifier [card]. The card takes the code's own shape, or, when [stretched], fills the preview
 * with the code stretched inside it. Without a code, [placeholder] says why there is none. The card
 * sits 12dp inside its frame, the frame's extra large corners less the large ones of [shape], so
 * the two outlines run parallel.
 */
@Composable
private fun CodePreview(
    code: CodeDrawing?,
    @StringRes placeholder: Int,
    shape: Shape,
    taps: Modifier,
    modifier: Modifier = Modifier,
    card: Modifier = Modifier,
    stretched: Boolean = false,
) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.extraLarge,
        color = MaterialTheme.colorScheme.surfaceContainer,
    ) {
        // A new code in the format shown takes its place at once, as each keystroke makes one; a code
        // in another format, a code coming or going, or the placeholder changing its words, crossfades.
        FormatCrossfade(
            targetState = code to placeholder,
            contentKey = { (shown, words) -> shown?.type ?: words },
            modifier = Modifier.fillMaxSize().padding(PREVIEW_INSET),
            label = "code-preview",
        ) { (shown, words) ->
            val code = shown?.base
            if (code != null) {
                // Inside a box, so a card that wraps the code sits in the middle of the area.
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    PlainCode(
                        code,
                        if (stretched) card.fillMaxSize().then(taps) else card.then(taps),
                        shape = shape,
                        tall = stretched,
                        border = CODE_BORDER,
                        wrap = !stretched,
                    )
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
                ) {
                    // The placeholder shrinks with the preview, so its icon scales down instead of overflowing.
                    Icon(
                        painterResource(R.drawable.ic_qr_code_2),
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f, fill = false).sizeIn(maxWidth = 56.dp, maxHeight = 56.dp).aspectRatio(1f),
                    )
                    Text(
                        stringResource(words),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
