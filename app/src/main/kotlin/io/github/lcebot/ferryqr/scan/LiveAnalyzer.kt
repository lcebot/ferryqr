package io.github.lcebot.ferryqr.scan

import android.graphics.Bitmap
import android.graphics.Rect
import android.graphics.RectF
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * While nothing is in view, the detector looks for codes zxing-cpp cannot see at this interval. It
 * is a rate limit, not the time a look takes.
 */
private const val SURVEY_INTERVAL_MS = 400L

/** Between two deep reads of the codes waiting to be read. */
private const val DEEP_INTERVAL_MS = 150L

/** The WeChat decoder costs far more than a deep zxing-cpp read, so one region gets it this rarely. */
private const val WECHAT_INTERVAL_MS = 400L

/**
 * Once a code was read, the result waits at most this long for the other codes in view, so a frame
 * with several codes is reported whole instead of by its quickest one.
 */
private const val COLLECT_MS = 500L

/** A waiting code not seen again for this long has left the view. */
private const val CANDIDATE_KEEP_MS = 900L

/** Codes decoded per deep pass, so a page full of codes cannot stall a frame. */
private const val DEEP_PER_PASS = 3

/**
 * A located mini program code that cannot be read is offered to WeChat once two looks in a row
 * agree; a code that was read is reported at once.
 */
private const val MINI_CONFIRMATIONS = 2

/** Looks further apart than this do not count as agreeing. */
private const val MINI_KEEP_MS = 1500L

/** A code the user moved on from is ignored until it has been out of view this long while frames were read. */
private const val MUTE_KEEP_MS = 1500L

/**
 * Frames further apart than this belong to separate stretches of reading, as when the camera stalled
 * between them. It is longer than the slowest frame takes to read, so reading never splits a stretch.
 */
private const val READING_GAP_MS = 1000L

/** No stretch of reading is open. */
private const val NO_STRETCH = -1L

/**
 * What [LiveAnalyzer] reports from the analysis thread, for the scanner to take up on the main
 * thread. Each report carries the [generation] it was read in, so the scanner drops one it has moved
 * on from by comparing numbers.
 */
sealed interface LiveReport {
    val generation: Long

    /** Lets go of what the report holds, once the scanner has moved on from it. */
    fun release() {}

    class Sighted(override val generation: Long, val sighting: Sighting?) : LiveReport

    /**
     * The one code in view, read in a [frameWidth] by [frameHeight] frame, which [wasShown] tells
     * had its marker on screen before. It goes on without the frame, which nothing shows.
     */
    class Single(
        override val generation: Long,
        val detection: Detection,
        val frameWidth: Int,
        val frameHeight: Int,
        val wasShown: Boolean,
    ) : LiveReport

    /**
     * Several codes in view, to pick from on [frame], of which [alreadyShown] had their markers on
     * screen before.
     */
    class Several(
        override val generation: Long,
        val frame: Bitmap,
        val codes: List<Found>,
        val alreadyShown: Set<String>,
    ) : LiveReport {
        override fun release() = frame.recycle()
    }

    /** A mini program code located but not read, as [crop], for handing to WeChat. */
    class LocatedMini(override val generation: Long, val crop: Bitmap) : LiveReport {
        override fun release() = crop.recycle()
    }
}

/**
 * What the camera offered in one result: the codes read as [texts], and with [miniCode] an unread
 * mini program code. The scanner mutes it once the user moves on from the result. Each outcome is
 * its own, and the analyzer mutes it the first time it meets it.
 */
class CameraOutcome(val texts: Set<String>, val miniCode: Boolean)

/**
 * Reads every code in view, as a set. Each frame, zxing-cpp reads what it can and points out QR
 * codes it located but could not read. The WeChat detector, run every [SURVEY_INTERVAL_MS] while
 * nothing is in view and once more before a result is reported, finds what zxing-cpp cannot see:
 * mini program codes, and QR codes zxing-cpp missed. Everything located but not read is a
 * candidate: the camera focuses and meters on it, zooms toward it while it is small, and deep
 * reads try it every [DEEP_INTERVAL_MS]: a QR code gets zxing-cpp on its region at full
 * resolution, then the WeChat decoder, and a mini program code is checked again where it was
 * located. A result goes out when every candidate has been read or the collection window has
 * passed; mini program codes still unread then go along as located entries.
 *
 * Until [WeChatEngine.isReady], which the scanner's warm-up brings about off this thread, frames are
 * read with zxing-cpp alone, so a code in view as the scanner opens is not held up by the loading.
 *
 * Codes the user moved on from are muted: they are dropped as soon as they are read, before anything
 * costly runs on them, until they have left the view. Only time spent reading frames counts toward
 * that, so a code that stays in view while the scanner is stopped is still muted when it reads again.
 *
 * Whether it reads at all is the scanner's [command], read once per frame. Each stretch of reading
 * is a generation of its own, which starts from nothing, so nothing gathered before the scanner
 * stopped reading is ever reported after. Once a generation has reported a result, it reports
 * nothing more, so the frames that arrive before the scanner takes the result up cannot report it a
 * second time.
 *
 * Every frame, read or not, also goes to [bars], which samples the picture under the system bars.
 *
 * Runs on a single analysis thread, and reports through [report] there; only [command] is set from
 * elsewhere.
 */
class LiveAnalyzer(
    private val zxing: ZxingEngine,
    private val wechat: WeChatEngine,
    private val autoZoom: AutoZoom,
    private val focus: FocusController,
    private val bars: BarSampler,
    private val report: (LiveReport) -> Unit,
) : ImageAnalysis.Analyzer {

    /** What the scanner asks of the analyzer. */
    sealed interface Command {
        /** Frames are let go unread, since the scanner would not take what they show. */
        data object Hold : Command

        /** Frames are read for [generation], with [mutes] muted from the first frame the analyzer meets it on. */
        class Read(val generation: Long, val mutes: CameraOutcome) : Command

        /** Frames are read for [generation], with nothing muted. */
        class Reset(val generation: Long) : Command
    }

    private enum class Kind { QR, MINI }

    /**
     * A code located in view but not read yet, followed across frames by where it is. [firstSeenAt]
     * is when it was located, and [seenAt] when it was last seen.
     */
    private class Candidate(var region: Rect, val kind: Kind, val firstSeenAt: Long) {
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
    private class Candidates {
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
        fun add(region: Rect, kind: Kind, now: Long): Candidate? {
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

        fun minis(): List<Candidate> = list.filter { it.kind == Kind.MINI }

        /**
         * The QR codes the next deep pass tries, at most [DEEP_PER_PASS], those seen least recently
         * first. A code the surveys have stopped finding is the nearest to being dropped, so it gets
         * its tries before it goes, and the passes do not keep to the codes found most often.
         */
        fun forDeepRead(): List<Candidate> = list.filter { it.kind == Kind.QR }.sortedBy { it.seenAt }.take(DEEP_PER_PASS)

        /** The mini program codes seen in the look at [now]. */
        fun minisSeenAt(now: Long): List<MiniCode> = list.filter { it.kind == Kind.MINI && it.seenAt == now }.mapNotNull { it.mini }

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
    private class Collecting {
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
    private class Mutes {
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
    private class MiniConfirmer {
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

    /** Set by the scanner whenever it moves, and read once per frame. */
    @Volatile
    var command: Command = Command.Hold

    /** The generation the frames are read for, which only the analysis thread follows. */
    private var generation = -1L

    /** Set as the generation's result goes out, after which it reads no more frames. */
    private var reported = false

    private val collection = Collecting()
    private val candidates = Candidates()
    private val mutes = Mutes()
    private val confirmer = MiniConfirmer()

    /** The grey frame of each [UprightFrame], turned in the same place every frame. */
    private val uprightBuffer = UprightBuffer()

    /** Where the mini program check and reader work on every frame. */
    private val scratch = CheckScratch()

    private var lastSurveyAt = 0L

    /** Idle looks alternate between the quick and the wide one; the wide one finds smaller codes. */
    private var surveys = 0

    /** Whether the sighting sent last showed a code; with nothing in view, only the first frame says so. */
    private var sighted = false

    /** Lets go of the native memory the frames are read in; call it on the analysis thread, after the last frame. */
    fun release() {
        uprightBuffer.release()
        scratch.release()
    }

    /**
     * Takes up [command]: a generation met for the first time starts from nothing, with the mutes it
     * asks for. Returns whether this frame is read, which it is not while the scanner holds back or
     * once the generation has reported its result.
     */
    private fun follow(command: Command): Boolean {
        val next = when (command) {
            Command.Hold -> {
                mutes.pause()
                return false
            }
            is Command.Read -> command.generation
            is Command.Reset -> command.generation
        }
        if (next != generation) {
            generation = next
            reported = false
            // The scanner let go of the sighting as it stopped reading.
            sighted = false
            startOver()
            // The generation before stopped reading at its last frame, whether or not it was held.
            mutes.pause()
            if (command is Command.Read) mutes.mute(command.mutes) else mutes.reset()
        }
        if (reported) mutes.pause()
        return !reported
    }

    /**
     * Adds [read] to the collection unless it is muted, in which case it only counts as seen. A
     * [latest] read takes the place of an earlier one of its code.
     */
    private fun collect(read: Detection, now: Long, latest: Boolean = false) {
        if (mutes.holds(read, now)) return
        if (latest) collection.update(read) else collection.add(read)
    }

    /**
     * Reads [image]. A reader or conversion that throws drops the frame, since an exception escaping
     * to the camera's thread would end the process. A generation counts as reported only once its
     * report is made, so one whose frame was dropped reads on from the next frame.
     */
    override fun analyze(image: ImageProxy) {
        try {
            process(image)
        } catch (e: RuntimeException) {
            // The frame is dropped.
        } finally {
            image.close()
        }
    }

    private fun process(image: ImageProxy) {
        // The icons over the picture follow it whether or not the frame is read.
        bars.sample(image)
        if (!follow(command)) return
        focus.watchScene(image)
        val fast = zxing.read(image)
        val now = SystemClock.elapsedRealtime()
        mutes.reading(now)

        // zxing-cpp positions are in the upright frame, so everything downstream works in that frame too.
        val frame = UprightFrame(image, uprightBuffer, scratch, wechat.isReady)
        val frameWidth = frame.width
        val frameHeight = frame.height
        // Only codes the screen could draw in an earlier frame count as already shown.
        val shownBefore = collection.shown()

        try {
            fast.decoded.forEach { collect(it, now, latest = true) }
            mutes.expire(now)
            fast.suspects.forEach { candidates.add(it, Kind.QR, now) }
            dropRead()
            candidates.expire(now)
            collection.begin(now)

            // Before reporting, one look for the codes zxing-cpp cannot see, so the hit holds every
            // code in view and not only the ones zxing-cpp read.
            if (collection.takeLook()) survey(frame, Look.WIDE, now)

            if (candidates.isEmpty) {
                if (!collection.isEmpty) {
                    finish(frame, shownBefore)
                } else {
                    sight(null)
                    autoZoom.observe(emptyList(), frameWidth, frameHeight)
                    lookAround(frame, now)
                }
                return
            }

            val waiting = candidates.regions()
            val upright = frame.upright
            focus.focusOn(upright.toBuffer(candidates.focusTarget()), upright.crop.width(), upright.crop.height())
            sight(sighting(frame, waiting, deep = candidates.readingDeep))
            // Zooming in on a small code is far cheaper than a deep read, so it goes first. While
            // collecting it stays off, since zooming could push the codes already read out of view.
            if (collection.isEmpty) {
                val zoom = autoZoom.observe(waiting, frameWidth, frameHeight)
                if (zoom != null) {
                    if (zoom != 1f) {
                        candidates.zoomed(zoom, frameWidth, frameHeight, now)
                        confirmer.zoomed(zoom, frameWidth / 2f, frameHeight / 2f)
                    }
                    return
                }
            }

            if (candidates.deepDue(now)) {
                deepRead(frame, now)
                candidates.deepDone()
                sight(if (candidates.isEmpty) null else sighting(frame, candidates.regions(), deep = true))
            }

            if (collection.isEmpty) {
                offerUnreadMiniCode(frame, now)
                return
            }
            if (candidates.isEmpty || collection.windowPassed(now)) finish(frame, shownBefore)
        } finally {
            frame.recycle()
        }
    }

    /** While nothing is in view, looks for codes zxing-cpp cannot see, alternating quick and wide looks. */
    private fun lookAround(frame: UprightFrame, now: Long) {
        if (!confirmer.confirming && now - lastSurveyAt < SURVEY_INTERVAL_MS) {
            confirmer.expire(now)
            return
        }
        val look = if (surveys++ % 2 == 0) Look.QUICK else Look.WIDE
        survey(frame, look, now)
        if (!collection.isEmpty) {
            // A mini program code that was read needs no second look: its error correction vouches for it.
            collection.startedByLook(now)
            if (candidates.isEmpty) finish(frame, emptySet())
            return
        }
        offerUnreadMiniCode(frame, now)
    }

    /**
     * Runs the detector on [frame]: mini program codes it reads join the collection, and what it
     * only locates becomes a candidate, unless it is a code already read. Until the WeChat engine is
     * ready, there is no look.
     */
    private fun survey(frame: UprightFrame, look: Look, now: Long) {
        if (!frame.ready) return
        val found = wechat.survey(frame, look)
        lastSurveyAt = SystemClock.elapsedRealtime()
        found.read.forEach { collect(it, now) }
        if (mutes.miniCode) {
            // A muted mini program code would only be offered again, so it is not looked at closer.
            if (found.located.isNotEmpty()) mutes.miniCodeSeen(now)
        } else {
            found.located.forEach { code ->
                candidates.add(code.bounds(frame.width, frame.height), Kind.MINI, now)?.mini = code
            }
        }
        found.regions.forEach { candidates.add(it, Kind.QR, now) }
        dropRead()
    }

    /** A candidate where a code was read in the meantime, or a muted code last was, is that code. */
    private fun dropRead() = candidates.dropAt(collection.places() + mutes.places())

    /**
     * Tries to read the waiting codes. A mini program code is checked again where it was located,
     * and read there when it can be; only when one has moved off its place does the detector look
     * over the frame again. QR codes, at most [DEEP_PER_PASS], first get zxing-cpp at full
     * resolution on their region, which costs a few milliseconds, then, once the WeChat engine is
     * ready, its decoder at most every [WECHAT_INTERVAL_MS].
     */
    private fun deepRead(frame: UprightFrame, now: Long) {
        val lost = candidates.minis().filterNot { lookAgain(frame, it, now) }
        if (lost.isNotEmpty()) survey(frame, Look.QUICK, now)
        for (candidate in candidates.forDeepRead()) {
            val read = frame.deepRead(candidate.region, zxing, wechat) {
                val due = frame.ready && now - candidate.wechatAt >= WECHAT_INTERVAL_MS
                if (due) candidate.wechatAt = now
                due
            }
            read.forEach { collect(it, now) }
        }
        dropRead()
    }

    /** Checks the mini program code of [candidate] again where it was, and returns whether it is still there. */
    private fun lookAgain(frame: UprightFrame, candidate: Candidate, now: Long): Boolean {
        val found = wechat.lookAgain(frame, candidate.region) ?: return false
        candidate.relocate(found.code, frame.width, frame.height, now)
        found.read?.let { collect(it, now) }
        return true
    }

    /**
     * With nothing read, a mini program code that cannot be read is offered to WeChat once looks
     * enough agree on it; one the user moved on from stays muted until it has left the view.
     */
    private fun offerUnreadMiniCode(frame: UprightFrame, now: Long) {
        if (mutes.miniCode) return
        val found = candidates.minisSeenAt(now).maxByOrNull { it.radius }
        if (found == null) {
            confirmer.expire(now)
            return
        }
        if (!confirmer.offer(found, now)) return
        val crop = found.crop(frame.bitmap()) ?: return
        reported = true
        report(LiveReport.LocatedMini(generation, crop))
    }

    private fun startOver() {
        collection.reset()
        candidates.reset()
        confirmer.reset()
    }

    /**
     * Sends [sighting] to the screen. Nothing in view is sent once, after a sighting that showed a
     * code, rather than on every idle frame. A result needs none, since the scanner clears the
     * sighting as it stops reading.
     */
    private fun sight(sighting: Sighting?) {
        if (sighting == null && !sighted) return
        sighted = sighting != null
        report(LiveReport.Sighted(generation, sighting))
    }

    private fun sighting(frame: UprightFrame, waiting: List<Rect>, deep: Boolean): Sighting =
        Sighting(frame.width, frame.height, waiting.union(), deep, found = collection.announce())

    /**
     * Reports what was collected, with the mini program codes located but still unread. A single
     * code read goes on with the frame's size alone, and only several codes, which the picker shows
     * on the frame, have the frame turned into colour and handed on with them.
     */
    private fun finish(frame: UprightFrame, shown: Set<String>) {
        val codes = collection.found() + candidates.located().map { it.locatedIn(frame.width, frame.height) }
        val single = codes.soleRead()
        if (single != null) {
            reported = true
            report(LiveReport.Single(generation, single, frame.width, frame.height, single.text in shown))
            return
        }
        val upright = frame.bitmap()
        reported = true
        frame.handedOn = true
        report(LiveReport.Several(generation, upright, codes, shown))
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
