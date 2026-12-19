package io.github.lcebot.ferryqr

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import io.github.lcebot.ferryqr.dispatch.CardFactory
import io.github.lcebot.ferryqr.dispatch.CardSource
import io.github.lcebot.ferryqr.dispatch.Dispatcher
import io.github.lcebot.ferryqr.dispatch.FerryEnv
import io.github.lcebot.ferryqr.dispatch.Origin
import io.github.lcebot.ferryqr.dispatch.ReadContent
import io.github.lcebot.ferryqr.dispatch.Routing
import io.github.lcebot.ferryqr.history.HistoryStore
import io.github.lcebot.ferryqr.scan.CameraOutcome
import io.github.lcebot.ferryqr.scan.CameraStatus
import io.github.lcebot.ferryqr.scan.Detection
import io.github.lcebot.ferryqr.scan.Engines
import io.github.lcebot.ferryqr.scan.Found
import io.github.lcebot.ferryqr.scan.FrozenFrame
import io.github.lcebot.ferryqr.scan.LiveAnalyzer
import io.github.lcebot.ferryqr.scan.LiveReport
import io.github.lcebot.ferryqr.scan.ScannerCamera
import io.github.lcebot.ferryqr.scan.Sighting
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A code [found] in a camera frame or an image, offered to pick from, with its [content] read off the
 * main thread before the picker opens; a mini program code only located has none.
 */
class PickCode(val found: Found, val content: ReadContent?) {
    companion object {
        /** [found] with its content read, which takes parsing, so call it off the main thread. */
        fun of(found: Found): PickCode =
            PickCode(found, (found as? Found.Read)?.detection?.let { ReadContent.of(it.text, it.format) })
    }
}

/**
 * Where the scanner is with the codes it found. The confirmation that plays on a live scan's code is
 * not part of it but [ScanViewModel.confirmation], since it only shows on screen.
 */
sealed interface Phase {
    data object Scanning : Phase
    data object Decoding : Phase

    /** [alreadyShown] holds codes whose markers were on screen before the frame froze. */
    data class Picking(
        val frame: FrozenFrame,
        val codes: List<PickCode>,
        val alreadyShown: Set<String> = emptySet(),
        val origin: Origin = Origin.CAMERA,
    ) : Phase

    /** A code is on its way: to the app it belongs to, or to its card. */
    data object Routing : Phase

    /**
     * The card for [source] shows, as [ScanViewModel.card] holds it. A code that was routed has its
     * card there as the phase turns; a mini program code located but not read has its card built as
     * it shows. Once [closing], the sheet slides away as when dismissed, and scanning resumes as it
     * closes.
     */
    data class Showing(val source: CardSource, val closing: Boolean = false) : Phase
}

/**
 * A live scan just succeeded, and the screen confirms it on the code before handing the code on,
 * after which [handedOn] is set. It is then held on the code a moment as the code is routed and its
 * card or its app opens, until the screen releases it.
 */
data class Confirmation(
    val detection: Detection,
    val frameWidth: Int,
    val frameHeight: Int,
    val wasShown: Boolean = false,
    val handedOn: Boolean = false,
)

/**
 * A code that may go straight to its app, which only an activity can start: the screen tries
 * [routing] on its way, and shows the card for [source] when no app takes the code, a source that is
 * tried when [routing] launches. [id] tells it from the codes routed before it, which the user may
 * have moved on from. [seenBefore] is when history last held the code before this scan, if it did.
 */
class RouteEffect(
    val id: Long,
    val routing: Routing,
    val source: CardSource.Read,
    val seenBefore: Long?,
)

/**
 * Something that happened once, for the screen to show or to let the user feel as it takes it up,
 * so a screen made again never plays it a second time.
 */
sealed interface ScanEvent {
    /** A message to show, which with [failure] tells of something that went wrong and is felt as such. */
    class Message(@StringRes val text: Int, val failure: Boolean = false) : ScanEvent

    /** A mini program code was located but not read, and its card shows. */
    data object MiniCodeFound : ScanEvent
}

class ScanViewModel(app: Application) : AndroidViewModel(app) {

    private val wechat = Engines.wechat(app)
    private val history = HistoryStore.get(app)
    private val stills = StillReader(app)

    private val _phase = MutableStateFlow<Phase>(Phase.Scanning)
    val phase = _phase.asStateFlow()

    private val cards = CardHolder(app, viewModelScope)

    /** The card of the code [Phase.Showing] shows. */
    val card = cards.card

    /** Messages about that card, for its sheet to show. */
    val cardMessages = cards.messages

    /** That the code of that card was scanned before, as a note for the card. */
    val seenBefore = cards.seenBefore

    /**
     * The confirmation on screen. Until it hands its code on, the phase stays [Phase.Scanning] and
     * the analyzer holds back.
     */
    private val _confirmation = MutableStateFlow<Confirmation?>(null)
    val confirmation = _confirmation.asStateFlow()

    /**
     * The gallery image being read, given up when the user moves on before it is read, another
     * image picked included.
     */
    private var decoding: Job? = null

    private val _sighting = MutableStateFlow<Sighting?>(null)
    val sighting = _sighting.asStateFlow()

    private val _events = Channel<ScanEvent>(Channel.BUFFERED)

    /**
     * Events for the screen, each taken up once. Kept until the screen takes them, so an event sent
     * while the activity is made again, as when an image finishes decoding, still shows.
     */
    val events = _events.receiveAsFlow()

    /**
     * The stretch of reading the analyzer reads for, raised by every move that stops reading, so a
     * report read before the scanner stopped is told from the reports that follow by its number.
     * Read and written on the main thread only.
     */
    private var generation = 0L

    /**
     * What the user moved on from last, muted by the analyzer as reading resumes; null after a reset,
     * which starts reading with nothing muted.
     */
    private var mutes: CameraOutcome? = null

    /**
     * What the camera offered in the result the user is dealing with, recorded as the result is taken
     * up and kept as it is through the pick, the routing and the card, until [resume] mutes it. An
     * image never sets it, so its result leaves the camera's mutes as they are.
     */
    private var cameraOutcome: CameraOutcome? = null

    /**
     * The analyzer's reports, taken up in order on the main thread, which alone changes the phase
     * and the confirmation. Unlimited, so no report that holds a frame is turned away unreleased.
     */
    private val reports = Channel<Taken>(Channel.UNLIMITED)

    /** A report on its way to the main thread, with [picks], the codes of several to pick from, read on the way. */
    private class Taken(val report: LiveReport, val picks: List<PickCode>)

    internal val camera = ScannerCamera(Engines.zxing, wechat) { report(it) }

    init {
        warmUp()
        // The settings are read from their files as they are first asked for, which the scanner's
        // first composition does, so the files are loaded here, off the main thread, before it.
        viewModelScope.launch(Dispatchers.IO) { AppSettings.of(app) }
        viewModelScope.launch {
            for (taken in reports) take(taken)
        }
        // The camera's picture decides with the phase whether frames are read: none is read until
        // it shows, so the camera a reset lets go of never reports the codes the reset forgets, and
        // none while it is stopped under a page, after which reading starts over.
        viewModelScope.launch {
            camera.status.collect { status ->
                if (status is CameraStatus.Failed) message(R.string.no_camera, failure = true)
                move()
            }
        }
    }

    /**
     * Loads the WeChat engine off the analysis thread, which reads frames with zxing-cpp alone until
     * it is ready, so a code in view as the scanner opens is not held up by the loading.
     */
    private fun warmUp() {
        viewModelScope.launch(Dispatchers.Default) { wechat.warmUp() }
    }

    /**
     * Sent from the analysis thread, where the content of several codes to pick from is read, so the
     * picker opens on the main thread without parsing anything. A report turned away once the scanner
     * is gone lets go of its frame.
     */
    private fun report(report: LiveReport) {
        val picks = (report as? LiveReport.Several)?.codes?.map(PickCode::of).orEmpty()
        if (reports.trySend(Taken(report, picks)).isFailure) report.release()
    }

    /**
     * Every change of the phase or the confirmation, and of the camera's picture, made on the main
     * thread. The scanner reads what the camera shows while it scans, with nothing confirmed and the
     * camera's picture live, and the analyzer is told so in the same step, so it reads no frame the
     * scanner would not take. A scanner that stops reading raises the generation and lets go of the
     * sighting, so its brackets and hint never stay over a decode, a result or a reset.
     */
    private fun move(phase: Phase = _phase.value, confirmation: Confirmation? = _confirmation.value) {
        _phase.value = phase
        _confirmation.value = confirmation
        val analyzer = camera.analyzer
        val reading = phase == Phase.Scanning && confirmation == null && camera.status.value == CameraStatus.Live
        if (reading) {
            analyzer.command = mutes?.let { LiveAnalyzer.Command.Read(generation, it) }
                ?: LiveAnalyzer.Command.Reset(generation)
        } else {
            if (analyzer.command != LiveAnalyzer.Command.Hold) generation++
            analyzer.command = LiveAnalyzer.Command.Hold
            _sighting.value = null
        }
    }

    /**
     * Takes up a report of the generation being read. One read before the scanner moved on, to a
     * result, a reset, a gallery image, the picker or a stopped camera, is let go.
     */
    private fun take(taken: Taken) {
        val report = taken.report
        if (report.generation != generation) {
            report.release()
            return
        }
        when (report) {
            is LiveReport.Sighted -> _sighting.value = report.sighting
            // A single code read is confirmed on screen before it goes on; several are offered to pick from.
            is LiveReport.Single -> {
                cameraOutcome = CameraOutcome(setOf(report.detection.text), miniCode = false)
                move(confirmation = Confirmation(report.detection, report.frameWidth, report.frameHeight, report.wasShown))
            }
            // Every code the picker offers is muted once the user moves on, the one picked or none.
            is LiveReport.Several -> {
                cameraOutcome = CameraOutcome(
                    report.codes.filterIsInstance<Found.Read>().mapTo(HashSet()) { it.detection.text },
                    miniCode = report.codes.any { it is Found.Located },
                )
                move(Phase.Picking(FrozenFrame(report.frame), taken.picks, report.alreadyShown))
            }
            is LiveReport.LocatedMini -> {
                cameraOutcome = CameraOutcome(emptySet(), miniCode = true)
                showMiniCode(report.crop, Origin.CAMERA)
            }
        }
    }

    /**
     * The screen has confirmed [detection] and hands it on. A confirmation the scanner has let go of
     * meanwhile, as for a gallery image, or one still leaving the screen as the next code is
     * confirmed, hands nothing on.
     */
    fun confirmed(detection: Detection) {
        val confirming = _confirmation.value ?: return
        if (confirming.detection != detection || confirming.handedOn) return
        move(confirmation = confirming.copy(handedOn = true))
        route(ReadContent.of(detection.text, detection.format), Origin.CAMERA)
    }

    /** A tap on a picker already leaving, after a pick or a close, goes nowhere. */
    fun pick(code: PickCode) {
        val picking = _phase.value as? Phase.Picking ?: return
        val content = code.content
        if (content != null) {
            route(content, picking.origin)
            return
        }
        val located = code.found as? Found.Located
        if (located == null) {
            resume()
            return
        }
        // A mini program code that could not be read is offered to WeChat as its picture, cut off the
        // main thread, since the frame may be an image of 3000 pixels a side. The picker stays until
        // the picture is cut, and a pick or a close made meanwhile goes first.
        viewModelScope.launch {
            val crop = withContext(Dispatchers.Default) { picking.frame.read(located::crop) }
            when {
                _phase.value !== picking -> crop?.recycle()
                crop != null -> showMiniCode(crop, picking.origin)
                else -> resume()
            }
        }
    }

    /** Back to scanning from the picker, unless the picker is already leaving after a pick. */
    fun closePicker() {
        if (_phase.value is Phase.Picking) resume()
    }

    /**
     * The picker showing [picking] has left the screen, its fade included. Its frozen frame goes
     * with it, unless the scanner still picks from it, as when the activity is made again.
     */
    fun pickerLeft(picking: Phase.Picking) {
        if (_phase.value != picking) picking.frame.release()
    }

    private val _routes = Channel<RouteEffect>(Channel.BUFFERED)

    /** The latest code routed, read and written on the main thread only. */
    private var lastRoute = 0L

    /**
     * Whether the scanner is in front, as the screen tells it. Read and written on the main thread
     * only.
     */
    private var inFront = false

    /** The code handed to the screen last, to be tried there unless the scanner leaves the front first. */
    private var handed: RouteEffect? = null

    /**
     * Codes on their way, each to be tried once by the screen on the main thread. A code is handed
     * over only while the scanner is in front, and one the screen has not tried by the time the
     * scanner leaves the front shows its card instead.
     */
    val routes = _routes.receiveAsFlow()

    /**
     * Takes the [content] of a code that was read, by the camera or in an image picked here, where it
     * goes: it is kept in history at once, as a new scan, and gives, off the main thread, its routing
     * and its card, which both ask the package manager. The routing is handed to the screen to try,
     * and the card is kept for when no app takes the code. The card is built at once all the same, so
     * it shows the moment the code goes nowhere.
     */
    private fun route(content: ReadContent, origin: Origin) {
        val id = ++lastRoute
        val scannedAt = System.currentTimeMillis()
        move(Phase.Routing)
        val app = getApplication<Application>()
        // Kept in history at once, so a scan leaving the scanner straight away is kept all the same.
        val seenBefore = history.record(content)
        viewModelScope.launch {
            // One env and one routing for both, so the way the code goes and the card shown if it goes
            // nowhere agree, and the apps are ranked and looked up once.
            val env = FerryEnv(app)
            val (routing, source, built) = withContext(Dispatchers.Default) {
                val routing = Dispatcher.plan(env, content, origin)
                // The card shows only once the screen's try has failed, so content that is tried
                // shows as tried, and the card is built for that already.
                val source = CardSource.Read(content, origin, scannedAt, tried = routing.launches)
                Triple(routing, source, CardFactory.build(env, source, routing))
            }
            if (id != lastRoute || _phase.value != Phase.Routing) return@launch
            // The holder takes the card at once, though the sheet shows it only once the phase
            // turns, so the sheet has it from its first frame.
            cards.show(source, built, env)
            // Before the code is handed on, so the card's sheet tells of the copy first. Only text
            // that no app takes is copied, so the copy holds up no app.
            NewScans.copy(app, source, cards) { routing }
            val effect = RouteEffect(id, routing, source, seenBefore)
            if (inFront) {
                handed = effect
                _routes.send(effect)
            } else {
                showUntried(effect)
            }
        }
    }

    /**
     * The scanner came to the front, or left it, as when it is stopped, paused or covered by another
     * page. A code handed to the screen and not tried yet as it leaves shows its card, so it never
     * opens an app over whatever the user went to.
     */
    fun front(inFront: Boolean) {
        this.inFront = inFront
        if (!inFront) handed?.let(::showUntried)
    }

    /**
     * Shows the card of [effect] without trying its app, for a code that reached the scanner while
     * it was not in front, where an app opened unasked would come up over whatever the user went to.
     * Its card shows once the scanner is back in front, and tells nothing of a try that never was.
     */
    private fun showUntried(effect: RouteEffect) {
        if (!isCurrent(effect)) return
        val source = effect.source.copy(tried = false)
        if (effect.source.tried) cards.show(source)
        move(Phase.Showing(source))
        NewScans.noteSeenBefore(getApplication(), cards, source, effect.seenBefore)
    }

    /**
     * The confirmation of [detection] has been held long enough and leaves the screen, whatever its
     * code has gone on to. It is let go from here on, so nothing shows it again, as when the activity
     * is made again while the card shows.
     */
    fun releaseConfirmation(detection: Detection) {
        if (_confirmation.value?.detection == detection) move(confirmation = null)
    }

    /**
     * Whether [effect] is still the code on its way: a reset, an image picked or another code
     * routed since leaves it behind, and it must neither open an app nor show its card.
     */
    private fun isCurrent(effect: RouteEffect): Boolean = effect.id == lastRoute && _phase.value is Phase.Routing

    /**
     * The screen takes up [effect] to try it, and may only while it is still the code on its way.
     * From then on the try is the screen's, so the scanner leaving the front, as it does for the app
     * the try opens, leaves the card to the try.
     */
    fun take(effect: RouteEffect): Boolean {
        if (handed === effect) handed = null
        return isCurrent(effect)
    }

    /**
     * The screen tried [effect]. Where it [launched] an app, the scan went straight on to it, so a
     * code scanned before says so in a toast, as the scanner goes. Otherwise no app took the code,
     * so its card shows, noting there that it was scanned before, unless the scanner has moved on
     * from it.
     */
    fun tried(effect: RouteEffect, launched: Boolean) {
        if (launched) {
            NewScans.toastSeenBefore(getApplication(), effect.seenBefore)
        } else if (isCurrent(effect)) {
            move(Phase.Showing(effect.source))
            NewScans.noteSeenBefore(getApplication(), cards, effect.source, effect.seenBefore)
        }
    }

    /**
     * Shows a mini program code located but not read, as [crop], from [origin], and tells the screen,
     * which lets the user feel it.
     */
    private fun showMiniCode(crop: Bitmap, origin: Origin) {
        val source = CardSource.LocatedMini(crop, origin)
        cards.show(source)
        move(Phase.Showing(source))
        val _ = _events.trySend(ScanEvent.MiniCodeFound)
    }

    /** Lets go of the cards of the codes left behind, so none of them shows for the next code. */
    private fun forgetCards() {
        cards.show(null)
    }

    /**
     * Back to scanning, muting what the camera offered in the result the user leaves, so none of its
     * codes is offered again while it stays in view. Reading starts over, as the generation was
     * raised when the phase left scanning.
     */
    fun resume() {
        // Without a camera outcome, what is muted stays as it is, and after a reset, nothing is muted.
        cameraOutcome?.let { mutes = it }
        cameraOutcome = null
        camera.startScan(force = false)
        decoding?.cancel()
        forgetCards()
        move(Phase.Scanning, null)
    }

    /**
     * For a scanner that keeps failing: back to the base zoom even if the user zoomed, forget the
     * codes the user just moved on from, and bind the camera again. No frame is read until the new
     * camera's picture shows, since the camera on its way out would still show the codes forgotten;
     * the first frame read after that starts with nothing muted.
     */
    fun manualReset() {
        camera.startScan(force = true)
        wechat.retryIfFailed()
        warmUp()
        decoding?.cancel()
        forgetCards()
        mutes = null
        cameraOutcome = null
        camera.requestReset()
        move(Phase.Scanning, null)
        message(R.string.reset_done)
    }

    /**
     * Back to scanning, asked from outside the scanner, as by the Quick Settings tile. A card that
     * shows slides away first, as when the user closes it, and scanning resumes once it has closed.
     */
    fun scanAsked() {
        when (val phase = _phase.value) {
            Phase.Scanning -> Unit
            // A card not built yet has no sheet to slide away.
            is Phase.Showing -> if (card.value != null) move(phase.copy(closing = true)) else resume()
            else -> resume()
        }
    }

    private fun message(@StringRes text: Int, failure: Boolean = false) {
        val _ = _events.trySend(ScanEvent.Message(text, failure))
    }

    fun decodeImage(uri: Uri) {
        // The image picked last is the one read: an earlier one still being read is given up, and
        // its read lets the image go as it is cancelled.
        decoding?.cancel()
        // A confirmation not yet handed on would route its code from under the image, and one
        // already handed on was held for the scanner the image replaces.
        move(Phase.Decoding, null)
        forgetCards()
        decoding = viewModelScope.launch {
            val scan = stills.read(uri)
            // The scanner went on to something else while the image was read, which leaves it unused.
            if (_phase.value != Phase.Decoding) {
                scan.release()
                return@launch
            }
            when (scan) {
                StillScan.Unreadable -> {
                    message(R.string.image_unreadable, failure = true)
                    resume()
                }
                StillScan.Empty -> {
                    message(R.string.no_code_found, failure = true)
                    resume()
                }
                is StillScan.LocatedMini -> showMiniCode(scan.crop, Origin.IMAGE)
                // The image is decoded at up to 3000 pixels a side and is shown only by the picker,
                // so for a single code it goes at once rather than whenever garbage collection comes
                // round to it.
                is StillScan.Codes -> {
                    val sole = scan.sole
                    if (sole != null) {
                        scan.release()
                        route(sole, Origin.IMAGE)
                    } else {
                        move(Phase.Picking(scan.frame, scan.codes, origin = Origin.IMAGE))
                    }
                }
            }
        }
    }

    override fun onCleared() {
        // The picker leaving with the activity never reports that it has left.
        (_phase.value as? Phase.Picking)?.frame?.release()
        // Nothing takes up reports any longer: those waiting let go of their frames here, and those
        // the analyzer still sends are turned away and let go as they come.
        reports.close()
        generateSequence { reports.tryReceive().getOrNull() }.forEach { it.report.release() }
        camera.close()
    }
}
