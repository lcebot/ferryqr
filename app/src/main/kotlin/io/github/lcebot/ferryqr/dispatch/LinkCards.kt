package io.github.lcebot.ferryqr.dispatch

import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.content.SchemePayload
import io.github.lcebot.ferryqr.content.WebPayload
import io.github.lcebot.ferryqr.content.sensitiveKind

/**
 * An app link, offered to its apps as [Ferries.rank] orders them: the app it belongs to when
 * FerryQR has its own way in, and the app that registers the scheme. The general apps are not
 * offered, since they open web links rather than other apps' schemes. A link named for whom or what
 * it is about shows the link itself below that name. A link that several apps register, none of
 * them the default, goes to the system to ask between them when no ranked app opens it. An
 * `intent:` URI whose app is missing is offered its fallback page in the browser, as a browser
 * would open it.
 */
internal fun Cards.scheme(env: FerryEnv, content: ReadContent, payload: SchemePayload, names: ContentNames, origin: Origin): CardBody {
    val context = env.context
    val owner = ActiveFerries.claimant(content)
    val ranked = env.rank(content)
    val intent = Intents.scheme(payload.uri, payload.scheme)
    val opens = intent?.let { env.resolved(it).matches.isNotEmpty() } == true
    val notes = listOfNotNull(
        context.getString(R.string.scheme_unhandled).takeUnless { opens },
        owner?.takeIf { it in ranked }?.let { targetNote(env, it, origin) },
        owner?.let { missingNote(env, it) },
    )
    // Several apps registering the link with none the default leaves the choice to the user, so the
    // link goes to the system, which asks. Such a link has apps to open it, which rules out the
    // fallback page, so a card offers at most one of the two.
    val system = when {
        intent == null -> null
        env.handling(intent) == Handling.Asks && ranked.none { it.reach(env, origin) == Reach.Opens } -> R.string.open_link
        !opens && Intents.fallback(intent) != null -> R.string.open
        else -> null
    }?.let { label ->
        CardAction(label, R.drawable.ic_open_in_new, opens = true) {
            if (Launch.scheme(it, payload.uri, payload.scheme)) ActionResult.Handoff else ActionResult.Unavailable
        }
    }
    val actions = ferryActions(env, ranked, origin, payload.raw) + listOfNotNull(system) +
        copyAction(payload.raw, payload.sensitiveKind != null) + share(payload.raw)
    return CardBody(body = payload.raw.takeIf { names.carried.name != null }, notes = notes, actions = actions)
}

/**
 * A web link. The apps it goes to before any browser lead, as [Ferries.rank] orders them,
 * followed by the browser and then the general apps that open any link.
 */
internal fun Cards.web(env: FerryEnv, content: ReadContent, payload: WebPayload, origin: Origin): CardBody {
    val context = env.context
    val link = payload.link
    // A link printed without its scheme belongs to its app by its URL, and is handed over as printed.
    val owner = ActiveFerries.claimant(content)
    val ranked = env.rank(content)
    val notes = buildList {
        if (link.scheme == "http") add(context.getString(R.string.warn_http))
        if (link.host.split('.').any { it.startsWith("xn--") } || link.host.any { it.code > 127 }) add(context.getString(R.string.warn_idn))
        if (link.ip) add(context.getString(R.string.warn_ip))
        // Only a code that belongs to an app needs that app; for other links it is one more
        // option. Nor does it once the system opens the link in that app directly instead.
        owner?.takeIf { it in ranked }?.let { targetNote(env, it, origin) }?.let { add(it) }
        owner?.let { missingNote(env, it) }?.let { add(it) }
    }
    val general = Ferries.general(payload, ranked)
    // Named while the card is built, off the main thread, so a tap asks the package manager nothing.
    val page = Intents.browser(payload.url, env.browser)
    val browser = CardAction(R.string.open, R.drawable.ic_open_in_new, opens = true) {
        if (Launch.start(it, page)) ActionResult.Handoff else ActionResult.Unavailable
    }
    val actions = ferryActions(env, ranked, origin, payload.raw) + browser +
        ferryActions(env, general, origin, payload.raw) + copyAction(payload.raw, payload.sensitiveKind != null) + share(payload.raw)
    return CardBody(body = payload.url, notes = notes, actions = actions)
}
