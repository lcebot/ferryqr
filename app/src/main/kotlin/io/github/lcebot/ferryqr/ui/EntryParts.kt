@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.collection.intListOf
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.ListItemElevation
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.toShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.WindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.ContentNames
import io.github.lcebot.ferryqr.history.FavoriteShortcuts
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.text.BreakIterator
import kotlin.math.roundToInt

/*
 * The parts the history's rows and the favorites' tiles share: how an entry is named and shown, its
 * swipe with what it shows behind the entry, its long-press menu, and how far it flies to leave.
 * What an entry holds and how its container bears on it are in [EntryHandle].
 */

/**
 * The names [entry] is shown by: [listed], as the history lists hold them, or else those the process
 * keeps, for an entry the lists do not hold as it is, such as a tile fading out once deleted. Those
 * were kept when the lists held the entry, as a rule, so it is seldom named again on the main thread.
 */
@Composable
internal fun rememberNames(entry: HistoryEntry, listed: ContentNames?): ContentNames {
    val context = LocalContext.current
    val languages = LocalConfiguration.current.locales
    return listed ?: remember(entry.text, entry.format, entry.label, languages) { entry.content.names(context, entry.label) }
}

/**
 * An entry's [icon] on its avatar. Favorites take the tertiary colour, so they stay apart from the
 * history at a glance. A lifted row or tile turns tertiary container itself, which a favorite's
 * avatar then blends into, leaving its icon in on tertiary container, the colour a reorderable list
 * gives a dragged item's icon.
 */
@Composable
internal fun EntryAvatar(@DrawableRes icon: Int, favorite: Boolean) {
    val colors = MaterialTheme.colorScheme
    val container by animateColorAsState(
        if (favorite) colors.tertiaryContainer else colors.primaryContainer,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "entry-icon-container",
    )
    val onContainer by animateColorAsState(
        if (favorite) colors.onTertiaryContainer else colors.onPrimaryContainer,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "entry-icon",
    )
    Box(
        modifier = Modifier
            .size(ENTRY_AVATAR)
            .clip(MaterialShapes.Cookie4Sided.toShape())
            .background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), contentDescription = null, tint = onContainer, modifier = Modifier.size(20.dp))
    }
}

/** The avatar's side, a list item's leading avatar. */
internal val ENTRY_AVATAR = 40.dp

/** An entry's [title] on two lines at most, broken anywhere when it has no spaces to break at. */
@Composable
internal fun EntryTitle(title: String) {
    val anywhere = remember(title) { breakAnywhere(title) }
    Text(
        anywhere ?: title,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        // Greedy, so the first line fills before the second starts.
        style = if (anywhere != null) LocalTextStyle.current.copy(lineBreak = LineBreak.Simple) else LocalTextStyle.current,
    )
}

/**
 * Interactions that give a list item its dragged look, from the expressive list's reorder tokens,
 * while [lifted], as a drag interaction does.
 */
@Composable
internal fun rememberLiftedInteraction(lifted: Boolean): MutableInteractionSource {
    val interactions = remember { MutableInteractionSource() }
    var start by remember { mutableStateOf<DragInteraction.Start?>(null) }
    LaunchedEffect(lifted) {
        if (lifted && start == null) {
            start = DragInteraction.Start().also { interactions.emit(it) }
        } else if (!lifted) {
            start?.let { interactions.emit(DragInteraction.Stop(it)) }
            start = null
        }
    }
    return interactions
}

/**
 * [topFavorite] is the content of the favorite at the top, which has nowhere higher to move.
 * [onNameAndFavorite] names an entry as it becomes a favorite, offered only while [namesFavorites]
 * is off, since favoriting asks for the name by itself while it is on. [onDelete] returns the id of
 * the undo session that holds the entry deleted, or 0 when none does. [onMenu] runs as an entry's
 * menu opens.
 */
internal class EntryActions(
    val onOpen: (HistoryEntry) -> Unit,
    val onMenu: () -> Unit,
    val onFavorite: (HistoryEntry, Boolean) -> Unit,
    val namesFavorites: Boolean,
    val onNameAndFavorite: (HistoryEntry) -> Unit,
    val onShortcut: (HistoryEntry, Boolean) -> Unit,
    val shortcutsFull: Boolean,
    val onRename: (HistoryEntry) -> Unit,
    val onDelete: (HistoryEntry) -> Long,
    val topFavorite: String?,
    val onMoveToTop: (HistoryEntry) -> Unit,
)

/**
 * The elevation a row or a tile takes while swiped, a list item's dragged elevation, and so how far
 * past the window's edge an entry flying off goes on: as far as the shadow of a raised entry reaches
 * out from it, so no rim of that shadow is left at the edge while what the swipe showed behind the
 * entry fades.
 */
internal val RAISED_ELEVATION: Dp get() = ListItemDefaults.elevation().draggedElevation

/**
 * The elevation of a row's or a tile's list item. While [raised], as its swipe tells
 * [EntrySwipe.raised], it takes [RAISED_ELEVATION], so its shadow keeps it apart from the entries of
 * the same colour it passes over. A lifted entry takes the dragged elevation, which is the same, so a
 * swipe and a lift never pull it two ways; the list item moves between its elevations on its own
 * spatial motion.
 */
internal fun entryElevation(raised: Boolean): ListItemElevation =
    ListItemDefaults.elevation(elevation = if (raised) RAISED_ELEVATION else 0.dp)

/**
 * How far an entry laid out at [place] travels toward [side], right when positive, to leave
 * [window]: from where it is laid out to the window's edge on that side, which covers the list's
 * margins and any system bar beside the list, and on by [shadow]. Rows and tiles fly off alike by
 * this. An entry that is not laid out has nowhere to fly from, and goes nowhere.
 */
internal fun flyDistance(place: LayoutCoordinates?, side: Float, window: WindowInfo, shadow: Float): Float {
    if (place == null || !place.isAttached) return 0f
    val left = place.positionInWindow().x
    val toEdge = if (side > 0f) window.containerSize.width - left else left + place.size.width
    return toEdge.coerceAtLeast(0f) + shadow
}

/**
 * An entry's long-press menu: whether it is [expanded], and [at] where the latest touch on the entry
 * went down, which the menu reads only as it opens, so a touch, as each scroll starts with, composes
 * nothing again.
 */
@Stable
internal class EntryMenuState {
    var expanded by mutableStateOf(false)
    var at = Offset.Zero
}

/**
 * An entry that swipes as a notification does, for a row or a tile, drawn as [handle] gives it, with
 * the row's or the tile's own [content]. Behind the content, what the swipe shows takes the entry's
 * shape, leans as far as its magnet leans it, and fades as the swipe's backdrop does; the content
 * moves by the swipe's shift and the entry's lean, on whole pixels. Once its swipe holds it
 * [hidden][EntrySwipe.hidden], the entry keeps its room but is not placed, so it neither shows nor
 * takes a touch, its gestures included. Every touch on the entry, its handle included, is held as
 * the handle's touch, the one operation of the page the entry's tap, long press, swipe and pick-up
 * all belong to. The entry's menu opens where the touch went down, while the entry is listed, and
 * closes as the entry is dragged. [modifier] comes before the swipe's gestures and the pick-up after
 * them, so the entry's own gestures see each touch before the swipe does. The entry swipes while
 * [EntryHandle.swipeEnabled]; a swipe the page's other operations refuse is refused as its drag
 * starts, as [entrySwipe] weighs it.
 */
@Composable
internal fun SwipeableEntry(handle: EntryHandle, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val swipe = handle.swipe
    val magnet = handle.magnet
    val menu = handle.menu
    Box(
        modifier
            .layout { measurable, constraints ->
                val placeable = measurable.measure(constraints)
                // Read as it is placed, so hiding and showing the entry places it again without
                // measuring or composing it again.
                layout(placeable.width, placeable.height) { if (!swipe.hidden) placeable.place(0, 0) }
            }
            .trackTouch(handle.touch) { menu.at = it }
            .entrySwipe(swipe, handle.touch, handle.swipeEnabled)
            .favoriteHold(handle.grip, onDragged = { menu.expanded = false }),
    ) {
        SwipeBackground(
            swipe.direction,
            swipe.armed,
            swipe.becomesFavorite,
            handle.shape,
            Modifier.matchParentSize().graphicsLayer {
                translationX = onWholePixels(magnet.backdrop.value.value)
                alpha = swipe.backdrop.value
            },
        )
        Box(
            Modifier.graphicsLayer {
                translationX = onWholePixels(swipe.shift.value.value + magnet.lean.value.value)
            },
        ) {
            content()
        }
        val opened = menu.expanded && handle.container.listed
        LaunchedEffect(opened) {
            if (opened) handle.actions.onMenu()
        }
        EntryMenu(
            entry = handle.entry,
            at = { menu.at },
            expanded = opened,
            onDismiss = { menu.expanded = false },
            actions = handle.actions,
        )
    }
}

/**
 * Shown behind a row being swiped. Once letting go would act, the icon grows and the colours turn
 * to those of the result: the error colours for deleting, the tertiary colours favorites use for a
 * new favorite, and the primary colours of other entries for one that stops being a favorite.
 */
@Composable
private fun SwipeBackground(
    direction: SwipeToDismissBoxValue,
    armed: Boolean,
    becomesFavorite: Boolean,
    shape: Shape,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val (armedContainer, armedContent) = when {
        direction == SwipeToDismissBoxValue.EndToStart -> colors.errorContainer to colors.onErrorContainer
        becomesFavorite -> colors.tertiaryContainer to colors.onTertiaryContainer
        else -> colors.primaryContainer to colors.onPrimaryContainer
    }
    val container by animateColorAsState(
        if (armed) armedContainer else colors.surfaceContainerHighest,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "swipe-container",
    )
    val content by animateColorAsState(
        if (armed) armedContent else colors.onSurfaceVariant,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "swipe-icon",
    )
    val scale by animateFloatAsState(
        if (armed) 1.25f else 1f,
        MaterialTheme.motionScheme.fastSpatialSpec(),
        label = "swipe-scale",
    )
    val (alignment, icon) = when (direction) {
        SwipeToDismissBoxValue.StartToEnd ->
            Alignment.CenterStart to if (becomesFavorite) R.drawable.ic_star_filled else R.drawable.ic_star
        SwipeToDismissBoxValue.EndToStart -> Alignment.CenterEnd to R.drawable.ic_delete
        SwipeToDismissBoxValue.Settled -> null to null
    }
    Box(
        modifier = modifier
            // Drawn in the shape as it is at each frame, since the corners change with the neighbours
            // and the pull; a clip keeps the outline it was first made with and may show square corners.
            .drawBehind {
                if (alignment != null) drawOutline(shape.createOutline(size, layoutDirection, this), container)
            }
            .padding(horizontal = 24.dp),
        contentAlignment = alignment ?: Alignment.Center,
    ) {
        if (icon != null) {
            Icon(
                painterResource(icon),
                contentDescription = null,
                tint = content,
                modifier = Modifier.scale(scale),
            )
        }
    }
}

/**
 * The long-press menu, in the grouped expressive style: what to do with the entry, then deleting it.
 * It opens at where [at] gives, where the long press touched the entry, as a context menu opens at
 * its pointer: from there toward the end and downward, or toward the start or upward where there is
 * no room.
 */
@Composable
private fun EntryMenu(entry: HistoryEntry, at: () -> Offset, expanded: Boolean, onDismiss: () -> Unit, actions: EntryActions) {
    // The touch is read through the latest lambda, so the position, and the popup placed by it, stay
    // the same across recompositions rather than being made anew with each new lambda.
    val touch by rememberUpdatedState(at)
    val position = remember {
        MenuAnchorPosition.Custom(
            xCandidates = {
                val x = anchorBounds.left + touch().x.roundToInt()
                if (layoutDirection == LayoutDirection.Ltr) intListOf(x, x - menuSize.width) else intListOf(x - menuSize.width, x)
            },
            yCandidates = {
                val y = anchorBounds.top + touch().y.roundToInt()
                intListOf(y, y - menuSize.height)
            },
        )
    }
    val placed = MenuDefaults.rememberDropdownMenuPopupPositionProvider(position)
    val pinned = remember(placed) { PinnedPosition(placed) }
    SideEffect { pinned.track(expanded) }
    MenuPopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        popupPositionProvider = pinned,
    ) {
        val keep = buildList {
            if (entry.favorite) {
                add(MenuEntry(R.string.favorite_remove, R.drawable.ic_star_filled) { actions.onFavorite(entry, false) })
                add(MenuEntry(R.string.rename, R.drawable.ic_edit) { actions.onRename(entry) })
                if (entry.text != actions.topFavorite) {
                    add(MenuEntry(R.string.favorite_move_top, R.drawable.ic_vertical_align_top) { actions.onMoveToTop(entry) })
                }
                if (entry.shortcut) {
                    add(MenuEntry(R.string.shortcut_remove, R.drawable.ic_app_shortcut) { actions.onShortcut(entry, false) })
                } else {
                    // A full set stays visible but disabled, so the limit explains itself.
                    add(
                        MenuEntry(
                            R.string.shortcut_add,
                            R.drawable.ic_app_shortcut,
                            enabled = !actions.shortcutsFull,
                            note = if (actions.shortcutsFull) R.string.shortcut_full else null,
                        ) { actions.onShortcut(entry, true) },
                    )
                }
            } else {
                add(MenuEntry(R.string.favorite, R.drawable.ic_star) { actions.onFavorite(entry, true) })
                if (!actions.namesFavorites) {
                    add(MenuEntry(R.string.rename_and_favorite, R.drawable.ic_edit) { actions.onNameAndFavorite(entry) })
                }
                add(MenuEntry(R.string.rename, R.drawable.ic_edit) { actions.onRename(entry) })
            }
        }
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 2)) {
            keep.forEachIndexed { index, item ->
                MenuRow(item, MenuDefaults.itemShape(index, keep.size).shape, onDismiss)
            }
        }
        Spacer(Modifier.height(MenuDefaults.GroupSpacing))
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(1, 2)) {
            MenuRow(
                MenuEntry(R.string.delete, R.drawable.ic_delete) { val _ = actions.onDelete(entry) },
                MenuDefaults.itemShape(0, 1).shape,
                onDismiss,
                destructive = true,
            )
        }
    }
}

/**
 * Keeps a menu opened at a touch where it first opened, until it opens again. The entry it opens on
 * may move under it: one lifted by the long press follows the finger's small movements, settles back
 * as the finger lifts, and is dragged away as the menu closes. A popup is a window of its own, placed
 * a frame after the page moves, so following the entry it would trail and shake.
 */
private class PinnedPosition(private val placed: DropdownMenuPopupPositionProvider) : DropdownMenuPopupPositionProvider {
    // The origin the menu grows from, which the placement worked out with the place it keeps.
    override val transformOrigin: TransformOrigin get() = placed.transformOrigin

    private var pinned: IntOffset? = null
    private var pinnedSize = IntSize.Zero
    private var open = false

    /** A menu opening anew is placed anew; one open, or still closing, keeps its place. */
    fun track(expanded: Boolean) {
        if (expanded && !open) pinned = null
        open = expanded
    }

    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        // Placed again only if its own size changes, as it does once its content is first measured.
        pinned?.let { if (popupContentSize == pinnedSize) return it }
        return placed.calculatePosition(anchorBounds, windowSize, layoutDirection, popupContentSize).also {
            pinned = it
            pinnedSize = popupContentSize
        }
    }
}

/** An item of a menu in the grouped expressive style, which [MenuRow] draws; [note] explains why it is disabled. */
internal class MenuEntry(
    @StringRes val label: Int,
    @DrawableRes val icon: Int,
    val enabled: Boolean = true,
    @StringRes val note: Int? = null,
    val run: () -> Unit,
)

@Composable
internal fun MenuRow(item: MenuEntry, shape: Shape, onDismiss: () -> Unit, destructive: Boolean = false) {
    val colors = if (destructive) {
        MenuDefaults.itemColors(
            textColor = MaterialTheme.colorScheme.error,
            leadingIconColor = MaterialTheme.colorScheme.error,
        )
    } else {
        MenuDefaults.itemColors()
    }
    val noteRes = item.note
    val note: (@Composable () -> Unit)? = if (noteRes == null) null else {
        { Text(stringResource(noteRes, FavoriteShortcuts.MAX)) }
    }
    DropdownMenuItem(
        onClick = {
            onDismiss()
            item.run()
        },
        text = { Text(stringResource(item.label)) },
        shape = shape,
        enabled = item.enabled,
        supportingText = note,
        leadingIcon = {
            Icon(painterResource(item.icon), contentDescription = null, modifier = Modifier.size(MenuDefaults.LeadingIconSize))
        },
        colors = colors,
    )
}

/**
 * [text] with a break allowed between neighbouring characters that a line breaker would otherwise
 * keep together, or null when it breaks well as it is. Text without spaces, such as a link, a key or
 * an account name, can otherwise break only at the few places a line breaker finds in it, as after a
 * colon or a slash, which leaves a short piece alone on the first line and pushes the rest to the
 * second, where it is cut off. The break is allowed only between two characters that are both ASCII
 * or Latin, Greek or Cyrillic letters, since those make up such text. Chinese, Japanese and Korean
 * text breaks between characters already, keeping its rules for punctuation and small kana; Thai,
 * Lao, Khmer and Myanmar break between words found by dictionary; so these, emoji and anything else,
 * along with every place where one meets the characters above, are left to the system's line
 * breaker. Text with spaces breaks between its words and is left alone.
 */
internal fun breakAnywhere(text: String): String? {
    if (text.any { it.isWhitespace() }) return null
    val characters = BreakIterator.getCharacterInstance().apply { setText(text) }
    var inserted = false
    val broken = buildString {
        var start = characters.first()
        var end = characters.next()
        var previousBreakable = false
        while (end != BreakIterator.DONE) {
            val breakable = breaksAnywhere(text, start, end)
            if (previousBreakable && breakable) {
                append(ZERO_WIDTH_SPACE)
                inserted = true
            }
            append(text, start, end)
            previousBreakable = breakable
            start = end
            end = characters.next()
        }
    }
    return broken.takeIf { inserted }
}

/** The scripts whose letters [breakAnywhere] may break between, besides ASCII. */
private val BREAKABLE_SCRIPTS = setOf(
    Character.UnicodeScript.LATIN,
    Character.UnicodeScript.GREEK,
    Character.UnicodeScript.CYRILLIC,
)

/**
 * Whether the character from [start] to [end] of [text], one grapheme cluster, is made only of ASCII,
 * letters of [BREAKABLE_SCRIPTS] and the combining marks on them, so a break beside it does no harm.
 */
private fun breaksAnywhere(text: String, start: Int, end: Int): Boolean =
    text.substring(start, end).codePoints().allMatch { point ->
        val script = Character.UnicodeScript.of(point)
        when {
            point < 0x80 -> true
            Character.getType(point).toByte() in COMBINING_MARKS ->
                script == Character.UnicodeScript.INHERITED || script in BREAKABLE_SCRIPTS
            else -> Character.isLetter(point) && script in BREAKABLE_SCRIPTS
        }
    }

/** The kinds of character that combine with the one before them, as accents do. */
private val COMBINING_MARKS = setOf(Character.NON_SPACING_MARK, Character.COMBINING_SPACING_MARK, Character.ENCLOSING_MARK)

private const val ZERO_WIDTH_SPACE = '\u200B'
