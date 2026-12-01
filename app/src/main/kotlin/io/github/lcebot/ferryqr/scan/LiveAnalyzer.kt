package io.github.lcebot.ferryqr.scan

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.SystemClock
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy

/**
 * While nothing is in view, the detector looks for codes zxing-cpp cannot see at this interval. It
 * is a rate limit, not the time a look takes.
 */
private const val SURVEY_INTERVAL_MS = 400L

/** The WeChat decoder costs far more than a deep zxing-cpp read, so one region gets it this rarely. */
private const val WECHAT_INTERVAL_MS = 400L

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
            fast.suspects.forEach { candidates.add(it, CandidateKind.QR, now) }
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
                candidates.add(code.bounds(frame.width, frame.height), CandidateKind.MINI, now)?.mini = code
            }
        }
        found.regions.forEach { candidates.add(it, CandidateKind.QR, now) }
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
        report(LiveReport.LocatedMini(generation, crop))
        reported = true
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
     * on the frame, have the frame turned into colour and handed on with them. The generation
     * counts as reported, and the frame as handed on, only once [report] returns, so a report that
     * throws leaves the frame to be recycled with the rest and the generation reading on.
     */
    private fun finish(frame: UprightFrame, shown: Set<String>) {
        val codes = collection.found() + candidates.located().map { it.locatedIn(frame.width, frame.height) }
        val single = codes.soleRead()
        if (single != null) {
            report(LiveReport.Single(generation, single, frame.width, frame.height, single.text in shown))
            reported = true
            return
        }
        report(LiveReport.Several(generation, frame.bitmap(), codes, shown))
        frame.handedOn = true
        reported = true
    }
}
