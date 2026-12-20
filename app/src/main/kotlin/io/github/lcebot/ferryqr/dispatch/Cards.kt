package io.github.lcebot.ferryqr.dispatch

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.content.BoardingPassPayload
import io.github.lcebot.ferryqr.content.ContactPayload
import io.github.lcebot.ferryqr.content.DppPayload
import io.github.lcebot.ferryqr.content.EsimPayload
import io.github.lcebot.ferryqr.content.EventPayload
import io.github.lcebot.ferryqr.content.FidoPayload
import io.github.lcebot.ferryqr.content.Kind
import io.github.lcebot.ferryqr.content.MINI_PROGRAM_KIND
import io.github.lcebot.ferryqr.content.MiniProgramPayload
import io.github.lcebot.ferryqr.content.OtpPayload
import io.github.lcebot.ferryqr.content.SchemePayload
import io.github.lcebot.ferryqr.content.TextPayload
import io.github.lcebot.ferryqr.content.WebPayload
import io.github.lcebot.ferryqr.content.WifiPayload
import io.github.lcebot.ferryqr.content.kindOf
import io.github.lcebot.ferryqr.content.sensitiveKind
import io.github.lcebot.ferryqr.generate.CodeDrawings

object Cards {

    /**
     * A probable WeChat mini program code that could not be read, shown as [crop]. With the module
     * in WeChat the crop goes to WeChat's scanner, which then simply opens it. Without the module, a
     * code the camera saw is scanned again in WeChat; an image FerryQR holds cannot reach WeChat's
     * camera, so the body points to the scanner's own album button instead.
     */
    fun miniProgram(env: FerryEnv, crop: Bitmap, origin: Origin): ResultCard {
        val context = env.context
        val wechat = ActiveFerries.WECHAT
        val reach = wechat.reach(env, origin)
        val body = when (reach) {
            Reach.Opens -> R.string.mini_body_module
            Reach.Scanner -> R.string.mini_body_scan
            Reach.Album, Reach.NeedsModule -> R.string.mini_body_album
            // The body says where to scan the code once WeChat is there, which the note asks for.
            Reach.NotInstalled -> if (origin == Origin.CAMERA) R.string.mini_body_scan else R.string.mini_body_album
        }
        return located(
            context,
            crop,
            CardBody(
                body = context.getString(body),
                notes = listOfNotNull(context.getString(R.string.mini_no_wechat).takeIf { reach == Reach.NotInstalled }),
                actions = listOfNotNull(targetAction(env, wechat, origin) { WeChat.openScanner(it, crop) }),
            ),
        )
    }

    /**
     * A mini program code located but not read, shown as [crop] under its headline and nothing more,
     * which asks nothing of the system. [miniProgram] adds to it, and a card that fails falls back to it.
     */
    fun plainMiniProgram(context: Context, crop: Bitmap): ResultCard = located(context, crop, CardBody())

    /** The card of a mini program code located but not read, shown as [crop], which has no content of its own. */
    private fun located(context: Context, crop: Bitmap, body: CardBody): ResultCard =
        body.copy(image = crop).toCard("", MINI_PROGRAM_KIND, context.getString(R.string.mini_headline))

    /**
     * The card for the content [source] read, led by the content's own name as [ContentNames.headline]
     * gives it, so the card calls the content what its row and tile do. [routing] holds the apps that
     * take content of a kind only they handle.
     */
    fun build(env: FerryEnv, source: CardSource.Read, routing: Routing): ResultCard {
        val content = source.content
        val names = content.names(env.context, null)
        return body(env, source, names, routing).toCard(content.payload.raw, content.kind, names.headline, content.format)
    }

    /**
     * The card for [raw] read in [format] taken as plain text, whatever it holds. It names nothing,
     * so it is what is left when making anything more of the content fails.
     */
    fun plainText(context: Context, raw: String, format: String): ResultCard {
        val payload = TextPayload(raw)
        return text(context, payload, format).toCard(raw, kindOf(payload), raw, format)
    }

    /**
     * The card this body makes of content [raw] of [kind], read in [format], led by [headline] unless
     * the body leads with a headline of its own. Every card is put together here.
     */
    private fun CardBody.toCard(raw: String, kind: Kind, headline: String, format: String = ""): ResultCard = ResultCard(
        raw = raw,
        kind = kind.label,
        icon = kind.icon,
        headline = this.headline ?: headline,
        body = body,
        notes = notes.map(::CardNote),
        actions = actions,
        image = image,
        format = format,
        sections = sections,
    )

    private fun body(env: FerryEnv, source: CardSource.Read, names: ContentNames, routing: Routing): CardBody {
        val origin = source.origin
        val content = source.content
        return when (val payload = content.payload) {
            is WebPayload -> web(env, content, payload, origin)
            is SchemePayload -> scheme(env, content, payload, names, origin)
            is FidoPayload -> passkey(env.context, payload, source.scannedAt, source.tried, routing)
            is BoardingPassPayload -> boardingPass(env.context, payload, source.scannedAt)
            is OtpPayload -> otp(env, content, payload, origin)
            is EsimPayload -> esim(env, payload, names, source.tried, routing)
            is DppPayload -> dpp(env.context, payload, source.tried)
            is WifiPayload -> wifi(env.context, payload)
            is ContactPayload -> contact(payload, names)
            is EventPayload -> event(env.context, payload, names)
            is TextPayload -> text(env.context, payload, content.format)
            is MiniProgramPayload -> miniProgramCode(env, payload, origin)
        }
    }

    /**
     * A mini program code that was read. Its content means nothing outside WeChat, so the card
     * shows the code drawn again from it. With the module, WeChat opens the mini program from what
     * was read, as after a scan of its own; without it, the user scans the code again in WeChat.
     */
    private fun miniProgramCode(env: FerryEnv, payload: MiniProgramPayload, origin: Origin): CardBody {
        val context = env.context
        val image = CodeDrawings.mini(payload.raw)
        val wechat = ActiveFerries.WECHAT
        val actions = buildList {
            if (image != null) {
                targetAction(env, wechat, origin) { WeChat.openMiniProgram(it, payload.raw, image) }?.let { add(it) }
            }
            add(copyAction(payload.raw, payload.sensitiveKind != null))
        }
        val note = if (wechat.reach(env, origin) == Reach.NotInstalled) {
            context.getString(R.string.mini_no_wechat)
        } else {
            targetNote(env, wechat, origin)
        }
        return CardBody(
            headline = context.getString(R.string.mini_read_headline),
            body = context.getString(R.string.mini_read_body),
            notes = listOfNotNull(note),
            actions = actions,
            image = image,
        )
    }

    /**
     * What [target] can do with content, which [open] hands to it, named for how the app takes it.
     * An app that opens the content does so wherever it came from. An app waiting for the module only
     * opens its scanner, which can still see a code in front of the camera, or pick an image from its
     * album if it has one; otherwise it can do nothing until the module is there. An app that is not
     * installed is offered nothing.
     */
    internal fun targetOffer(env: FerryEnv, target: Ferry, origin: Origin, open: (Activity) -> Boolean): AppOffer? {
        val context = env.context
        val reach = target.reach(env, origin)
        val label = when (reach) {
            Reach.Opens, Reach.NeedsModule -> R.string.open_in_app
            Reach.Scanner -> R.string.scan_again_in_app
            Reach.Album -> R.string.open_app_scanner
            Reach.NotInstalled -> return null
        }
        val action = CardAction(label, R.drawable.ic_open_in_new, target.pkg, target.label(context)) {
            if (open(it)) ActionResult.Handoff else ActionResult.Unavailable
        }
        return if (reach == Reach.NeedsModule) AppOffer.NeedsModule(action, moduleNote(context, target)) else AppOffer.Ready(action)
    }

    /**
     * The action that hands content to [target], as [targetOffer] makes it, for a card. An app waiting
     * for the module has none, since a card only offers what can run; where the app is the one the
     * content belongs to, the card's note says what it needs.
     */
    private fun targetAction(env: FerryEnv, target: Ferry, origin: Origin, open: (Activity) -> Boolean): CardAction? =
        (targetOffer(env, target, origin, open) as? AppOffer.Ready)?.action

    /** The actions that hand [text] to each of [ferries] that can take it, in their order. */
    internal fun ferryActions(env: FerryEnv, ferries: List<Ferry>, origin: Origin, text: String): List<CardAction> =
        ferries.mapNotNull { ferry -> targetAction(env, ferry, origin) { ferry.open(it, text) } }

    /**
     * That [owner] is needed but missing, for a code only its own app opens. The other ways in stay
     * on the card, though they can only show such a link as a page.
     */
    internal fun missingNote(env: FerryEnv, owner: ActiveFerry): String? = if (owner.exclusive && !owner.installed(env)) {
        env.context.getString(R.string.exclusive_not_installed, owner.label(env.context))
    } else {
        null
    }

    /** What the user has to do in an app waiting for the module, beyond what its action says. */
    internal fun targetNote(env: FerryEnv, target: Ferry, origin: Origin): String? {
        val context = env.context
        return when (target.reach(env, origin)) {
            Reach.Album -> context.getString(R.string.pick_from_album_in_app, target.label(context))
            Reach.NeedsModule -> moduleNote(context, target)
            Reach.Opens, Reach.Scanner, Reach.NotInstalled -> null
        }
    }

    /** That [target] needs the module before it can take the content. */
    private fun moduleNote(context: Context, target: Ferry): String =
        context.getString(R.string.needs_module_in_app, target.label(context))

    /**
     * The action that hands content to one of [apps], those that take it for one purpose, as
     * [FerryEnv.apps] finds them: straight to the only one, and through a menu at its button when
     * there are several, so content such as an activation code never goes to an app unasked. With
     * none there is no action, so the card leads with what can still be done. [result] is what
     * opening an app means for the card. Any app that declares the purpose takes part, the system's
     * own or not, since the menu leaves the choice to the user.
     */
    internal fun appsAction(
        @StringRes label: Int,
        @DrawableRes icon: Int,
        apps: List<AppCandidate>,
        result: ActionResult,
        opens: Boolean = false,
    ): CardAction? {
        if (apps.isEmpty()) return null
        fun launch(app: AppCandidate): (Activity) -> ActionResult = { activity ->
            if (Launch.start(activity, app.intent)) result else ActionResult.Unavailable
        }
        val only = apps.singleOrNull()
        // Among several, each choice runs on its own and the button only opens the menu.
        val none: (Activity) -> ActionResult = { ActionResult.Unavailable }
        // Each app in the menu shows its own icon, or where it has none, the icon any app falls back to.
        fun choice(app: AppCandidate) = CardAction(label, R.drawable.ic_open_in_new, app.pkg, app.name, opens = opens, run = launch(app))
        return CardAction(
            label,
            icon,
            opens = opens,
            choices = if (only == null) apps.map(::choice) else emptyList(),
            run = if (only != null) launch(only) else none,
        )
    }

    private fun text(context: Context, payload: TextPayload, format: String): CardBody {
        val formatNote = if (format.contains("QR")) null
        else context.getString(R.string.format_label, format.replace('_', '-'))
        return CardBody(
            body = formatNote,
            actions = listOf(
                copyAction(payload.raw, payload.sensitiveKind != null),
                CardAction(R.string.search, R.drawable.ic_search) {
                    if (Launch.search(it, payload.raw)) ActionResult.Handoff else ActionResult.Unavailable
                },
                share(payload.raw),
            ),
        )
    }

    /**
     * Copies [text]. A [sensitive] one, as is any part of content that has a sensitive kind unless
     * its caller knows better, is marked so and kept out of the clip's label, as [Launch.copy] does,
     * so clipboard previews and histories leave it out.
     */
    internal fun copyAction(
        text: String,
        sensitive: Boolean,
        @StringRes label: Int = R.string.copy,
        @DrawableRes icon: Int = R.drawable.ic_content_copy,
        labeled: Boolean = false,
    ) = CardAction(label, icon, labeled = labeled) {
        Launch.copy(it, text, sensitive)
        ActionResult.Copied
    }

    internal fun share(text: String) = CardAction(R.string.share, R.drawable.ic_share) {
        if (Launch.share(it, text)) ActionResult.Done else ActionResult.Unavailable
    }
}
