package io.github.lcebot.ferryqr.dispatch

import android.app.Activity
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import io.github.lcebot.ferryqr.generate.CodeDrawing

/** Where content came from, which decides whether an app's own camera can still see its code. */
enum class Origin {
    /** The live camera; the code is still in front of it. */
    CAMERA,

    /** An image on the phone; another app's scanner can only reach it through its album. */
    IMAGE,

    /** A history entry; no code is left to scan. */
    HISTORY,

    /** Text typed on the create page; there is no code to scan. */
    TYPED,
}

enum class ActionResult {
    /** Another app took over; the scanner can close. */
    Handoff,

    /** Content went to the clipboard. */
    Copied,

    /** A system screen opened on top; the card stays for when the user comes back. */
    Done,

    /** Nothing could handle the action. */
    Unavailable,
}

/**
 * Something done with content, as a result card and the create page offer it. [app] is the package
 * the action hands off to; its own icon then replaces [icon]. [appName] is the app's name formatted
 * into [label], for the labels that name the app. [opens] marks an action that opens the content
 * elsewhere, as every app action does and the browser too, rather than acting on it. [labeled] keeps
 * the label on a card's button rather than showing only a round icon: every action that opens the
 * content keeps it, and so do actions that would look alike as icons. [choices] are the apps the
 * action may go to when several take it and none is the default, each an action of its own that
 * hands the content to that app; its button then offers them in a menu, and [run] is not used.
 */
data class CardAction(
    @param:StringRes val label: Int,
    @param:DrawableRes val icon: Int,
    val app: String? = null,
    val appName: String? = null,
    val opens: Boolean = app != null,
    val labeled: Boolean = opens,
    val choices: List<CardAction> = emptyList(),
    val run: (Activity) -> ActionResult,
)

/**
 * What an app can do with content: take it through [action], or wait for the module. A card offers
 * only the apps that are [Ready], and says in a note what one waiting needs; the create page shows
 * one waiting as disabled, and says why when it is tapped.
 */
internal sealed interface AppOffer {
    /** The action that hands the content to the app, named for how the app takes it. */
    val action: CardAction

    class Ready(override val action: CardAction) : AppOffer

    /**
     * The app waits for the module, which [note] asks for. Its [action] only names the app, for a
     * page that shows the app all the same, and is never run, since the app can do nothing with the
     * content until then.
     */
    class NeedsModule(override val action: CardAction, val note: String) : AppOffer
}

/**
 * What the result sheet shows. The first action is the primary one. [image] is the code itself: a
 * picture of one that could not be read, or one drawn again from its content to be scanned from the
 * screen, the base of [drawing] then. [exportable] lets that drawing be shared, copied or saved, for
 * history, where the original is out of sight. [format] is empty for a code that was not read, which
 * leaves nothing to keep in history. [sections] lay out content with a structure of its own, under
 * an empty [headline].
 */
data class ResultCard(
    val raw: String,
    @param:StringRes val kind: Int,
    @param:DrawableRes val icon: Int,
    val headline: String,
    val body: String?,
    val notes: List<CardNote>,
    val actions: List<CardAction>,
    val image: Bitmap? = null,
    /** What [image] was drawn from when it is a code drawn from content, whose base is [image] itself. */
    val drawing: CodeDrawing? = null,
    val format: String = "",
    val exportable: Boolean = false,
    val sections: List<CardSection> = emptyList(),
)

/**
 * A note on a card: a [warning] about what its actions do, or a plain fact about its content, as
 * that its code was scanned before.
 */
data class CardNote(val text: String, val warning: Boolean = true)

/**
 * What a card builder makes of content of its kind, which is all a card holds besides what the
 * content itself gives every card: its text, its kind and the format it was read in. A null
 * [headline] leads the card with the content's own name.
 */
internal data class CardBody(
    val headline: String? = null,
    val body: String? = null,
    val notes: List<String> = emptyList(),
    val actions: List<CardAction> = emptyList(),
    val sections: List<CardSection> = emptyList(),
    val image: Bitmap? = null,
)

/** Parts of a card for content with a structure of its own, such as a boarding pass. */
sealed interface CardSection {
    /** A trip from one place to another, with [label] above it when there are several. */
    data class Route(val label: String?, val from: String, val to: String, val caption: String) : CardSection

    /** Named values, each a label with its value. */
    data class Fields(val rows: List<Pair<String, String>>) : CardSection

    /** The content exactly as the code holds it. */
    data class Raw(val text: String) : CardSection
}
