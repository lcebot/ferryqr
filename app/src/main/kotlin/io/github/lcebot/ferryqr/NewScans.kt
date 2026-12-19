package io.github.lcebot.ferryqr

import android.app.Application
import android.content.Context
import android.widget.Toast
import io.github.lcebot.ferryqr.content.TextPayload
import io.github.lcebot.ferryqr.dispatch.CardSource
import io.github.lcebot.ferryqr.dispatch.Launch
import io.github.lcebot.ferryqr.dispatch.Routing
import io.github.lcebot.ferryqr.history.DayName
import io.github.lcebot.ferryqr.history.HistoryDays

/**
 * What a new scan brings beside its card or its app, the same from the camera, from an image picked
 * in the scanner and from an image shared to FerryQR. A code shown again, as from history or as
 * another code of the same image, is no new scan and brings none of it.
 */
internal object NewScans {

    /**
     * Copies the text [source] read where the settings ask for it, as the card's own copy action
     * copies it. Only text that no app opens and no ferry takes, by the routing [plan] gives, is
     * copied: such text never goes straight on to an app, so a copy never comes along with a code
     * handed over. [plan] is asked only for such text. Android 13 and later confirm the copy
     * themselves; below that, [cards] tells the card's sheet, which says so as it does for a copy
     * made from the card.
     */
    suspend fun copy(app: Application, source: CardSource.Read, cards: CardHolder, plan: suspend () -> Routing) {
        val content = source.content
        val payload = content.payload
        if (payload !is TextPayload || !AppSettings.of(app).autoCopy.value) return
        if (plan().ranked.isNotEmpty()) return
        Launch.copy(app, payload.raw, sensitive = content.sensitiveKind != null)
        if (!Launch.systemConfirmsCopy) cards.tell(app.getString(R.string.copied), source)
    }

    /**
     * Notes on the card for [source] that its code was scanned before, at [time], the time history
     * gave as it recorded this scan, or nothing when it was not. It is a fact about the content
     * rather than news of something done, so it stays on the card among its notes instead of passing
     * in a message.
     */
    fun noteSeenBefore(app: Application, cards: CardHolder, source: CardSource.Read, time: Long?) {
        if (time != null) cards.noteSeenBefore(seenBefore(app, time), source)
    }

    /**
     * Tells that the code was scanned before, at [time], as [noteSeenBefore] notes it, for a scan
     * that went straight on to another app and has no card. The toast goes through the application, since that app covers
     * or closes the screen the scan was made on.
     */
    fun toastSeenBefore(app: Application, time: Long?) {
        if (time != null) Toast.makeText(app, seenBefore(app, time), Toast.LENGTH_SHORT).show()
    }

    /**
     * That a code was scanned before, at [time], named by its day as history's day headers name it,
     * at the time of day in the phone's own 12 or 24 hour format.
     */
    private fun seenBefore(context: Context, time: Long): String {
        val clock = HistoryDays.time(context, time)
        return when (HistoryDays.name(HistoryDays.of(time))) {
            DayName.TODAY -> context.getString(R.string.scanned_before_today, clock)
            DayName.YESTERDAY -> context.getString(R.string.scanned_before_yesterday, clock)
            DayName.DATE -> context.getString(R.string.scanned_before_on, HistoryDays.date(context, time), clock)
        }
    }
}
