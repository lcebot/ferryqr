package io.github.lcebot.ferryqr.dispatch

import android.content.Context
import android.graphics.Bitmap
import io.github.lcebot.ferryqr.generate.CodeDrawings
import io.github.lcebot.ferryqr.history.HistoryDays
import kotlin.coroutines.cancellation.CancellationException

/** What a result card is built for, the same on every screen that shows one. */
sealed interface CardSource {
    /**
     * [content] that was read, from [origin]; [scannedAt] dates what the content itself leaves
     * undated, the time of the scan or of the history entry, which the caller gives so that two
     * sources for the same scan are equal. [tried] content was handed to [Dispatcher.autoLaunch] by
     * the scanner before its card showed, and no app took it, which the card says for content only
     * apps take; content shown again, as from history or an image shared to FerryQR, was never tried.
     * [seenBefore] is when history last held the content before a new scan, which the card notes
     * among its own notes, so the card opens with it and a card built again for another language
     * names it again.
     */
    data class Read(
        val content: ReadContent,
        val origin: Origin,
        val scannedAt: Long,
        val tried: Boolean = false,
        val seenBefore: Long? = null,
    ) : CardSource

    /** A mini program code located but not read, shown as [crop], from [origin]. */
    data class LocatedMini(val crop: Bitmap, val origin: Origin) : CardSource
}

/**
 * Builds the result card for a [CardSource]. It asks the package manager which apps there are and
 * may draw the code again, so it runs off the main thread. What the card offers depends on the
 * readiness its [FerryEnv] holds, the packages of the apps that take content through the module, so
 * a card on screen is built again whenever that changes.
 */
object CardFactory {
    /**
     * The card for [source], with the content it read routed as [Dispatcher.plan] routes it. Scanned
     * content is untrusted, and a card that fails on it, however malformed, falls back to what is left
     * when nothing is made of the content: the text it holds, or the picture of a code that was not read.
     */
    fun build(env: FerryEnv, source: CardSource): ResultCard = safely(env.context, source) {
        when (source) {
            is CardSource.LocatedMini -> Cards.miniProgram(env, source.crop, source.origin)
            is CardSource.Read -> read(env, source, Dispatcher.plan(env, source.content, source.origin))
        }
    }

    /** The card for [source], whose content [routing] has routed already, from the same [env]. */
    fun build(env: FerryEnv, source: CardSource.Read, routing: Routing): ResultCard =
        safely(env.context, source) { read(env, source, routing) }

    private inline fun safely(context: Context, source: CardSource, card: () -> ResultCard): ResultCard {
        val built = try {
            card()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            plain(context, source)
        }
        val seen = (source as? CardSource.Read)?.seenBefore ?: return built
        // A fact about the content rather than a warning, so it follows the warnings.
        return built.copy(notes = built.notes + CardNote(HistoryDays.scannedBefore(context, seen), warning = false))
    }

    private fun read(env: FerryEnv, source: CardSource.Read, routing: Routing): ResultCard {
        val content = source.content
        val card = Cards.build(env, source, routing)
        return if (source.origin != Origin.HISTORY) {
            card
        } else {
            // The original code is out of sight, so an entry is shown with its code drawn again,
            // to be scanned by another phone or kept as an image.
            val drawing = if (card.image == null) CodeDrawings.redraw(content.text, content.format) else null
            val image = card.image ?: drawing?.base
            card.copy(image = image, drawing = drawing, exportable = image != null)
        }
    }

    private fun plain(context: Context, source: CardSource): ResultCard = when (source) {
        is CardSource.LocatedMini -> Cards.plainMiniProgram(context, source.crop)
        is CardSource.Read -> Cards.plainText(context, source.content.text, source.content.format)
    }
}
