@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SearchBarDefaults
import androidx.compose.material3.SearchBarValue
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberSearchBarState
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.ferryqr.FavoriteLayout
import io.github.lcebot.ferryqr.HistoryDialog
import io.github.lcebot.ferryqr.HistoryViewModel
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.history.DayName
import io.github.lcebot.ferryqr.history.FavoriteShortcuts
import io.github.lcebot.ferryqr.history.HistoryDays
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.time.LocalDate
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Space over the search field, which keeps it off the title row once the top bar has collapsed. */
private val SEARCH_STRIP_TOP = 8.dp

/** Space under the search field, between it and the content scrolling beneath the top bar. */
private val SEARCH_STRIP_BOTTOM = 16.dp

/**
 * The list's padding: the page's, with room at the sides, and at the bottom above whichever of the
 * navigation bar and the keyboard the search field opens reaches higher, so the last entries can be
 * scrolled above it. Each side is worked out as the list is laid out rather than as the page
 * composes, from [page] and [keyboard], so neither the keyboard sliding nor the top bar resizing
 * composes the page or its rows again on every frame. Android plays the keyboard's slide out on the
 * app's own frames, so work that holds those frames up leaves the keyboard behind its curve, until
 * it vanishes once its time runs out.
 */
@Stable
private class ListPadding(
    private val page: State<PaddingValues>,
    private val keyboard: WindowInsets,
    private val density: Density,
) : PaddingValues {
    /** How much of the bottom of the page the navigation bar or the keyboard covers. */
    fun covered(): Dp = maxOf(page.value.calculateBottomPadding(), with(density) { keyboard.getBottom(this).toDp() })

    override fun calculateTopPadding(): Dp = page.value.calculateTopPadding()

    override fun calculateBottomPadding(): Dp = covered() + LIST_BOTTOM

    override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp =
        page.value.calculateLeftPadding(layoutDirection) + LIST_SIDE

    override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp =
        page.value.calculateRightPadding(layoutDirection) + LIST_SIDE
}

/** The room the list keeps at each side, past the page's own padding. */
private val LIST_SIDE = 16.dp

/** The room the list keeps under its last entry, above the navigation bar or the keyboard. */
private val LIST_BOTTOM = 24.dp

/**
 * At least as tall as what the top bar and the keyboard leave in sight of a list [viewport] pixels
 * tall with [padding], so an empty state centred in it stays centred in what is in sight, following
 * the keyboard frame by frame as it opens and closes. Worked out as the item is measured, as the
 * list's padding is.
 */
private fun Modifier.fillInSight(viewport: Int, padding: ListPadding): Modifier = layout { measurable, constraints ->
    val inSight = viewport - padding.calculateTopPadding().roundToPx() - padding.covered().roundToPx()
    val minHeight = inSight.coerceIn(constraints.minHeight, constraints.maxHeight)
    val placeable = measurable.measure(constraints.copy(minHeight = minHeight))
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

/**
 * How long a closed search holds its field for the keyboard to be down before letting its focus go
 * anyway, for a keyboard that never reports going.
 */
private const val KEYBOARD_DOWN_TIMEOUT_MS = 1000L

/** What the history page shows below its top bar. */
private enum class HistoryContent { LOADING, EMPTY, LIST }

@Composable
fun HistoryScreen(vm: HistoryViewModel, onBack: () -> Unit) {
    val haptics = rememberHaptics()
    val lists by vm.lists.collectAsStateWithLifecycle()
    val dialog by vm.dialog.collectAsStateWithLifecycle()
    val showing by vm.showing.collectAsStateWithLifecycle()
    val card by vm.card.collectAsStateWithLifecycle()
    val settings = vm.settings
    val folded by settings.favoritesFolded.flow.collectAsStateWithLifecycle()
    val tiles by settings.favoriteTiles.flow.collectAsStateWithLifecycle()
    val grid by settings.tileGrid.flow.collectAsStateWithLifecycle()
    val foldedRows by settings.foldedRows.flow.collectAsStateWithLifecycle()
    val tilesSuggested by settings.tilesSuggested.flow.collectAsStateWithLifecycle()
    val namesFavorites by settings.namesFavorites.flow.collectAsStateWithLifecycle()
    val layout = FavoriteLayout.of(tiles, grid)
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val layoutDirection = LocalLayoutDirection.current
    val favorites = lists?.favorites.orEmpty()
    val recent = lists?.recent.orEmpty()
    val count = lists?.all?.size ?: 0
    val magnetic = remember(scope) { MagneticList(scope) }
    val favoriteDrag = remember(scope, haptics, vm) { FavoriteDragSession(scope, haptics) { vm.setOrder(it) } }
    val listState = rememberLazyListState()
    val historyItems = remember(listState) { HistoryItems(listState) }
    // A favorite let go settles on the spring its neighbours make way on and the drop zone moves on,
    // a list item's, so all three arrive together. Rows, tiles, Back and Done all read it as they
    // let go, so what is remembered once still settles on the theme's latest spring.
    val settle by rememberUpdatedState(MaterialTheme.motionScheme.defaultSpatialSpec<Rect>())
    val listDrag = remember(listState, favoriteDrag, historyItems) { ListDragLayout(listState, favoriteDrag, historyItems) }
    // The count and the buttons that come and go are small parts of the bar, while what shows below
    // it is the whole page.
    val barFade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val barResize = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
    val pageFade = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    val board = remember(favoriteDrag) { TileBoard(favoriteDrag) }
    val favoriting = rememberFavoriteRequester()
    val messages = rememberHistoryMessages(vm, snackbar)
    val focusManager = LocalFocusManager.current

    // The search lasts while the page does, and leaving the page closes it.
    var searching by rememberSaveable { mutableStateOf(false) }
    val query = rememberTextFieldState()
    // The list follows every keystroke: matching a full history takes far less than a frame.
    val applied by remember(query) { derivedStateOf { query.text.toString().trim() } }
    // Only opening the search takes the focus and opens the keyboard, not the field coming back
    // into a page made again.
    var focusSearch by remember { mutableStateOf(false) }
    val searchShown = searching && count > 0
    // What the search finds starts at the top of the list, so each change to the query made while
    // searching brings the list back there. Opening the search leaves the list where it was, as the
    // field stands above it, even as it clears the query the search before left.
    LaunchedEffect(query, listState) {
        var before: Pair<String, Boolean>? = null
        snapshotFlow { query.text.toString().trim() to searching }.collect { now ->
            val was = before
            before = now
            if (was != null && was.second && now.second && was.first != now.first) listState.requestScrollToItem(0)
        }
    }
    // The entries the page lists: those the search matches while it has a query, else all of them.
    // Favorites in their order, a shortcut or the count are about the whole history, so they are
    // read from [lists] rather than from these.
    val listed = remember(lists, applied, searchShown) {
        if (searchShown && applied.isNotEmpty()) lists?.matching(applied) else lists
    }

    // The swipes that took entries away wait on the undo session they joined, to fly back or go.
    LaunchedEffect(magnetic, vm) { magnetic.departures.follow(vm.undo) }

    // A finger scrolling the list is an operation of the page, which the entries' touches give way to.
    LaunchedEffect(magnetic, listState) { magnetic.operations.follow(listState.interactionSource) }
    val scrollFree by remember(magnetic) { derivedStateOf { magnetic.operations.mayScroll() } }

    // Back leaves reordering before it leaves the page, as Done does; each move was kept as it was made.
    BackHandler(enabled = favoriteDrag.active) { favoriteDrag.finish(settle) }

    val keyboard = LocalSoftwareKeyboardController.current
    val keyboardInsets = WindowInsets.ime
    val density = LocalDensity.current
    // A closed search holding its field until the keyboard is down, see [closeSearch].
    var holding by remember { mutableStateOf<Job?>(null) }

    fun openSearch() {
        // A search lists only some of the favorites, which cannot be put in order among the others,
        // so reordering ends with each move kept, as Done ends it.
        if (favoriteDrag.active) favoriteDrag.finish(settle)
        // The query of the search before is cleared here, while no field shows it, rather than as
        // that search closed: changing a field's text as its focus goes makes the keyboard stumble
        // on its way down (b/261632544), which Material's own search bar works around too.
        holding?.cancel()
        holding = null
        query.clearText()
        searching = true
        focusSearch = true
    }

    fun closeSearch() {
        if (!searching) return
        searching = false
        focusSearch = false
        // A text field letting its focus go asks the keyboard to restart its input, which cuts the
        // keyboard off as it slides down. So the keyboard goes first while the field keeps its focus,
        // hidden as the strip folds away at once, and the focus goes once the keyboard is down.
        keyboard?.hide()
        holding = scope.launch {
            val _ = withTimeoutOrNull(KEYBOARD_DOWN_TIMEOUT_MS) {
                snapshotFlow { keyboardInsets.getBottom(density) }.first { it == 0 }
            }
            focusManager.clearFocus()
            holding = null
        }
    }

    BackHandler(enabled = searching) { closeSearch() }

    // The search goes with the last entry, as its button does.
    val empty = lists != null && count == 0
    LaunchedEffect(empty) {
        if (empty) closeSearch()
    }

    // Gives the undo session that holds the entry deleted, which a swipe that took the entry away
    // waits on to fly it back.
    fun delete(entry: HistoryEntry): Long {
        haptics.confirm()
        return messages.delete(listOf(entry))
    }

    // A day's entries go together, as one undoable deletion, so nothing asks first.
    fun clearDay(entries: List<HistoryEntry>) {
        haptics.confirm()
        messages.delete(entries)
    }

    // Made once for what they show, so rows that have not changed are not composed again.
    val shortcutsFull = favorites.count { it.shortcut } >= FavoriteShortcuts.MAX
    val topFavorite = favorites.firstOrNull()?.text
    val actions = remember(shortcutsFull, topFavorite, namesFavorites, favoriting, messages) {
        EntryActions(
            onOpen = { haptics.tap(); vm.open(it) },
            onFavorite = { entry, on -> favoriting.request(entry.content, on) },
            namesFavorites = namesFavorites,
            onNameAndFavorite = { favoriting.requestNamed(it.content) },
            onShortcut = { entry, on ->
                haptics.toggle(on)
                vm.setShortcut(entry, on)
                if (on) messages.show(R.string.shortcut_added)
            },
            shortcutsFull = shortcutsFull,
            onRename = { haptics.tap(); vm.show(HistoryDialog.Rename(it)) },
            onDelete = ::delete,
            topFavorite = topFavorite,
            onMoveToTop = { haptics.tap(); vm.moveToTop(it) },
        )
    }

    Scaffold(
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            // The search field stands under the bar as part of it, so the content scrolls beneath
            // both, and the page's top padding grows by the field as it opens.
            Column {
                LargeFlexibleTopAppBar(
                    title = { Text(stringResource(R.string.history_title)) },
                    subtitle = { HistoryCount(count, barFade) },
                    navigationIcon = {
                        IconButton(onClick = { haptics.tap(); onBack() }, shapes = IconButtonDefaults.shapes()) {
                            Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                        }
                    },
                    actions = {
                        // Checked while the search field shows, which the same button closes again.
                        BarAction(visible = count > 0, fade = barFade, resize = barResize) {
                            IconToggleButton(
                                checked = searchShown,
                                onCheckedChange = { on ->
                                    haptics.toggle(on)
                                    if (on) openSearch() else closeSearch()
                                },
                                shapes = IconButtonDefaults.toggleableShapes(),
                            ) {
                                Icon(painterResource(R.drawable.ic_search), stringResource(R.string.search))
                            }
                        }
                        // Importing into an empty history is as useful as exporting a full one, so this
                        // button always shows. Its menu opens from the box around it, which anchors the menu.
                        Box {
                            var menu by remember { mutableStateOf(false) }
                            IconButton(onClick = { haptics.tap(); menu = true }, shapes = IconButtonDefaults.shapes()) {
                                Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.entry_more))
                            }
                            HistoryMenu(
                                vm = vm,
                                messages = messages,
                                expanded = menu,
                                clearable = recent.isNotEmpty(),
                                onDismiss = { menu = false },
                            )
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
                SearchStrip(
                    visible = searchShown,
                    held = holding != null,
                    query = query,
                    collapsed = { scrollBehavior.state.collapsedFraction },
                    takeFocus = focusSearch,
                    onFocused = { focusSearch = false },
                )
            }
        },
    ) { padding ->
        val content = when {
            lists == null -> HistoryContent.LOADING
            count == 0 -> HistoryContent.EMPTY
            else -> HistoryContent.LIST
        }
        // Nothing shows until the history is read, which then fades in, rather than its empty page
        // showing first and giving way to the entries.
        AnimatedContent(
            targetState = content,
            transitionSpec = { (fadeIn(pageFade) togetherWith fadeOut(pageFade)) using null },
            modifier = Modifier.fillMaxSize(),
            label = "history",
        ) { shown ->
            when (shown) {
                HistoryContent.LOADING -> Box(Modifier.fillMaxSize())
                HistoryContent.EMPTY -> EmptyState(
                    icon = R.drawable.ic_history,
                    title = stringResource(R.string.history_empty_title),
                    body = stringResource(R.string.history_empty_body),
                    modifier = Modifier.fillMaxSize().padding(padding),
                )
                HistoryContent.LIST -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val groups = listed?.days.orEmpty()
                    val shownFavorites = listed?.favorites.orEmpty()
                    val available = constraints.maxWidth - with(density) {
                        (padding.calculateStartPadding(layoutDirection) + padding.calculateEndPadding(layoutDirection) + 32.dp).roundToPx()
                    }
                    val section = rememberFavoritesSection(
                        favorites = shownFavorites,
                        // Every favorite's, so the tiles a search hides keep their widths measured.
                        names = lists?.favoriteNames.orEmpty(),
                        layout = layout,
                        folded = folded,
                        foldedRows = foldedRows,
                        tilesSuggested = tilesSuggested,
                        available = available,
                        searching = searchShown,
                        session = favoriteDrag,
                    )

                    // The list holds an item that leaves the view while still sliding to its new place
                    // at a spot fixed to the edge of the view until the slide settles, so a scroll would
                    // leave it hanging at the top while the rows around it go on. Items therefore move only
                    // while the list is not being scrolled, and a scroll lands those on their way at
                    // once. A favorite held keeps them moving, as the list scrolls under it and the
                    // favorites it passes make way.
                    val itemsMove by remember(listState, favoriteDrag) {
                        derivedStateOf { !listState.isScrollInProgress || favoriteDrag.held != null }
                    }

                    ReorderAutoScroll(listState, favoriteDrag, padding.calculateBottomPadding())
                    FollowDropZone(listDrag.zone, favoriteDrag.zoneShown(listDrag)) { listDrag.landing }

                    val hasFavorites = shownFavorites.isNotEmpty()
                    val pageItems = remember(historyItems, searchShown, hasFavorites, section, groups) {
                        historyItems.build(searchShown, hasFavorites, section, groups)
                    }

                    // Read by the list as it is laid out, so the keyboard sliding and the top bar
                    // resizing move the list frame by frame without composing the page again.
                    val pagePadding = rememberUpdatedState(padding)
                    val listPadding = remember(pagePadding, keyboardInsets, density) {
                        ListPadding(pagePadding, keyboardInsets, density)
                    }
                    val viewport = constraints.maxHeight
                    LazyColumn(
                        state = listState,
                        // Drawn behind every row, as the tiles' zone is behind every tile, so the rows
                        // opening their gap pass over it as it glides the other way.
                        modifier = Modifier.dropZone(listDrag.zone) {
                            val span = listDrag.zoneSpan() ?: return@dropZone null
                            val left = listPadding.calculateLeftPadding(layoutDirection).toPx()
                            val right = size.width - listPadding.calculateRightPadding(layoutDirection).toPx()
                            Rect(left, span.start, right, span.endInclusive)
                        },
                        contentPadding = listPadding,
                        verticalArrangement = Arrangement.spacedBy(ListItemDefaults.SegmentedGap),
                        userScrollEnabled = scrollFree,
                    ) {
                        items(pageItems, key = { it.key }, contentType = { it.contentType }) { item ->
                            when (item) {
                                HistoryItem.NoMatch -> EmptyState(
                                    icon = R.drawable.ic_search_off,
                                    title = stringResource(R.string.history_no_match),
                                    modifier = animateRow(itemsMove).fillParentMaxWidth().fillInSight(viewport, listPadding),
                                )
                                HistoryItem.FavoritesHeader -> FavoritesHeader(
                                    operations = magnetic.operations,
                                    foldable = section.foldable,
                                    folded = section.folded,
                                    hidden = section.hiddenCount,
                                    onToggle = {
                                        haptics.tap()
                                        vm.setFolded(!folded)
                                    },
                                    reorderable = section.reorderable,
                                    reordering = section.reordering,
                                    onReorder = {
                                        haptics.tap()
                                        if (favoriteDrag.active) favoriteDrag.finish(settle) else favoriteDrag.start()
                                    },
                                    modifier = animateRow(itemsMove),
                                )
                                HistoryItem.Tiles -> FavoriteTiles(
                                    board = board,
                                    session = favoriteDrag,
                                    settleSpec = { settle },
                                    favorites = listed?.favoritesByKey.orEmpty(),
                                    namesOf = { lists?.namesOf(it) },
                                    inputs = section.tiles,
                                    arrangement = section.arrangement,
                                    rowsShown = section.rowsShown,
                                    movable = section.movable,
                                    list = magnetic,
                                    actions = actions,
                                    // Folded tiles unfold for one picked up, and stay unfolded after.
                                    onLift = { if (section.foldable && section.folded) vm.setFolded(false) },
                                    // Above the rows around it, so a tile dragged or swiped past the
                                    // favorites stays in sight over them.
                                    modifier = animateRow(itemsMove).zIndex(1f),
                                )
                                is HistoryItem.DayHeader ->
                                    DayHeader(
                                        item.day,
                                        item.entries.first().time,
                                        magnetic.operations,
                                        // While searching, a day lists only its entries that
                                        // match, so a button there could not tell whether it
                                        // clears the day or only the matches shown.
                                        clearable = !searchShown,
                                        onClear = { clearDay(item.entries) },
                                        animateRow(itemsMove),
                                    )
                                // Favorites and the other entries are rows of one kind, composed in one
                                // place, so a row that becomes a favorite or stops being one keeps its
                                // composition as it moves and changes its look on its own motion.
                                is HistoryItem.Row -> {
                                    val entry = item.entry
                                    val favorite = item.favorite
                                    val reordering = favorite && favoriteDrag.active
                                    val grip = if (!favorite) null else {
                                        rememberFavoriteGrip(entry.text, favoriteDrag, listDrag, alongList = true) { settle }
                                    }
                                    // Taken up here rather than in the row, so the row's placement
                                    // reads how it shows as its tile's does.
                                    val handle = rememberEntryHandle(
                                        entry = entry,
                                        container = ListContainer(entry.text, item.group, item.index, item.count, reordering),
                                        list = magnetic,
                                        session = favoriteDrag,
                                        actions = actions,
                                        grip = grip?.takeIf { reordering },
                                    )
                                    val moving = animateRow(itemsMove, handle.showsAtOnce)
                                    EntryRow(
                                        handle = handle,
                                        listed = lists?.namesOf(entry),
                                        modifier = if (favorite) listDrag.rowModifier(entry.text, item.index, item.count, moving) else moving,
                                        reordering = reordering,
                                    )
                                }
                            }
                        }
                    }

                    val suggest = section.suggestTiles
                    LaunchedEffect(suggest) {
                        if (suggest) vm.suggestTiles()
                    }
                }
            }
        }
    }

    DamagedHistoryDialog(vm, show = lists != null, message = messages::show)

    HistoryDialogs(vm, dialog, messages)

    // History stays open after a handoff, so returning to the app lands back on the list.
    showing?.let { entry ->
        key(entry.text) {
            card?.let { ResultSheet(card = it, onClosed = { vm.open(null) }) }
        }
    }
}

/**
 * How many entries history holds, under its title. It fades in once the history is read and out
 * when the last entry goes, on [fade], showing the last count as it does; meanwhile it stays empty
 * but a line tall, so the title above keeps its place. A count that changes between two others
 * changes at once, in figures of one width, with the title kept still.
 */
@Composable
private fun HistoryCount(count: Int, fade: FiniteAnimationSpec<Float>) {
    AnimatedContent(
        targetState = count,
        contentKey = { it > 0 },
        transitionSpec = { (fadeIn(fade) togetherWith fadeOut(fade)) using null },
        label = "history-count",
    ) { shown ->
        Text(
            if (shown > 0) pluralStringResource(R.plurals.history_count, shown, shown) else "",
            style = LocalTextStyle.current.withTabularFigures(),
        )
    }
}

/**
 * Rows and headers fade in and out and slide to their new places with the theme's motion while
 * they [move]; otherwise they take their places at once. A row that [showsAtOnce], as its handle
 * tells, such as one flying back into its place once undo brought it back, is in view as it comes
 * rather than fading in. A row its swipe takes away fades out at its last place on this fade alone,
 * as the rows around it close the gap, as [ListContainer] leaves it to the list.
 *
 * An item that stops moving loses the whole modifier rather than only its placement spec: the list
 * carries a slide under way on with the spec it started with, and ends it only for an item left
 * with no motion at all, which also ends any fading in under way.
 */
@Composable
private fun LazyItemScope.animateRow(move: Boolean, showsAtOnce: Boolean = false): Modifier = if (!move) {
    Modifier
} else {
    Modifier.animateItem(
        fadeInSpec = if (showsAtOnce) null else MaterialTheme.motionScheme.defaultEffectsSpec(),
        placementSpec = MaterialTheme.motionScheme.defaultSpatialSpec(),
        fadeOutSpec = MaterialTheme.motionScheme.defaultEffectsSpec(),
    )
}

/**
 * The favorites' title, spaced from the list as a day's is, with its buttons at the end. The buttons
 * are taller than the title's line and centred on it, reaching into the space above and below
 * rather than pushing the favorites further away than the entries of a day are from theirs. Each
 * button comes and goes growing and fading in place while the other slides aside, on the fast
 * springs, as small parts of the page. A label that changes fades into the next while its button
 * resizes. Each button acts only while [operations] let its touch act, as an entry's tap does.
 */
@Composable
private fun FavoritesHeader(
    operations: Operations,
    foldable: Boolean,
    folded: Boolean,
    hidden: Int,
    onToggle: () -> Unit,
    reorderable: Boolean,
    reordering: Boolean,
    onReorder: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val spatial = motion.fastSpatialSpec<Float>()
    val resize = motion.fastSpatialSpec<IntSize>()
    // Once the favorites stop folding, as when none would be hidden any more, the fold button leaves
    // still saying how many it hid last rather than how many it would hide now.
    val lastHidden = remember { intArrayOf(hidden) }
    if (foldable) SideEffect { lastHidden[0] = hidden }
    val hiddenShown = if (foldable) hidden else lastHidden[0]
    SectionHeader(stringResource(R.string.favorites_title), modifier) {
        HeaderButton(visible = foldable) {
            val turn by animateFloatAsState(
                targetValue = if (folded) 0f else 180f,
                animationSpec = spatial,
                label = "favorites-chevron",
            )
            SectionButton(operations, onToggle) {
                AnimatedContent(
                    targetState = folded,
                    transitionSpec = { crossfadeResizing(effects, resize) },
                    label = "favorites-toggle",
                ) { isFolded ->
                    Text(
                        if (isFolded) pluralStringResource(R.plurals.favorites_show_more, hiddenShown, hiddenShown)
                        else stringResource(R.string.favorites_show_less),
                        style = LocalTextStyle.current.withTabularFigures(),
                    )
                }
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Icon(
                    painterResource(R.drawable.ic_expand),
                    contentDescription = null,
                    modifier = Modifier.size(ButtonDefaults.IconSize).rotate(turn),
                )
            }
        }
        HeaderButton(visible = reorderable || reordering) {
            SectionButton(operations, onReorder) {
                AnimatedContent(
                    targetState = reordering,
                    transitionSpec = { crossfadeResizing(effects, resize) },
                    label = "favorites-reorder",
                ) { isReordering ->
                    Text(stringResource(if (isReordering) R.string.done else R.string.favorites_reorder))
                }
            }
        }
    }
}

/**
 * A day's header, with a button that deletes the day's entries at once, as one undoable deletion,
 * while [operations] let its touch act. The button shows while [clearable].
 */
@Composable
private fun DayHeader(
    day: LocalDate,
    sample: Long,
    operations: Operations,
    clearable: Boolean,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    // Named against today as the header is composed, which midnight does not bring about, so a page
    // left open overnight keeps the day before as today until it is composed again; that is rare
    // enough not to need a timer.
    val label = when (HistoryDays.name(day)) {
        DayName.TODAY -> stringResource(R.string.history_today)
        DayName.YESTERDAY -> stringResource(R.string.history_yesterday)
        DayName.DATE -> HistoryDays.date(context, sample, DateUtils.FORMAT_SHOW_WEEKDAY)
    }
    SectionHeader(label, modifier) {
        HeaderButton(visible = clearable) {
            SectionButton(operations, onClear) {
                Text(stringResource(R.string.history_clear_day))
            }
        }
    }
}

/**
 * A section header's button that comes and goes growing and fading in place while the buttons
 * beside it slide aside, on the fast springs, as small parts of the page; unclipped, so its press
 * shape is not cut off as it grows.
 */
@Composable
private fun RowScope.HeaderButton(visible: Boolean, content: @Composable AnimatedVisibilityScope.() -> Unit) {
    val motion = MaterialTheme.motionScheme
    val effects = motion.fastEffectsSpec<Float>()
    val spatial = motion.fastSpatialSpec<Float>()
    val resize = motion.fastSpatialSpec<IntSize>()
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(effects) + scaleIn(spatial) + expandHorizontally(resize, expandFrom = Alignment.End, clip = false),
        exit = fadeOut(effects) + scaleOut(spatial) + shrinkHorizontally(resize, shrinkTowards = Alignment.End, clip = false),
        content = content,
    )
}

/**
 * A top bar action that comes and goes while [visible], its slot opening and closing on [resize] as
 * it fades on [fade], so the title beside it gains and loses room smoothly; unclipped, as the
 * favorites' buttons are.
 */
@Composable
private fun RowScope.BarAction(
    visible: Boolean,
    fade: FiniteAnimationSpec<Float>,
    resize: FiniteAnimationSpec<IntSize>,
    content: @Composable AnimatedVisibilityScope.() -> Unit,
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(fade) + expandHorizontally(resize, expandFrom = Alignment.End, clip = false),
        exit = fadeOut(fade) + shrinkHorizontally(resize, shrinkTowards = Alignment.End, clip = false),
        content = content,
    )
}

/**
 * A section header's text button, whose touch is an operation of [operations] as an entry's is, so
 * it [acts][onClick] only while nothing else on the page is in progress, and its presses refuse the
 * rest meanwhile.
 */
@Composable
private fun SectionButton(operations: Operations, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    val touch = rememberPageTouch(operations)
    TextButton(
        onClick = touch.unlessBusy(onClick),
        shapes = ButtonDefaults.shapes(),
        modifier = Modifier.trackTouch(touch),
        content = content,
    )
}

/**
 * What the page shows in place of entries: [icon] in a cookie, then [title] and, when there is one,
 * [body], as the empty history and a search that matches nothing show it.
 */
@Composable
private fun EmptyState(@DrawableRes icon: Int, title: String, modifier: Modifier, body: String? = null) {
    Column(
        modifier = modifier.padding(horizontal = 32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
    ) {
        Box(
            modifier = Modifier
                .size(112.dp)
                .clip(MaterialShapes.Cookie9Sided.toShape())
                .background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(48.dp),
            )
        }
        Text(title, style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center)
        if (body != null) {
            Text(
                body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

/**
 * The search field under the top bar while [visible], fixed there as part of the bar, as Material's
 * app bar with search holds one: no shadow, and as the bar [collapsed], the strip turns from the
 * bar's colour to its scrolled colour and the field from the colour Material gives a search field in
 * an app bar to the one it gives it in a scrolled one. Both turn frame by frame with the bar, on the
 * easing Material's two-row bar turns on. It unfolds and folds away on the page's spatial spring,
 * fading on its effects spring, and the page's top padding follows it, so the content moves down by
 * the field rather than under it. Folded away, the field stays composed while [held], keeping its
 * focus, as Material's search bar keeps its field when it collapses.
 */
@Composable
private fun SearchStrip(
    visible: Boolean,
    held: Boolean,
    query: TextFieldState,
    collapsed: () -> Float,
    takeFocus: Boolean,
    onFocused: () -> Unit,
) {
    val barColors = TopAppBarDefaults.topAppBarColors()
    val field = MaterialTheme.colorScheme.surfaceContainer
    val scrolledField = MaterialTheme.colorScheme.surfaceContainerHighest
    // Read while drawing, so collapsing the bar redraws the strip without composing it again.
    val turned = { FastOutLinearInEasing.transform(collapsed()) }
    val spatial = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
    val effects = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val shown = updateTransition(visible, label = "search-strip")
    val unfolded = shown.animateFloat({ spatial }, label = "search-strip-height") { if (it) 1f else 0f }
    val opacity = shown.animateFloat({ effects }, label = "search-strip-alpha") { if (it) 1f else 0f }
    if (!visible && !held && !shown.currentState) return
    HistorySearchField(
        query = query,
        takeFocus = takeFocus,
        onFocused = onFocused,
        // Unfolds from the top as it shows, read while laid out and drawn, so neither the strip
        // nor the page composes again on the way.
        modifier = Modifier
            .clipToBounds()
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                layout(placeable.width, (placeable.height * unfolded.value).roundToInt()) { placeable.place(0, 0) }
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
