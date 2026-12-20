package io.github.lcebot.ferryqr.ui

import android.content.Context
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.WindowInfo
import io.github.lcebot.ferryqr.AppSettings
import io.github.lcebot.ferryqr.generate.AutoFormat
import io.github.lcebot.ferryqr.generate.CodeDrawing
import io.github.lcebot.ferryqr.generate.CodeGenerator
import io.github.lcebot.ferryqr.generate.CodeType
import io.github.lcebot.ferryqr.generate.Generated
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Longer text is regenerated only after typing pauses, so each keystroke stays responsive. */
private const val LARGE_TEXT = 800
private const val LARGE_TEXT_DELAY_MS = 350L

/** What was made from the text in [type]: whether it fits, and when it does, its [drawing]. */
internal class Made(val type: CodeType, val generated: Generated, val drawing: CodeDrawing?)

/**
 * The create page's text and the code made from it. The text is read in effects and in the parts
 * that depend on it, and values drawn from it are derived, so a keystroke composes the field again
 * rather than the whole page.
 *
 * The format is chosen from the content unless one is picked. The page keeps nothing else between
 * visits, so it starts with the last pick only when the settings ask for it, and records picks only
 * then.
 *
 * It lives in composition rather than in a view model, since the page keeps nothing between visits;
 * the format chosen and whether the page took the clipboard are saved with the page's own state,
 * which outlasts a recreation.
 */
@Stable
internal class GeneratorState(
    val field: TextFieldState,
    private val settings: AppSettings,
    choice: MutableState<String>,
    prefilled: MutableState<Boolean>,
) {
    private var choice by choice
    private var prefilled by prefilled

    /** The format picked, or null while the content decides it. */
    val chosen: CodeType? by derivedStateOf { CodeType.entries.firstOrNull { it.name == this.choice } }

    /** The format the content would take. */
    val automatic: CodeType by derivedStateOf { AutoFormat.pick(field.text.toString()) }

    /** The format a code is made in. */
    val type: CodeType by derivedStateOf { chosen ?: automatic }

    val hasText: Boolean by derivedStateOf { field.text.isNotEmpty() }

    /** The code last made, which the text typed since moves on from only once a new one is made. */
    var made: Made? by mutableStateOf(null)
        private set

    /** Why the text does not fit, followed rather than every code made from it. */
    val unfit: Generated.Unfit? by derivedStateOf { made?.generated as? Generated.Unfit }

    /** Picks [format], or with null lets the content decide again. */
    fun choose(format: CodeType?) {
        val next = format?.name ?: AppSettings.RememberedFormat.AUTO
        choice = next
        settings.rememberedFormat.record(next)
    }

    /** Fills the field from the clipboard once and makes a code of the text as it changes, until cancelled. */
    suspend fun run(context: Context, window: WindowInfo) = coroutineScope {
        launch { prefill(context, window) }
        generate()
    }

    // Android only lets the focused app read the clipboard, so it waits for focus before reading it.
    private suspend fun prefill(context: Context, window: WindowInfo) {
        if (prefilled) return
        val _ = snapshotFlow { window.isWindowFocused }.first { it }
        prefilled = true
        val clip = withContext(Dispatchers.IO) { readClipboardText(context) }
        // Typing may have begun while the page waited for focus, and the clipboard never replaces it.
        if (!clip.isNullOrEmpty() && field.text.isEmpty()) field.setTextAndPlaceCursorAtEnd(clip)
    }

    // The text and the format are read together, so a code is never made from one with the other
    // out of date; a code still being made is dropped once either moves on.
    private suspend fun generate() {
        snapshotFlow { field.text.toString() to type }.collectLatest { (text, wanted) ->
            if (text.isEmpty()) {
                made = null
                return@collectLatest
            }
            if (text.length > LARGE_TEXT) delay(LARGE_TEXT_DELAY_MS)
            made = withContext(Dispatchers.Default) {
                val generated = CodeGenerator.generate(text, wanted)
                Made(wanted, generated, (generated as? Generated.Code)?.let { CodeDrawing(text, wanted, it.bitmap) })
            }
        }
    }
}

/** A [GeneratorState] for the create page, its choice and whether it took the clipboard kept across recreation. */
@Composable
internal fun rememberGeneratorState(settings: AppSettings): GeneratorState {
    val field = rememberTextFieldState()
    val choice = rememberSaveable { mutableStateOf(settings.rememberedFormat.initial) }
    val prefilled = rememberSaveable { mutableStateOf(false) }
    val state = remember(field, settings, choice, prefilled) { GeneratorState(field, settings, choice, prefilled) }
    val context = LocalContext.current
    val window = LocalWindowInfo.current
    LaunchedEffect(state) { state.run(context, window) }
    return state
}
