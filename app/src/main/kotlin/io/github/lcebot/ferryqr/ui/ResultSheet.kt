@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.CardAction
import io.github.lcebot.ferryqr.dispatch.CardSection
import io.github.lcebot.ferryqr.dispatch.ResultCard
import io.github.lcebot.ferryqr.generate.CodeDrawing
import io.github.lcebot.ferryqr.generate.CodeType
import io.github.lcebot.ferryqr.scan.MINI_PROGRAM_FORMAT
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.withContext

/**
 * A result card in a sheet of its own, which shows what the card's actions report, and [messages]
 * about the card from outside it. The card notes [seenBefore], when its code was scanned before. [onClosed] follows once the sheet has closed, dismissed or after
 * another app took over. Once [closing], the sheet slides away as when dismissed, for a close asked
 * from outside it.
 */
@Composable
fun ResultSheet(
    card: ResultCard,
    closing: Boolean = false,
    messages: Flow<String> = emptyFlow(),
    seenBefore: String? = null,
    onClosed: (CloseReason) -> Unit,
) {
    CardSheet(onClosed = onClosed, messages = messages) { onAction, onMessage, onClose ->
        if (closing) LaunchedEffect(Unit) { onClose() }
        ResultCardContent(
            card = card,
            onAction = onAction,
            onMessage = onMessage,
            modifier = Modifier.verticalScroll(rememberScrollState()),
            seenBefore = seenBefore,
        )
    }
}

/** The margin a result card keeps from the sides and the bottom of its sheet. */
internal val CARD_MARGIN = 24.dp

/** The space between the parts of a result card. */
private val CARD_GAP = 12.dp

/**
 * The height of the drag handle over a result card, Material's own: a 4dp bar with 22dp above and
 * below it.
 */
private val SHEET_HANDLE = 48.dp

/** A code's picture together with the format it is drawn in, and the [code] it is the base of when drawn from content. */
private data class Drawing(val bitmap: Bitmap, val type: CodeType, val code: CodeDrawing?)

/**
 * The body of a result card, shared by the scanner's sheet and the image sheet, with the margin it
 * keeps from the sheet's sides and bottom. A code drawn again in history can be drawn in another
 * format for the reader at hand, for as long as the card is open; the entry keeps the format it was
 * read in. [onMessage] shows what the code's toolbar reports. [above] is what the sheet shows over
 * the card, which an enlarged code leaves room for. [seenBefore], when the code was scanned before,
 * joins the card's notes after its warnings.
 */
@Composable
fun ResultCardContent(
    card: ResultCard,
    onAction: (CardAction) -> Unit,
    onMessage: (Int) -> Unit,
    modifier: Modifier = Modifier,
    above: Dp = 0.dp,
    seenBefore: String? = null,
) {
    val notes = remember(card.notes, seenBefore) {
        card.notes.map { CardNote(it, warning = true) } + listOfNotNull(seenBefore?.let { CardNote(it, warning = false) })
    }
    val original = remember(card.format) { CodeType.ofReaderName(card.format) }
    // Keyed on the content rather than the card, which is built again whenever an app's readiness
    // changes, so the format picked stays until another code is shown.
    var shown by rememberSaveable(card.raw, card.format) { mutableStateOf<CodeType?>(null) }
    // Saved alongside, so the picker comes back with the card when the screen turns.
    var picking by rememberSaveable(card.raw, card.format) { mutableStateOf(false) }
    // A mini program code means something only as one; its content drawn in another format would not.
    val switchable = card.exportable && card.raw.isNotEmpty() && card.format.isNotEmpty() && card.format != MINI_PROGRAM_FORMAT
    // What the card's own picture is drawn as: the original when the content fits it, as history
    // redraws it, else the QR code it falls back to. A picture not drawn from content counts as a
    // QR code, which shows it square.
    val drawnAs = card.drawing?.type ?: CodeType.QR
    // Drawn off the main thread. The picture and its format change together once the new drawing is
    // ready, so the code shown until then keeps the look of its own format.
    val redrawn by produceState<CodeDrawing?>(null, card.raw, shown) {
        value = shown?.let { type -> withContext(Dispatchers.Default) { CodeDrawing.of(card.raw, type) } }
    }
    val drawing = redrawn?.takeIf { shown != null }?.let { Drawing(it.base, it.type, it) }
        ?: card.image?.let { Drawing(it, drawnAs, card.drawing) }
    // Measured, as it is as tall as the favorite toggle's touch target only when the card has one.
    var kindHeight by remember { mutableIntStateOf(0) }
    // What the sheet keeps besides an enlarged code and its hint: above the code, the drag handle,
    // whatever the sheet shows over the card, the kind row and the gap under it; below, the card's
    // margin.
    val reserve = SHEET_HANDLE + above + with(LocalDensity.current) { kindHeight.toDp() } + CARD_GAP + CARD_MARGIN
    Column(
        modifier = modifier
            .padding(horizontal = CARD_MARGIN)
            .padding(bottom = CARD_MARGIN)
            .fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(CARD_GAP),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().onSizeChanged { kindHeight = it.height },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(card.icon), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(card.kind),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            // Only read content can be kept; a picture of an unread code has nothing to store.
            if (card.raw.isNotEmpty() && card.format.isNotEmpty()) {
                FavoriteToggle(card.raw, card.format, Modifier.offset(x = 12.dp))
            }
        }
        drawing?.let { (bitmap, type, code) ->
            CodeImage(
                bitmap = bitmap,
                format = type,
                long = type.long && bitmap.width > bitmap.height,
                picture = code == null,
                reserve = reserve,
                onChangeFormat = if (switchable) {
                    { picking = true }
                } else {
                    null
                },
                modifier = Modifier.align(Alignment.CenterHorizontally),
            )
            // In history the original is out of sight, so the drawing can be kept or passed on.
            if (card.exportable) CodeToolbar(bitmap, onMessage = onMessage, picture = code == null)
        }
        if (card.headline.isNotEmpty()) {
            CardText(card.headline, "card-headline") { headline ->
                Text(
                    headline,
                    style = if (headline.length > 60) MaterialTheme.typography.titleMedium
                    else MaterialTheme.typography.headlineSmall,
                    maxLines = 8,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        card.body?.let { body ->
            CardText(body, "card-body") { shown ->
                Text(
                    shown,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        card.sections.forEach { CardSectionView(it) }
        // A card built again as an app becomes ready can gain or lose notes and change its actions.
        // Both are one item of the column, and each note carries the gap under it, so the gap above
        // the actions comes and goes with the notes, leaving with the last one as it fades rather
        // than before.
        if (notes.isNotEmpty() || card.actions.isNotEmpty()) {
            Column {
                CardNotes(notes, actionsBelow = card.actions.isNotEmpty())
                CardActions(card.actions, onAction, Modifier.padding(top = 4.dp))
            }
        }
    }
    if (picking) {
        FormatPickerSheet(
            text = card.raw,
            selected = shown ?: drawnAs,
            original = original,
            onPick = { type -> shown = type.takeUnless { it == original } },
            onDismiss = { picking = false },
        )
    }
}

/**
 * A card's [text], selectable, which crossfades when a card built again says it another way, as one
 * does once an app becomes ready, while the card resizes for it on the spring its notes and actions
 * move on.
 */
@Composable
private fun CardText(text: String, label: String, content: @Composable (String) -> Unit) {
    val fade = MaterialTheme.motionScheme.defaultEffectsSpec<Float>()
    val resize = MaterialTheme.motionScheme.defaultSpatialSpec<IntSize>()
    AnimatedContent(
        targetState = text,
        transitionSpec = { crossfadeResizing(fade, resize) },
        label = label,
    ) { shown ->
        SelectionContainer { content(shown) }
    }
}

@Composable
private fun CardSectionView(section: CardSection) {
    val colors = MaterialTheme.colorScheme
    when (section) {
        is CardSection.Route -> Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            section.label?.let { Text(it, style = MaterialTheme.typography.labelLarge, color = colors.primary) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text(section.from, style = MaterialTheme.typography.displaySmall)
                Icon(
                    painterResource(R.drawable.ic_flight),
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    // The glyph points up; along the route it points from the first airport to the second,
                    // which a right-to-left layout places to the left of the first.
                    modifier = Modifier.size(28.dp).rotate(if (LocalLayoutDirection.current == LayoutDirection.Rtl) -90f else 90f),
                )
                Text(section.to, style = MaterialTheme.typography.displaySmall)
            }
            if (section.caption.isNotEmpty()) {
                Text(section.caption, style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant)
            }
        }
        is CardSection.Fields -> Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            section.rows.chunked(2).forEach { line ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    line.forEach { (label, value) ->
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                            SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge) }
                        }
                    }
                    if (line.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        is CardSection.Raw -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.card_raw), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            SelectionContainer {
                Text(
                    section.text,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(MaterialTheme.shapes.medium)
                        .background(colors.surfaceContainerHighest)
                        .padding(12.dp),
                )
            }
        }
    }
}
