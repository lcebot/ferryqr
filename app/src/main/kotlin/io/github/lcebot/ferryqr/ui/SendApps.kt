@file:OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.DropdownMenuGroup
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenuPopup
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupProperties
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.content.WebPayload
import io.github.lcebot.ferryqr.dispatch.ActiveFerries
import io.github.lcebot.ferryqr.dispatch.ActiveFerry
import io.github.lcebot.ferryqr.dispatch.AppOffer
import io.github.lcebot.ferryqr.dispatch.CardAction
import io.github.lcebot.ferryqr.dispatch.Cards
import io.github.lcebot.ferryqr.dispatch.Ferries
import io.github.lcebot.ferryqr.dispatch.Ferry
import io.github.lcebot.ferryqr.dispatch.FerryEnv
import io.github.lcebot.ferryqr.dispatch.Origin
import io.github.lcebot.ferryqr.dispatch.PassiveFerry
import io.github.lcebot.ferryqr.dispatch.ReadContent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withContext

/**
 * The toolbar's fixed parts, from the floating toolbar's own tokens: its padding, one icon button,
 * the gap before the group of apps, and the gap before the FAB together with the FAB itself.
 */
private val TOOLBAR_PADDING = 16.dp
private val TOOLBAR_BUTTON = 48.dp
private val GROUP_GAP = 4.dp
private val TOOLBAR_FAB = TOOLBAR_TO_FAB_GAP + SHARE_FAB_SIZE

/** Copy, save and favorite, which always stay in the toolbar. */
private const val CODE_ACTIONS = 3

/** The apps for the text are looked up once typing has paused this long. */
private const val OFFER_DELAY_MS = 150L

/** How much of a disabled control shows, as the tokens dim disabled content. */
private const val DISABLED_ALPHA = 0.38f

/**
 * The [action] that hands content to an app, as a toolbar or a menu shows it: by the app's icon and
 * [label]. An app that cannot take the content yet, which [refusal] says why, is drawn disabled, and
 * a tap on it says why rather than running the action.
 */
internal class SendApp(val action: CardAction, val label: String, val refusal: String? = null) {
    val looksEnabled: Boolean get() = refusal == null
}

/**
 * An app with what it can do with content, its [offer], named and labelled for how the app takes
 * the content. Naming an app the system finds and telling how it takes the content ask the package
 * manager, so the offer is made off the main thread together with the app and travels with it from there.
 */
internal data class NamedFerry<out F : Ferry>(val ferry: F, val offer: AppOffer)

/** Where an app stands in the create page's toolbar. */
internal enum class AppPlacement {
    /** A button of its own in the toolbar. */
    INLINE,

    /** Behind the overflow button, in a toolbar too narrow to show it. */
    FOLDED,

    /** Not offered for the text, with its place closed. */
    ABSENT,
}

/**
 * An app's place in the create page's toolbar: [app], with its action for the text, and where it
 * stands. [rank] is its place among the apps offered for the text, best first, by which the overflow
 * menu lists them, and -1 for an app not offered.
 */
internal data class ToolbarSlot(val app: NamedFerry<Ferry>, val placement: AppPlacement, val rank: Int) {
    val ferry: Ferry get() = app.ferry

    /** Whether the app opens any text, which puts it after the apps for their own codes. */
    val general: Boolean get() = (ferry as? ActiveFerry)?.general == true
}

/**
 * The apps the create page's toolbar offers for the text in [field], placed in a toolbar [room]
 * wide. Typed text has no code for a scanner, and only installed apps are offered, so an app either
 * opens the text or needs the module. One that needs it could only open its scanner on nothing, so
 * its button looks disabled but still explains why when tapped. Each action hands over the text as
 * it is when tapped, a link as a scanned one is handed.
 */
@Composable
internal fun rememberToolbarApps(field: TextFieldState, room: Dp): List<ToolbarSlot> {
    val context = LocalContext.current
    val facts = appFacts()
    fun <F : Ferry> named(env: FerryEnv, ferry: F): NamedFerry<F>? =
        Cards.targetOffer(env, ferry, Origin.TYPED) {
            val text = field.text.toString()
            ferry.open(it, (ReadContent.transient(text, "").payload as? WebPayload)?.handoff ?: text)
        }?.let { NamedFerry(ferry, it) }
    // Every installed app FerryQR reaches its own way, each given a place of its own in the toolbar
    // so it can fade in and out there. Asking the package manager is a call into another process, so
    // it stays off the main thread, and the apps are named there too, as every app offered is,
    // together with how each takes the text.
    val candidates by produceState(emptyList<NamedFerry<ActiveFerry>>(), facts) {
        value = withContext(Dispatchers.IO) {
            val env = FerryEnv(context, facts.ready)
            ActiveFerries.all.mapNotNull { named(env, it) }
        }
    }
    // The apps for the text are the ones result cards offer for the same content, in the same order,
    // looked up once typing pauses rather than on every keystroke. An app the system opens the text
    // in is named by the package manager, so each is named here, off the main thread.
    val offered by produceState(emptyList<NamedFerry<Ferry>>(), facts) {
        snapshotFlow { field.text.toString() }.collectLatest { text ->
            delay(OFFER_DELAY_MS)
            value = withContext(Dispatchers.IO) {
                val env = FerryEnv(context, facts.ready)
                Ferries.offered(env, ReadContent.transient(text, "")).mapNotNull { named(env, it) }
            }
        }
    }
    val width by rememberUpdatedState(room)
    // Worked out again only when the apps or their room change, not for each new code.
    val slots by remember { derivedStateOf { toolbarSlots(candidates, offered, width) } }
    return slots
}

/**
 * The places in the toolbar: the apps for their own codes first, then the app the system opens the
 * text in, then the general ones. They are drawn from both [candidates] and [offered], so an app
 * offered always has one, even one installed while the page was out of sight, and an app offered
 * takes its place with the action made for the text just typed.
 */
private fun toolbarSlots(
    candidates: List<NamedFerry<ActiveFerry>>,
    offered: List<NamedFerry<Ferry>>,
    room: Dp,
): List<ToolbarSlot> {
    val inline = inlineApps(offered, room)
    fun appFor(ferry: ActiveFerry): NamedFerry<Ferry>? =
        offered.firstOrNull { it.ferry == ferry } ?: candidates.firstOrNull { it.ferry == ferry }
    val (general, own) = ActiveFerries.all.partition { it.general }
    val apps = own.mapNotNull(::appFor) + listOfNotNull(offered.firstOrNull { it.ferry is PassiveFerry }) +
        general.mapNotNull(::appFor)
    return apps.map { app ->
        val rank = offered.indexOfFirst { it.ferry == app.ferry }
        val placement = when {
            rank < 0 -> AppPlacement.ABSENT
            app.ferry in inline -> AppPlacement.INLINE
            else -> AppPlacement.FOLDED
        }
        ToolbarSlot(app, placement, rank)
    }
}

/**
 * Which of the [offered] apps get a button in a toolbar [room] wide. All of them when they fit;
 * otherwise the first, the one the text goes to best, stays in view beside the overflow button,
 * which the narrowest phone screen Android allows still holds, and the others fold away.
 */
private fun inlineApps(offered: List<NamedFerry<Ferry>>, room: Dp): Set<Ferry> {
    fun fits(groupButtons: Int) =
        TOOLBAR_PADDING + TOOLBAR_BUTTON * (CODE_ACTIONS + groupButtons) + GROUP_GAP + TOOLBAR_FAB <= room
    return when {
        fits(offered.size) -> offered.mapTo(HashSet()) { it.ferry }
        offered.isNotEmpty() && fits(2) -> setOf(offered.first().ferry)
        else -> emptySet()
    }
}

/**
 * The create page's apps in its toolbar, in one pill that sets them apart from the actions on the
 * code without a divider. Each app has a place of its own, where its button fades and resizes in
 * and out as its [AppPlacement] changes; the app the system opens the text in has one place, between
 * the apps for their own codes and the general ones, which it keeps while it fades out. Folding apps
 * away or bringing them back resizes the pill a button at a time, the same way as when an app
 * appears for the text. [enabled] is false while there is no text to hand over.
 */
@Composable
internal fun GeneratorAppGroup(slots: List<ToolbarSlot>, enabled: Boolean, onSend: (SendApp) -> Unit) {
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val resize = MaterialTheme.motionScheme.fastSpatialSpec<IntSize>()
    val motion: AnimatedContentTransitionScope<*>.() -> ContentTransform = {
        (fadeIn(fade) + expandHorizontally(resize)) togetherWith
            (fadeOut(fade) + shrinkHorizontally(resize)) using null
    }
    // While the whole group of apps fades out, it keeps showing the apps it held, each in its place,
    // so the group shrinks as one instead of its apps shrinking inside it at the same time, two
    // animations that drift apart and jerk when the group comes back.
    AnimatedContent(
        targetState = slots,
        contentKey = { shown -> shown.any { it.placement != AppPlacement.ABSENT } },
        transitionSpec = motion,
        contentAlignment = Alignment.CenterStart,
        label = "apps",
    ) { shown ->
        if (shown.any { it.placement != AppPlacement.ABSENT }) Row(verticalAlignment = Alignment.CenterVertically) {
            Spacer(Modifier.width(GROUP_GAP))
            Surface(
                shape = CircleShape,
                color = handoffContainer(),
                contentColor = LocalContentColor.current,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    for (slot in shown) {
                        if (slot.ferry !is PassiveFerry && !slot.general) key(slot.ferry.pkg) { AppPlace(slot, enabled, onSend, fade, resize) }
                    }
                    AnimatedContent(
                        targetState = shown.firstOrNull { it.ferry is PassiveFerry && it.placement == AppPlacement.INLINE }?.app,
                        contentKey = { it?.ferry?.pkg },
                        transitionSpec = motion,
                        contentAlignment = Alignment.Center,
                        label = "passive-app",
                    ) { app ->
                        if (app != null) AppButton(app.sendApp(), enabled, onSend)
                    }
                    for (slot in shown) {
                        if (slot.general) key(slot.ferry.pkg) { AppPlace(slot, enabled, onSend, fade, resize) }
                    }
                    val folded = shown.filter { it.placement == AppPlacement.FOLDED }.sortedBy { it.rank }
                    AnimatedVisibility(
                        visible = folded.isNotEmpty(),
                        enter = fadeIn(fade) + expandHorizontally(resize),
                        exit = fadeOut(fade) + shrinkHorizontally(resize),
                    ) {
                        SendMenu(folded.map { it.app.sendApp() }, enabled = enabled, onSend = onSend)
                    }
                }
            }
        }
    }
}

/** An app's own place in the toolbar, where its button fades and resizes in and out as it is placed inline. */
@Composable
private fun RowScope.AppPlace(
    slot: ToolbarSlot,
    enabled: Boolean,
    onSend: (SendApp) -> Unit,
    fade: FiniteAnimationSpec<Float>,
    resize: FiniteAnimationSpec<IntSize>,
) {
    AnimatedVisibility(
        visible = slot.placement == AppPlacement.INLINE,
        enter = fadeIn(fade) + expandHorizontally(resize),
        exit = fadeOut(fade) + shrinkHorizontally(resize),
    ) {
        AppButton(slot.app.sendApp(), enabled = enabled, onSend = onSend)
    }
}

/** The app as the toolbar and its menu show it, by its action's label, disabled while it waits for the module. */
@Composable
private fun NamedFerry<Ferry>.sendApp(): SendApp =
    SendApp(offer.action, labelOf(offer.action), (offer as? AppOffer.NeedsModule)?.note)

/** The apps behind one overflow button, for toolbars too narrow to show each of them. */
@Composable
internal fun SendMenu(apps: List<SendApp>, enabled: Boolean, onSend: (SendApp) -> Unit) {
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    Box {
        Labeled(R.string.entry_more) {
            IconButton(
                onClick = { haptics.tap(); open = true },
                enabled = enabled,
                shapes = IconButtonDefaults.shapes(),
            ) {
                Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.entry_more))
            }
        }
        // The menu leaves focus with the text field, so the keyboard stays and the page keeps still.
        AppMenu(expanded = open, onDismiss = { open = false }, apps = apps, onSend = onSend, focusable = false)
    }
}

/**
 * A menu of [apps], each by its icon and label, at the element it is placed beside, which closes as
 * one is picked and hands it to [onSend]. A [focusable] menu takes focus, so back closes it;
 * one that is not leaves focus where it is, such as with a text field whose keyboard is to stay.
 */
@Composable
internal fun AppMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    apps: List<SendApp>,
    onSend: (SendApp) -> Unit,
    focusable: Boolean,
) {
    DropdownMenuPopup(
        expanded = expanded,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = focusable),
    ) {
        DropdownMenuGroup(shapes = MenuDefaults.groupShape(0, 1)) {
            apps.forEachIndexed { index, app ->
                val dim = MaterialTheme.colorScheme.onSurface.copy(alpha = DISABLED_ALPHA)
                DropdownMenuItem(
                    onClick = {
                        onDismiss()
                        onSend(app)
                    },
                    text = { Text(app.label) },
                    shape = MenuDefaults.itemShape(index, apps.size).shape,
                    leadingIcon = {
                        ActionIcon(app.action, Modifier.size(MenuDefaults.LeadingIconSize).alpha(if (app.looksEnabled) 1f else DISABLED_ALPHA))
                    },
                    colors = if (app.looksEnabled) MenuDefaults.itemColors() else MenuDefaults.itemColors(textColor = dim),
                )
            }
        }
    }
}

/**
 * Hands the text to another app through [onSend], shown by that app's own icon, which a disabled
 * app, or one that waits for the module, dims once. A glyph drawn in the content colour is dimmed
 * by the button's colours: the disabled one, or for an app that waits for the module, whose button
 * stays enabled so a tap can say why, a content colour as dim as that. A full-colour glyph takes no colour, so it is dimmed by its alpha instead.
 */
@Composable
internal fun AppButton(app: SendApp, enabled: Boolean, onSend: (SendApp) -> Unit) {
    val content = LocalContentColor.current
    val color by animateColorAsState(
        if (app.looksEnabled) content else content.copy(alpha = DISABLED_ALPHA),
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "app-button-color",
    )
    val imageAlpha by animateFloatAsState(
        if (enabled && app.looksEnabled) 1f else DISABLED_ALPHA,
        MaterialTheme.motionScheme.fastEffectsSpec(),
        label = "app-button",
    )
    val description = app.label
    Labeled(app.label) {
        IconButton(
            onClick = { onSend(app) },
            enabled = enabled,
            shapes = IconButtonDefaults.shapes(),
            // The disabled colour takes the alpha of the tokens whatever the content colour's own,
            // so the glyph of an app that waits for the module is not dimmed again once the button
            // is disabled too.
            colors = IconButtonDefaults.iconButtonColors(contentColor = color),
            modifier = Modifier.semantics { contentDescription = description },
        ) {
            ActionIcon(app.action, Modifier.size(24.dp), fullColor = Modifier.graphicsLayer { alpha = imageAlpha })
        }
    }
}
