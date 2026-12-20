@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSearchBarState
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.R
import kotlin.math.roundToInt

/** Space over the search field, which keeps it off the title row once the top bar has collapsed. */
private val SEARCH_STRIP_TOP = 8.dp

/** Space under the search field, between it and the content scrolling beneath the top bar. */
private val SEARCH_STRIP_BOTTOM = 16.dp

/**
 * The history page's search: whether it is [searching], the [query] typed, and the keyboard it
 * brings, which goes through [keyboard] so it slides all the way down. The search lasts while the
 * page does, and leaving the page closes it.
 */
@Stable
internal class HistorySearch(
    opened: MutableState<Boolean>,
    val query: TextFieldState,
    private val keyboard: KeyboardAway,
) {
    /** Whether the search is open; its field shows only while history holds entries. */
    var searching by opened
        private set

    /**
     * Whether the field is to take the focus and open the keyboard, which only opening the search
     * asks for, not the field coming back into a page made again.
     */
    var takeFocus by mutableStateOf(false)
        private set

    /**
     * The query as the list matches it, which the list follows at every keystroke, since matching a
     * full history takes far less than a frame.
     */
    val applied by derivedStateOf { query.text.toString().trim() }

    /** Whether a closed search still holds its field, focused until the keyboard is down. */
    val held: Boolean get() = keyboard.waiting

    fun open() {
        // The query of the search before is cleared here, while no field shows it, rather than as
        // that search closed: changing a field's text as its focus goes makes the keyboard stumble
        // on its way down (b/261632544), which Material's own search bar works around too.
        keyboard.cancel()
        query.clearText()
        searching = true
        takeFocus = true
    }

    /** Closes the search, its strip folding away at once while the keyboard slides down. */
    fun close() {
        if (!searching) return
        searching = false
        takeFocus = false
        keyboard.putAway()
    }

    /**
     * Runs [open], which opens an entry's card, once the keyboard is on its way down, and lets the
     * field's focus go, so typing ends with a result picked, as in Material's search, and the
     * keyboard does not come back as the card closes.
     */
    fun pick(open: () -> Unit) = keyboard.putAway(open)

    /** Puts the keyboard away as an entry's menu opens over the page, as [pick] does for its card. */
    fun leaveTyping() = keyboard.putAway()

    /** The field has taken the focus that opening the search asked for. */
    fun focused() {
        takeFocus = false
    }
}

/**
 * The page's search, closed by back while open and as the last entry goes, as its button goes with
 * it. What the search finds starts at the top of [listState], so each change to the query made
 * while searching brings the list back there; opening the search leaves the list where it was, as
 * the field stands above it, even as it clears the query the search before left.
 */
@Composable
internal fun rememberHistorySearch(listState: LazyListState, empty: Boolean): HistorySearch {
    val opened = rememberSaveable { mutableStateOf(false) }
    val query = rememberTextFieldState()
    val keyboard = rememberKeyboardAway()
    val search = remember(opened, query, keyboard) { HistorySearch(opened, query, keyboard) }
    LaunchedEffect(search, listState) {
        var before: Pair<String, Boolean>? = null
        snapshotFlow { search.applied to search.searching }.collect { now ->
            val was = before
            before = now
            if (was != null && was.second && now.second && was.first != now.first) listState.requestScrollToItem(0)
        }
    }
    BackHandler(enabled = search.searching) { search.close() }
    LaunchedEffect(search, empty) {
        if (empty) search.close()
    }
    return search
}

/**
 * The search field under the top bar while [visible], fixed there as part of the bar, as Material's
 * app bar with search holds one: no shadow, and as the bar [collapsed], the strip turns from the
 * bar's colour to its scrolled colour and the field from the colour Material gives a search field in
 * an app bar to the one it gives it in a scrolled one. Both turn frame by frame with the bar, on the
 * easing Material's two-row bar turns on. It unfolds and folds away on the page's spatial spring,
 * fading on its effects spring, and the page's top padding follows it, so the content moves down by
 * the field rather than under it. Folded away, the field stays composed while the [search] holds
 * it, keeping its focus, as Material's search bar keeps its field when it collapses.
 */
@Composable
internal fun SearchStrip(search: HistorySearch, visible: Boolean, collapsed: () -> Float) {
    val barColors = TopAppBarDefaults.topAppBarColors()
    val searchColors = SearchBarDefaults.appBarWithSearchColors()
    val field = searchColors.searchBarColors.containerColor
    val scrolledField = searchColors.scrolledSearchBarContainerColor
    // Read while drawing, so collapsing the bar redraws the strip without composing it again.
    val turned = { FastOutLinearInEasing.transform(collapsed()) }
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val shown = updateTransition(visible, label = "search-strip")
    val unfolded = shown.animateFloat({ spatial }, label = "search-strip-height") { if (it) 1f else 0f }
    val opacity = shown.animateFloat({ effects }, label = "search-strip-alpha") { if (it) 1f else 0f }
    if (!visible && !search.held && !shown.currentState) return
    HistorySearchField(
        query = search.query,
        takeFocus = search.takeFocus,
        onFocused = search::focused,
        // Unfolds from the top as it shows, read while laid out and drawn, so neither the strip
        // nor the page composes again on the way.
        modifier = Modifier
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                // The spring folding the strip away runs a little past zero, which no height can be.
                val height = (placeable.height * unfolded.value).roundToInt().coerceAtLeast(0)
                layout(placeable.width, height) { placeable.place(0, 0) }
            }
            .graphicsLayer { alpha = opacity.value }
            .drawBehind { drawRect(lerp(barColors.containerColor, barColors.scrolledContainerColor, turned())) }
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal))
            .padding(start = 16.dp, end = 16.dp, top = SEARCH_STRIP_TOP, bottom = SEARCH_STRIP_BOTTOM)
            .drawBehind {
                drawRoundRect(lerp(field, scrolledField, turned()), cornerRadius = CornerRadius(size.height / 2))
            },
    )
}

/**
 * The search field: Material's search bar input field, whose container [modifier] draws, with a
 * button that clears [query] while it holds text. It takes the focus and opens the keyboard as it
 * comes while [takeFocus], then says so through [onFocused]. The keyboard's search key only puts the
 * keyboard away, since the list follows the query as it is typed.
 */
@Composable
private fun HistorySearchField(
    query: TextFieldState,
    takeFocus: Boolean,
    onFocused: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val focus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    // The list below is what the field searches, so the field counts as expanded from the start and
    // never opens a search bar's results of its own.
    val bar = rememberSearchBarState(initialValue = SearchBarValue.Expanded)
    // The clear button's slot stays in the field, so the text never runs under the button as it comes.
    val holdsText = updateTransition(query.text.isNotEmpty(), label = "search-clear")
    LaunchedEffect(takeFocus) {
        if (takeFocus) {
            focus.requestFocus()
            // A field held focused by a search closing a moment ago has put its keyboard away.
            keyboard?.show()
            onFocused()
        }
    }
    SearchBarDefaults.InputField(
        textFieldState = query,
        searchBarState = bar,
        onSearch = { keyboard?.hide() },
        modifier = modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text(stringResource(R.string.history_search_hint)) },
        leadingIcon = { Icon(painterResource(R.drawable.ic_search), contentDescription = null) },
        trailingIcon = { holdsText.ArrivingClearButton(query) },
        colors = SearchBarDefaults.inputFieldColors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
        ),
    )
}
