@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LargeFlexibleTopAppBar
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.lcebot.ferryqr.FavoriteLayout
import io.github.lcebot.ferryqr.HistoryDialog
import io.github.lcebot.ferryqr.HistoryViewModel
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.history.FavoriteShortcuts
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.time.LocalDate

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
    val favoritesByKey = lists?.favoritesByKey.orEmpty()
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
    // The count and the clear button are small parts of the bar, while what shows below it is the
    // whole page.
    val barFade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val barResize = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
    val pageFade = MaterialTheme.motionScheme.slowEffectsSpec<Float>()
    val board = remember(magnetic, favoriteDrag) { TileBoard(magnetic, favoriteDrag) }
    val favoriting = rememberFavoriteRequester()
    val messages = rememberHistoryMessages(vm, snackbar)

    // The swipes that took entries away wait on the undo session they joined, to fly back or go.
    LaunchedEffect(magnetic, vm) { magnetic.departures.follow(vm.undo) }

    // A finger scrolling the list is an operation of the page, which the entries' touches give way to.
    LaunchedEffect(magnetic, listState) { magnetic.operations.follow(listState.interactionSource) }
    val scrollFree by remember(magnetic) { derivedStateOf { magnetic.operations.mayScroll() } }

    // Back leaves reordering before it leaves the page, as Done does; each move was kept as it was made.
    BackHandler(enabled = favoriteDrag.active) { favoriteDrag.finish(settle) }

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
            LargeFlexibleTopAppBar(
                title = { Text(stringResource(R.string.history_title)) },
                subtitle = { HistoryCount(count, barFade) },
                navigationIcon = {
                    IconButton(onClick = { haptics.tap(); onBack() }, shapes = IconButtonDefaults.shapes()) {
                        Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.back))
                    }
                },
                actions = {
                    // The button's slot opens and closes as it fades, so the title beside it gains and
                    // loses room smoothly; unclipped, as the favorites' buttons are.
                    AnimatedVisibility(
                        visible = recent.isNotEmpty(),
                        enter = fadeIn(barFade) + expandHorizontally(barResize, expandFrom = Alignment.End, clip = false),
                        exit = fadeOut(barFade) + shrinkHorizontally(barResize, shrinkTowards = Alignment.End, clip = false),
                    ) {
                        IconButton(onClick = { haptics.tap(); vm.show(HistoryDialog.Clear) }, shapes = IconButtonDefaults.shapes()) {
                            Icon(painterResource(R.drawable.ic_delete_sweep), stringResource(R.string.history_clear))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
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
                HistoryContent.EMPTY -> EmptyHistory(Modifier.fillMaxSize().padding(padding))
                HistoryContent.LIST -> BoxWithConstraints(Modifier.fillMaxSize()) {
                    val density = LocalDensity.current
                    val groups = lists?.days.orEmpty()
                    val available = constraints.maxWidth - with(density) {
                        (padding.calculateStartPadding(layoutDirection) + padding.calculateEndPadding(layoutDirection) + 32.dp).roundToPx()
                    }
                    val section = rememberFavoritesSection(
                        favorites = favorites,
                        names = lists?.favoriteNames.orEmpty(),
                        layout = layout,
                        folded = folded,
                        foldedRows = foldedRows,
                        tilesSuggested = tilesSuggested,
                        available = available,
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

                    val hasFavorites = favorites.isNotEmpty()
                    val pageItems = remember(historyItems, hasFavorites, section, groups) { historyItems.build(hasFavorites, section, groups) }

                    val listPadding = PaddingValues(
                        start = padding.calculateStartPadding(layoutDirection) + 16.dp,
                        end = padding.calculateEndPadding(layoutDirection) + 16.dp,
                        top = padding.calculateTopPadding(),
                        bottom = padding.calculateBottomPadding() + 24.dp,
                    )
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
                                    favorites = favoritesByKey,
                                    namesOf = { lists?.namesOf(it) },
                                    inputs = section.tiles,
                                    arrangement = section.arrangement,
                                    rowsShown = section.rowsShown,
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
                                        onClear = { clearDay(item.entries) },
                                        animateRow(itemsMove),
                                    )
                                // Favorites and the other entries are rows of one kind, composed in one
                                // place, so a row that becomes a favorite or stops being one keeps its
                                // composition as it moves and changes its look on its own motion.
                                is HistoryItem.Row -> {
                                    val entry = item.entry
                                    // Taken up here rather than in the row, so the row's placement
                                    // reads how it shows as its tile's does.
                                    val swipe = remember { magnetic.departures.swipeFor(entry.text) }
                                    val presence = magnetic.departures.presenceOf(entry.text)
                                    val moving = animateRow(itemsMove, swipe.showsAtOnce(presence))
                                    val favorite = item.favorite
                                    val grip = if (!favorite) null else {
                                        rememberFavoriteGrip(entry.text, favoriteDrag, listDrag, alongList = true) { settle }
                                    }
                                    EntryRow(
                                        entry = entry,
                                        listed = lists?.namesOf(entry),
                                        group = item.group,
                                        index = item.index,
                                        count = item.count,
                                        list = magnetic,
                                        actions = actions,
                                        session = favoriteDrag,
                                        swipe = swipe,
                                        modifier = if (favorite) listDrag.rowModifier(entry.text, item.index, item.count, moving) else moving,
                                        reordering = favorite && favoriteDrag.active,
                                        lifted = favorite && favoriteDrag.isHeld(entry.text),
                                        grip = grip,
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

    HistoryDialogs(vm, dialog, message = messages::show)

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
 * they [move]; otherwise they take their places at once. A row that [showsAtOnce], as its swipe
 * tells, such as one flying back into its place once undo brought it back, is in view as it comes
 * rather than fading in. A row its swipe takes away fades out at its last place on this fade alone,
 * as the rows around it close the gap, since its swipe leaves the fade to the list, as
 * [SwipeSetup.containerFades] tells.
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
    val enter = fadeIn(effects) + scaleIn(spatial) + expandHorizontally(resize, expandFrom = Alignment.End, clip = false)
    val exit = fadeOut(effects) + scaleOut(spatial) + shrinkHorizontally(resize, shrinkTowards = Alignment.End, clip = false)
    // Once the favorites stop folding, as when none would be hidden any more, the fold button leaves
    // still saying how many it hid last rather than how many it would hide now.
    val lastHidden = remember { intArrayOf(hidden) }
    if (foldable) SideEffect { lastHidden[0] = hidden }
    val hiddenShown = if (foldable) hidden else lastHidden[0]
    SectionHeader(stringResource(R.string.favorites_title), modifier) {
        AnimatedVisibility(visible = foldable, enter = enter, exit = exit) {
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
        AnimatedVisibility(visible = reorderable || reordering, enter = enter, exit = exit) {
            SectionButton(operations, onReorder) {
                AnimatedContent(
                    targetState = reordering,
                    transitionSpec = { crossfadeResizing(effects, resize) },
                    label = "favorites-reorder",
                ) { isReordering ->
                    Text(stringResource(if (isReordering) R.string.favorites_reorder_done else R.string.favorites_reorder))
                }
            }
        }
    }
}

/**
 * A day's header, with a button that deletes the day's entries at once, as one undoable deletion,
 * while [operations] let its touch act.
 */
@Composable
private fun DayHeader(day: LocalDate, sample: Long, operations: Operations, onClear: () -> Unit, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val today = LocalDate.now()
    val label = when (day) {
        today -> stringResource(R.string.history_today)
        today.minusDays(1) -> stringResource(R.string.history_yesterday)
        else -> {
            var flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY
            if (day.year != today.year) flags = flags or DateUtils.FORMAT_SHOW_YEAR
            DateUtils.formatDateTime(context, sample, flags)
        }
    }
    SectionHeader(label, modifier) {
        SectionButton(operations, onClear) {
            Text(stringResource(R.string.history_clear_day))
        }
    }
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

@Composable
private fun EmptyHistory(modifier: Modifier) {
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
                painterResource(R.drawable.ic_history),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(48.dp),
            )
        }
        Text(stringResource(R.string.history_empty_title), style = MaterialTheme.typography.titleLarge)
        Text(
            stringResource(R.string.history_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
