package io.github.lcebot.ferryqr.scan

import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import kotlin.math.hypot
import kotlin.math.roundToInt

/** Between two deep reads of the codes waiting to be read. */
internal const val DEEP_INTERVAL_MS = 150L

/**
 * Once a code was read, the result waits at most this long for the other codes in view, so a frame
 * with several codes is reported whole instead of by its quickest one.
 */
private const val COLLECT_MS = 500L

/** A waiting code not seen again for this long has left the view. */
private const val CANDIDATE_KEEP_MS = 900L

/** Codes decoded per deep pass, so a page full of codes cannot stall a frame. */
internal const val DEEP_PER_PASS = 3

/**
 * A located mini program code that cannot be read is offered to WeChat once two looks in a row
 * agree; a code that was read is reported at once.
 */
private const val MINI_CONFIRMATIONS = 2

/** Looks further apart than this do not count as agreeing. */
private const val MINI_KEEP_MS = 1500L

/** A code the user moved on from is ignored until it has been out of view this long while frames were read. */
internal const val MUTE_KEEP_MS = 1500L

/**
 * Frames further apart than this belong to separate stretches of reading, as when the camera stalled
 * between them. It is longer than the slowest frame takes to read, so reading never splits a stretch.
 */
internal const val READING_GAP_MS = 1000L

/** No stretch of reading is open. */
private const val NO_STRETCH = -1L

/** What a code waiting to be read was located as: a QR code, or a WeChat mini program code. */
internal enum class CandidateKind { QR, MINI }

/**
 * A code located in view but not read yet, followed across frames by where it is. [firstSeenAt]
 * is when it was located, and [seenAt] when it was last seen.
 */
internal class Candidate(var region: Rect, val kind: CandidateKind, val firstSeenAt: Long) {
    var seenAt = firstSeenAt
    var mini: MiniCode? = null
    var wechatAt = 0L

    /** The mini program code was found again as [code] in a [width] by [height] frame at [now]. */
    fun relocate(code: MiniCode, width: Int, height: Int, now: Long) {
        mini = code
        region = code.bounds(width, height)
        seenAt = now
    }
}

/** The codes located but not read yet, and the pace of the deep reads that try them. */
internal class Candidates {
    private val list = ArrayList<Candidate>()
    private var lastDeepAt = 0L

    /**
     * Set from the first deep read of the codes in view until none waits any longer, so a
     * sighting tells that they are being looked at closer throughout, not only during each read.
     */
    var readingDeep = false
        private set

    val isEmpty: Boolean get() = list.isEmpty()

    /** Adds a candidate, or updates the one already at that place; returns it. */
    fun add(region: Rect, kind: CandidateKind, now: Long): Candidate? {
        if (region.isEmpty) return null
        val same = list.firstOrNull { it.kind == kind && it.region.overlapsMostly(region) }
        if (same != null) {
            same.region = Rect(region)
            same.seenAt = now
            return same
        }
        // The first code to wait after none did has not been looked at closer yet.
        if (list.isEmpty()) readingDeep = false
        return Candidate(Rect(region), kind, now).also { list += it }
    }

    /** Drops the candidates at [places], where codes were read: each is that code. */
    fun dropAt(places: List<RectF>) {
        if (places.isEmpty()) return
        list.removeAll { c -> places.any { b -> c.region.contains(b.centerX().toInt(), b.centerY().toInt()) } }
    }

    fun expire(now: Long) {
        list.removeAll { now - it.seenAt > CANDIDATE_KEEP_MS }
    }

    /**
     * The camera zoomed by [factor] about the centre of a [width] by [height] frame at [now]:
     * every code waiting is where the zoom puts it, and counts as seen there, since only the
     * looks that wait for the zoom would find a mini program code again.
     */
    fun zoomed(factor: Float, width: Int, height: Int, now: Long) {
        val cx = width / 2f
        val cy = height / 2f
        for (candidate in list) {
            val mini = candidate.mini
            if (mini != null) {
                candidate.relocate(mini.zoomed(factor, cx, cy), width, height, now)
            } else {
                candidate.region = candidate.region.zoomed(factor, cx, cy, width, height)
                candidate.seenAt = now
            }
        }
        // A code the zoom pushes out of view is gone from it.
        list.removeAll { it.region.isEmpty }
    }

    fun regions(): List<Rect> = list.map { it.region }

    /**
     * Where the camera focuses: of the codes seen in the latest look, the one waiting longest,
     * so the focus neither jumps from code to code nor goes to one that has left the view.
     */
    fun focusTarget(): Rect {
        val latest = list.maxOf { it.seenAt }
        return list.filter { it.seenAt == latest }.minBy { it.firstSeenAt }.region
    }

    fun deepDue(now: Long): Boolean = now - lastDeepAt >= DEEP_INTERVAL_MS

    fun deepDone() {
        readingDeep = true
        lastDeepAt = SystemClock.elapsedRealtime()
    }

    fun minis(): List<Candidate> = list.filter { it.kind == CandidateKind.MINI }

    /**
     * The QR codes the next deep pass tries, at most [DEEP_PER_PASS], those seen least recently
     * first. A code the surveys have stopped finding is the nearest to being dropped, so it gets
     * its tries before it goes, and the passes do not keep to the codes found most often.
     */
    fun forDeepRead(): List<Candidate> = list.filter { it.kind == CandidateKind.QR }.sortedBy { it.seenAt }.take(DEEP_PER_PASS)

    /** The mini program codes seen in the look at [now]. */
    fun minisSeenAt(now: Long): List<MiniCode> = list.filter { it.kind == CandidateKind.MINI && it.seenAt == now }.mapNotNull { it.mini }

    /** Every mini program code located and still unread. */
    fun located(): List<MiniCode> = list.mapNotNull { it.mini }

    fun reset() {
        list.clear()
        lastDeepAt = 0L
        readingDeep = false
    }
}

/**
 * The codes read so far, keyed by content, which go out together once no candidate waits any
 * longer or [COLLECT_MS] has passed since the first of them.
 */
internal class Collecting {
    private val reads = LinkedHashMap<String, Detection>()
    private var since = 0L

    /** Whether this collection already had its look for codes zxing-cpp cannot see. */
    private var looked = false

    /** Codes already sent to the screen in a sighting during this collection. */
    private val announced = HashSet<String>()

    val isEmpty: Boolean get() = reads.isEmpty()

    fun add(read: Detection) {
        reads.putIfAbsent(read.text, read)
    }

    /** Puts [read] in place of an earlier read of its code, so its corners are where it is now. */
    fun update(read: Detection) {
        reads.remove(read.text)
        reads[read.text] = read
    }

    /** Opens the collection window at [now] once the first code is in. */
    fun begin(now: Long) {
        if (reads.isNotEmpty() && since == 0L) since = now
    }

    /** Whether the collection is due its one look for codes zxing-cpp cannot see, which this uses up. */
    fun takeLook(): Boolean {
        if (reads.isEmpty() || looked) return false
        looked = true
        return true
    }

    /** A collection that the look itself started at [now] has had its look. */
    fun startedByLook(now: Long) {
        looked = true
        since = now
    }

    fun windowPassed(now: Long): Boolean = now - since >= COLLECT_MS

    /** Where each code was read. */
    fun places(): List<RectF> = reads.values.map { it.bounds }

    /** The codes sent to the screen so far. */
    fun shown(): Set<String> = announced.toSet()

    /** The codes for a sighting, which counts them as sent to the screen. */
    fun announce(): List<Detection> {
        announced.addAll(reads.keys)
        return reads.values.toList()
    }

    fun found(): List<Found> = reads.values.map(Found::Read)

    fun reset() {
        reads.clear()
        announced.clear()
        since = 0L
        looked = false
    }
}

/**
 * The codes the user moved on from, and an unread mini program code if one was, until they leave
 * the view. How long they have been out of it is summed over stretches of frames read: a stretch
 * opens on the first frame read after none were, and closes when reading stops or frames stop
 * arriving, so time the scanner spends stopped never counts.
 */
internal class Mutes {
    /** The outcome muted last, which a generation that carries it again leaves as it is. */
    private var applied: CameraOutcome? = null

    private var texts: Set<String> = emptySet()

    /** How long nothing muted was seen in the stretches closed since it was seen last. */
    private var absent = 0L

    /** When the open stretch began, or since when within it nothing muted was seen; [NO_STRETCH] with none open. */
    private var since = NO_STRETCH

    /** When the last frame was read. */
    private var lastReadAt = 0L

    /** Whether an unread mini program code is muted. */
    var miniCode = false
        private set

    /** Where each muted code was read last, so the regions there are not read again. */
    private val readAt = HashMap<String, RectF>()

    /**
     * Mutes [outcome] in place of what was muted, as just seen, unless it was muted already, in
     * which case the time it has been out of view so far still counts.
     */
    fun mute(outcome: CameraOutcome) {
        if (outcome === applied) return
        applied = outcome
        texts = outcome.texts
        miniCode = outcome.miniCode
        absent = 0L
        readAt.clear()
    }

    /** A frame is read at [now], which opens a stretch unless one is open and the last frame was close by. */
    fun reading(now: Long) {
        if (since != NO_STRETCH && now - lastReadAt > READING_GAP_MS) pause()
        if (since == NO_STRETCH) since = now
        lastReadAt = now
    }

    /** Reading stops, which closes the open stretch at the last frame read. */
    fun pause() {
        if (since == NO_STRETCH) return
        absent += lastReadAt - since
        since = NO_STRETCH
    }

    /** Whether [read] is muted, in which case it counts as seen at [now]. */
    fun holds(read: Detection, now: Long): Boolean {
        if (read.text !in texts) return false
        seen(now)
        readAt[read.text] = read.bounds
        return true
    }

    /** The muted mini program code was located again at [now]. */
    fun miniCodeSeen(now: Long) = seen(now)

    private fun seen(now: Long) {
        absent = 0L
        since = now
    }

    /** Lets everything go once nothing muted has been seen for [MUTE_KEEP_MS] of reading, up to [now]. */
    fun expire(now: Long) {
        if (texts.isEmpty() && !miniCode) return
        val open = if (since == NO_STRETCH) 0L else now - since
        if (absent + open > MUTE_KEEP_MS) reset()
    }

    fun places(): List<RectF> = readAt.values.toList()

    fun reset() {
        texts = emptySet()
        miniCode = false
        readAt.clear()
    }
}

/**
 * Confirms a mini program code located but not read: it is offered to WeChat once
 * [MINI_CONFIRMATIONS] looks in a row agree on it, each within [MINI_KEEP_MS] of the one before.
 */
internal class MiniConfirmer {
    private var seen: MiniCode? = null
    private var seenAt = 0L
    private var hits = 0

    /** Whether a code was seen and waits for the looks that confirm it, which should not wait. */
    val confirming: Boolean get() = hits in 1 until MINI_CONFIRMATIONS

    /** Counts the look at [now] that found [code], and returns whether enough looks agree on it. */
    fun offer(code: MiniCode, now: Long): Boolean {
        val previous = seen
        val same = previous != null && now - seenAt <= MINI_KEEP_MS &&
            hypot(code.center.x - previous.center.x, code.center.y - previous.center.y) < previous.radius
        if (same && seenAt == now) return false
        hits = if (same) hits + 1 else 1
        seen = code
        seenAt = now
        return hits >= MINI_CONFIRMATIONS
    }

    /** Forgets a code not seen again for [MINI_KEEP_MS]. */
    fun expire(now: Long) {
        if (seen != null && now - seenAt > MINI_KEEP_MS) reset()
    }

    /** The camera zoomed by [factor] about ([cx], [cy]), so the code seen last is where the zoom puts it. */
    fun zoomed(factor: Float, cx: Float, cy: Float) {
        seen = seen?.zoomed(factor, cx, cy)
    }

    fun reset() {
        seen = null
        hits = 0
    }
}

/** This box as it shows once the camera zooms by [factor] about ([cx], [cy]), clipped to a [width] by [height] frame. */
private fun Rect.zoomed(factor: Float, cx: Float, cy: Float, width: Int, height: Int): Rect {
    val r = Rect(
        left.toFloat().zoomedAbout(cx, factor).roundToInt(),
        top.toFloat().zoomedAbout(cy, factor).roundToInt(),
        right.toFloat().zoomedAbout(cx, factor).roundToInt(),
        bottom.toFloat().zoomedAbout(cy, factor).roundToInt(),
    )
    if (!r.intersect(0, 0, width, height)) r.setEmpty()
    return r
}

/** Two boxes for one code: their overlap covers most of the smaller one. */
private fun Rect.overlapsMostly(other: Rect): Boolean {
    val inter = Rect(this)
    if (!inter.intersect(other)) return false
    val smaller = minOf(width().toLong() * height(), other.width().toLong() * other.height())
    return smaller > 0 && inter.width().toLong() * inter.height() * 2 > smaller
}
