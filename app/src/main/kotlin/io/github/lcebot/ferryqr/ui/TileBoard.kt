package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.VectorConverter
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.Measurable
import androidx.compose.ui.layout.MeasureResult
import androidx.compose.ui.layout.MeasureScope
import androidx.compose.ui.layout.Placeable
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import io.github.lcebot.ferryqr.history.HistoryEntry
import java.util.WeakHashMap
import kotlin.math.max
import kotlin.math.roundToInt
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * What the tiles are laid out from: their contents in order, how wide each one's own content makes
 * it, the room across, the gap between tiles, and the columns of a grid, if they line up in one.
 */
internal data class TileInputs(
    val keys: List<String>,
    val widths: Map<String, Int>,
    val available: Int,
    val gap: Int,
    val columns: Int?,
) {
    fun arrange(keys: List<String> = this.keys): TileArrangement = arrangeTiles(keys, { widths[it] ?: 0 }, available, gap, columns)

    companion object {
        val NONE = TileInputs(emptyList(), emptyMap(), 0, 0, null)
    }
}

/** How small a tile is as it fades out or before it fades in. */
private const val HIDDEN_SCALE = 0.8f

/**
 * How far a tile has come into view: its opacity changes on [effects] and its scale on [spatial],
 * as Material motion separates what changes how a thing looks from what changes its size.
 */
internal class TileShow(visible: Boolean) {
    val alpha = Animatable(if (visible) 1f else 0f)
    val scale = Animatable(if (visible) 1f else HIDDEN_SCALE)

    suspend fun show(visible: Boolean, effects: FiniteAnimationSpec<Float>, spatial: FiniteAnimationSpec<Float>) = coroutineScope {
        launch { alpha.animateTo(if (visible) 1f else 0f, effects) }
        launch { scale.animateTo(if (visible) 1f else HIDDEN_SCALE, spatial) }
    }

    suspend fun snap(visible: Boolean) {
        alpha.snapTo(if (visible) 1f else 0f)
        scale.snapTo(if (visible) 1f else HIDDEN_SCALE)
    }
}

/**
 * One tile, kept from when it first shows until it has left: the [entry] it was last listed as, so
 * one leaving still shows it, how far it has come into view, the [handle] it was last composed with,
 * and where it is drawn.
 */
internal class TileRecord(var entry: HistoryEntry, visible: Boolean) {
    val key: String = entry.text
    val show = TileShow(visible)

    /** The tile's handle as its composition last kept it, which tells how the tile is drawn among the others. */
    var handle: EntryHandle? = null

    /**
     * Where the tile in its place is drawn, and how wide, while it moves to a new place, whose width
     * can differ as rows share out what they have left. The tiles are laid out by hand, so each
     * follows its place from where it is drawn, as a lazy list's items do, rather than from where a
     * separate pass of the layout might put it. The layout only reads where it is drawn, and the
     * board moves it, springing on from where it is and as fast as it moves when its place changes
     * again on the way.
     */
    val motion = SpringFollower(Animatable(Rect.Zero, Rect.VectorConverter))

    /** Where the tile was last placed in its place, where it fades out once it leaves. */
    var lastRect: Rect? = null
        private set

    /** Keeps where the tile is placed as [lastRect], made anew only once it moves. */
    fun keepPlace(x: Float, y: Float, width: Int, height: Int) {
        val last = lastRect
        if (last != null && last.left == x && last.top == y && last.width == width.toFloat() && last.height == height.toFloat()) return
        lastRect = Rect(x, y, x + width, y + height)
    }

    /** Where the tile is drawn while it follows its place, or null while it has none to follow. */
    val drawnAt: Rect? get() = motion.takeIf { it.placed }?.value?.value

    /**
     * How the tile is drawn among the others, from how far it has come into view and how its handle
     * lifts it, while it is [visible] in its place or in hand, raised as [EntryHandle.lifted] raises
     * a row.
     */
    fun drawing(visible: Boolean): TileDrawing = when {
        !visible && show.alpha.value == 0f -> TileDrawing.Hidden
        handle?.lifted == true -> TileDrawing.Lifted
        visible -> TileDrawing.Resting
        else -> TileDrawing.Leaving
    }
}

/** How a tile is drawn among the others, wherever it is drawn. */
internal enum class TileDrawing {
    /**
     * Faded out: not placed at all, so it takes no touches. One its swipe hides once flown off is
     * hidden by [SwipeableEntry], as a row is.
     */
    Hidden,

    /**
     * In hand or gliding into its place, or being swiped, flying off or flying back: what the user is
     * doing, so drawn whole over every other tile.
     */
    Lifted,

    /**
     * At rest in view: cut off where the list shows the tiles up to, so one in a row that comes into
     * view, as they unfold or gain a row, is uncovered as they grow rather than drawn over the rows
     * below before those have moved.
     */
    Resting,

    /** Fading out of view: drawn whole where it was. */
    Leaving,
}

/** A tile as it is composed: its [record], and its [entry] as listed, or as last listed while it is [gone]. */
internal class ShownTile(val entry: HistoryEntry, val record: TileRecord, val gone: Boolean)

/** Whether [tile] is in view: one in hand or gliding into its place, or one in a row shown, and never one [gone]. */
internal fun tileVisible(tile: String, gone: Boolean, session: FavoriteDragSession, arrangement: TileArrangement, rowsShown: Int): Boolean {
    if (gone) return false
    if (session.isMoving(tile)) return true
    val spot = arrangement.byKey[tile] ?: return false
    return spot.row < rowsShown
}

/**
 * The favorites as tiles, in one place for the page and for [session], which moves a tile in hand
 * through it as its [FavoriteDragLayout]. It keeps each tile's [TileRecord] from when it first shows
 * until it has left: faded out, or flown off and let go once undoing can no longer bring it back,
 * those deleted waiting with the list's departures meanwhile. What the tiles are laid out from comes
 * from their composition through [composed], and only measuring, which alone knows how tall their
 * rows come out, tells where the tiles and the drop zone go. It leaves those places as [targets] and
 * [zoneTarget], and [follow] and the [zone] move what is drawn toward them, so measuring starts
 * nothing itself. The gestures act on what is on screen between compositions.
 */
@Stable
internal class TileBoard(private val session: FavoriteDragSession) : FavoriteDragLayout {
    private val records = mutableStateMapOf<String, TileRecord>()

    /** Records made for tiles composed for the first time, until that composition is kept. */
    private val made = HashMap<String, TileRecord>()

    /** Whether the first tiles have been kept. Tiles there from the start are simply there; those that come later grow and fade in. */
    private var started = false

    /** What the tiles were last composed from, and how they were arranged for it. */
    private var inputs = TileInputs.NONE
    private var arrangement = TileInputs.NONE.arrange()
    private var rowsShown = 0

    /**
     * How tall each row of tiles comes out as the list item lays its tiles out, the same as a
     * history row with as many lines, measured each time the tiles are laid out.
     */
    private val heights = RowHeights()

    /**
     * What each pass of measuring keeps for its placing, one for the lookahead pass and one for the
     * pass that lays the tiles out, so measuring on every frame of a glide makes no garbage and
     * neither pass places what the other measured.
     */
    private val ahead = MeasureBuffers()
    private val main = MeasureBuffers()

    /**
     * The arrangement worked out for an order a drag has moved on ahead of the composition, and what
     * it was worked out for, as every step of a drag asks again until the tiles are composed anew.
     */
    private var arranged: Triple<TileInputs, List<String>, TileArrangement>? = null

    /** Where each tile in its place goes, as measuring last found. */
    private var targets by mutableStateOf<Map<String, Rect>>(emptyMap())

    /** Where the tile last picked up will land, as measuring last found, or null once it is neither in hand nor gliding into its place. */
    var zoneTarget by mutableStateOf<Rect?>(null)
        private set

    /** Marks where the tile in hand will land. */
    val zone = DropZone(Rect.VectorConverter, Rect.Zero)

    /**
     * How much of the tiles the list shows from their top, in pixels, as their height springs to
     * the rows shown; unbounded until the tiles are first laid out.
     */
    var shownHeight by mutableIntStateOf(Int.MAX_VALUE)

    private val loop = FollowerLoop { records.values.map { it.motion } }

    /**
     * What the finger was last over, so the tile in hand moves once on coming over another tile
     * and not again while the finger stays over it, as the tiles move around beneath.
     */
    private var lastOver: String? = null

    /**
     * The tiles to compose: those of [present] in their order, then those still leaving. A tile
     * there from the start is in view at once where [visible] says it is.
     */
    fun tiles(present: List<HistoryEntry>, visible: (String) -> Boolean): List<ShownTile> {
        val listed = present.mapTo(HashSet()) { it.text }
        val shown = present.map { entry ->
            val record = records[entry.text] ?: made.getOrPut(entry.text) {
                TileRecord(entry, !started && visible(entry.text))
            }
            ShownTile(entry, record, gone = false)
        }
        val leaving = records.values.filter { it.key !in listed }.map { ShownTile(it.entry, it, gone = true) }
        return shown + leaving
    }

    /**
     * Takes [tiles] once the composition they were composed in is kept, keeping their records, with
     * what they were composed from: [inputs], arranged as [arrangement], with [rowsShown] of their
     * rows in view.
     */
    fun composed(tiles: List<ShownTile>, inputs: TileInputs, arrangement: TileArrangement, rowsShown: Int) {
        this.inputs = inputs
        this.arrangement = arrangement
        this.rowsShown = rowsShown
        started = true
        made.clear()
        tiles.forEach { tile ->
            if (tile.gone) return@forEach
            val record = tile.record
            record.entry = tile.entry
            if (records[record.key] !== record) records[record.key] = record
        }
    }

    /** Lets go of [record], of a tile that has left; tiles leave only this way, or all together through [left]. */
    fun forget(record: TileRecord) {
        if (records[record.key] === record) records.remove(record.key)
    }

    /**
     * The tiles have left the list's composition, scrolled far out of view or gone with the last
     * favorite, so each comes back as it first showed. A tile deleted meanwhile waits with the
     * departures, which hand its swipe back if undoing brings it back.
     */
    fun left() {
        records.clear()
        made.clear()
        started = false
        targets = emptyMap()
        zoneTarget = null
    }

    /** Moves the tiles drawn toward the places measuring leaves, on [move], until cancelled. */
    suspend fun follow(move: () -> AnimationSpec<Rect>) {
        coroutineScope {
            launch { loop.run() }
            snapshotFlow { targets }.collect { settled ->
                // A tile in hand or fading out has no place to follow, so one set down starts afresh in its place.
                records.values.forEach { if (it.key !in settled) it.motion.unplace() }
                settled.forEach { (tile, place) -> records[tile]?.let { loop.moveTo(it.motion, place, move()) } }
            }
        }
    }

    // A spatial spring narrowing a tile into a row that no longer widens it overshoots past its own
    // width before it settles, which would wrap its text for a moment. A tile is never laid out
    // narrower than its own width, so the spring springs back only as far as that.
    private fun atLeastOwn(tile: String, width: Float): Int =
        max(width.roundToInt(), minOf(inputs.widths[tile] ?: 0, inputs.available)).coerceAtLeast(0)

    /**
     * Lays out [tiles], measured by [measurables], each in its place among the rows shown, those in
     * hand or gliding into their places where the session draws them, and the drop zone, the last of
     * [measurables], where the tile it marks will land. Where each tile goes is left as [targets] only
     * when it changes, so a frame that moves the tiles along their way publishes nothing.
     */
    fun measure(scope: MeasureScope, measurables: List<Measurable>, constraints: Constraints, tiles: List<ShownTile>): MeasureResult {
        val arrangement = this.arrangement
        val rowsShown = this.rowsShown
        val rows = arrangement.rows
        val count = tiles.size
        val zoneMeasurable = measurables[count]
        val buffers = if (scope.isLookingAhead) ahead else main
        buffers.fit(count, rows)
        val placeables = buffers.placeables
        val tallest = buffers.tallest
        val movingTallest = buffers.movingTallest
        tallest.fill(0, 0, rows)
        movingTallest.fill(0, 0, rows)
        // Tiles in their places take the height the list item gives itself at the width they are
        // drawn at, as the rows below do, and each row is as tall as its tallest tile. Only a name
        // too long for a whole row wraps to a second line, and such a tile has its row to itself,
        // so a row never holds tiles of different heights. Tiles in hand or gliding into their
        // places and those fading out keep the size they are drawn at, and a row holding only tiles
        // that move keeps the height they are drawn at.
        for (i in 0 until count) {
            placeables[i] = null
            val tile = tiles[i]
            if (tile.gone) continue
            val key = tile.record.key
            val spot = arrangement.byKey[key] ?: continue
            val moving = session.positionOf(key)
            if (moving != null) {
                movingTallest[spot.row] = max(movingTallest[spot.row], moving.height.roundToInt())
                continue
            }
            val width = atLeastOwn(key, tile.record.drawnAt?.width ?: spot.width.toFloat())
            val placeable = measurables[i].measure(Constraints(minWidth = width, maxWidth = width))
            placeables[i] = placeable
            tallest[spot.row] = max(tallest[spot.row], placeable.height)
        }
        for (row in 0 until rows) if (tallest[row] == 0) tallest[row] = movingTallest[row]
        val heights = heights
        heights.update(tallest, rows, arrangement.gap)
        // Where each tile is drawn: a tile in its place glides to a new one, in place and width,
        // from where it is drawn; one that moves and one fading out are drawn where they are, and a
        // tile set down starts afresh in its place.
        val published = targets
        var inPlace = 0
        var moved = false
        for (i in 0 until count) {
            val tile = tiles[i]
            val record = tile.record
            val key = record.key
            var drawn = session.positionOf(key)
            if (drawn == null) {
                if (tile.gone) {
                    drawn = record.lastRect
                } else {
                    val spot = arrangement.byKey[key]
                    if (spot != null) {
                        inPlace++
                        if (!published[key].isAt(spot, heights)) moved = true
                        drawn = record.drawnAt ?: arrangement.rectOf(spot, heights)
                    }
                }
            }
            if (drawn == null) {
                placeables[i] = null
                continue
            }
            buffers.x[i] = drawn.left
            buffers.y[i] = drawn.top
            if (placeables[i] == null) {
                placeables[i] = measurables[i].measure(
                    Constraints.fixed(atLeastOwn(key, drawn.width), drawn.height.roundToInt().coerceAtLeast(0)),
                )
            }
        }
        if (moved || inPlace != published.size) {
            targets = HashMap<String, Rect>(inPlace).also { settled ->
                tiles.forEach { tile ->
                    val key = tile.record.key
                    if (tile.gone || session.positionOf(key) != null) return@forEach
                    arrangement.byKey[key]?.let { settled[key] = arrangement.rectOf(it, heights) }
                }
            }
        }
        // The drop zone marks where the tile last picked up will land, as large as its place there,
        // and follows that place as the tiles do theirs.
        val landing = session.marked?.takeIf { session.isMoving(it) }?.let { arrangement.byKey[it] }
            ?.let { spot -> zoneTarget?.takeIf { it.isAt(spot, heights) } ?: arrangement.rectOf(spot, heights) }
        zoneTarget = landing
        val ghost = zone.alpha.value
        val zoneDrawn = landing?.let { place -> zone.drawnAt?.takeIf { ghost > 0f } ?: place }
        val zonePlaceable = zoneDrawn?.let {
            zoneMeasurable.measure(Constraints.fixed(it.width.roundToInt().coerceAtLeast(0), it.height.roundToInt().coerceAtLeast(0)))
        }
        return scope.layout(constraints.maxWidth, heights.total(rowsShown)) {
            if (zoneDrawn != null && zonePlaceable != null && ghost > 0f) {
                zonePlaceable.placeRelative(zoneDrawn.left.roundToInt(), zoneDrawn.top.roundToInt())
            }
            for (i in 0 until count) {
                val placeable = placeables[i] ?: continue
                val tile = tiles[i]
                val record = tile.record
                val visible = tileVisible(record.key, tile.gone, session, arrangement, rowsShown)
                val drawing = record.drawing(visible)
                if (drawing == TileDrawing.Hidden) continue
                val x = buffers.x[i]
                val y = buffers.y[i]
                if (!tile.gone) record.keepPlace(x, y, placeable.width, placeable.height)
                val top = y.roundToInt()
                placeable.placeRelativeWithLayer(x.roundToInt(), top, zIndex = if (drawing == TileDrawing.Lifted) 1f else 0f) {
                    if (drawing == TileDrawing.Resting) {
                        val below = shownHeight.toFloat() - top
                        if (below < size.height) {
                            clip = true
                            shape = CutOffBelow(below)
                        }
                    }
                }
            }
        }
    }

    /**
     * The tiles arranged in [order]: as last composed, or, for an order a drag has moved on ahead of
     * the composition, worked out once for it.
     */
    private fun arrange(order: List<String>): TileArrangement {
        if (inputs.keys == order) return arrangement
        arranged?.let { (from, keys, arrangement) -> if (from === inputs && keys == order) return arrangement }
        val keys = order.toList()
        return inputs.arrange(keys).also { arranged = Triple(inputs, keys, it) }
    }

    override fun place(key: String, order: List<String>): Rect? {
        val arrangement = arrange(order)
        return arrangement.byKey[key]?.let { arrangement.rectOf(it, heights) }
    }

    override fun drawnAt(key: String): Rect? = records[key]?.drawnAt

    override fun pickedUp(key: String, fresh: Boolean) {
        lastOver = key
        // A new tile's zone starts in its place, as a new row's does, rather than gliding over from
        // the place of the tile before. Its place is given at once, so the zone never starts in the
        // last one's.
        if (fresh) {
            zoneTarget = place(key, session.order)
            zone.restart()
        }
    }

    /** Moves the tile in hand into the place of the tile the finger is over, or past the end of a row it is held past. */
    override fun hover(key: String, at: Rect, grab: Offset, order: List<String>): HeldMove? {
        val hover = arrange(order).hover(key, order, at.topLeft + grab, rowsShown, heights)
        val over = hover?.over ?: key
        if (over == lastOver) return null
        lastOver = over
        return hover?.let { HeldMove(it.at) }
    }

    /** Where the tile in hand is, within the list item [TILES_KEY] that holds the tiles. */
    override fun reach(key: String, at: Rect, order: List<String>, info: LazyListLayoutInfo, bottom: Float): HeldReach? {
        val block = info.visibleItemsInfo.firstOrNull { it.key == TILES_KEY } ?: return null
        val top = block.offset + at.top
        return HeldReach(top, top + at.height, -block.offset.toFloat(), block.offset + block.size - bottom)
    }

    /**
     * The tiles around each pull, with the arrangement and the rows shown they were worked out
     * among. Held only as long as the pull itself, which the list lets go of once it settles.
     */
    private val neighbours = WeakHashMap<Pull, Triple<TileArrangement, Int, Map<String, Relation>>>()

    /**
     * How [tile] stands to [pull] among [arrangement], or null where it takes no part. The tiles
     * around each pull are worked out once for it, and looked up on every step of every finger.
     */
    fun relation(pull: Pull, tile: String, arrangement: TileArrangement): Relation? {
        if (pull.group != TILES_GROUP) return null
        // What the swipe shows behind the pulled tile leans with the tiles beside it, so they do not
        // slide in under it.
        if (pull.key == tile) return Relation(0f, 0f, 1f, Corners.ALL, Corners.ALL, backdrop = NEAR_TILE_SHARE)
        val worked = neighbours[pull]?.takeIf { (among, rows, _) -> among === arrangement && rows == rowsShown }
            ?: Triple(arrangement, rowsShown, tileNeighbours(pull.key as? String ?: return null, arrangement, rowsShown))
                .also { neighbours[pull] = it }
        return worked.third[tile]
    }
}

/** What one pass of measuring the tiles keeps for its placing, grown as the tiles and rows need. */
private class MeasureBuffers {
    var placeables = arrayOfNulls<Placeable>(0)
        private set
    var x = FloatArray(0)
        private set
    var y = FloatArray(0)
        private set
    var tallest = IntArray(0)
        private set
    var movingTallest = IntArray(0)
        private set

    fun fit(tiles: Int, rows: Int) {
        if (placeables.size < tiles) {
            placeables = arrayOfNulls(tiles)
            x = FloatArray(tiles)
            y = FloatArray(tiles)
        }
        if (tallest.size < rows) {
            tallest = IntArray(rows)
            movingTallest = IntArray(rows)
        }
    }
}

/** Whether this is the place of [spot] in rows of [heights], so a place that has not moved is kept rather than made again. */
private fun Rect?.isAt(spot: TileSpot, heights: RowHeights): Boolean {
    if (this == null) return false
    val top = heights.top(spot.row).toFloat()
    return left == spot.x.toFloat() && this.top == top &&
        right == (spot.x + spot.width).toFloat() && bottom == top + heights.height(spot.row)
}

/** Keeps what it shapes down to [bottom] pixels from its top, for a tile the favorites do not yet show whole. */
private class CutOffBelow(private val bottom: Float) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline =
        Outline.Rectangle(Rect(0f, 0f, size.width, bottom.coerceIn(0f, size.height)))
}
