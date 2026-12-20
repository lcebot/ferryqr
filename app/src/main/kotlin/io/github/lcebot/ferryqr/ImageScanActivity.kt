package io.github.lcebot.ferryqr

import android.app.Application
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.content.IntentCompat
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import io.github.lcebot.ferryqr.dispatch.CardSource
import io.github.lcebot.ferryqr.dispatch.Dispatcher
import io.github.lcebot.ferryqr.dispatch.FerryEnv
import io.github.lcebot.ferryqr.dispatch.Origin
import io.github.lcebot.ferryqr.dispatch.ReadContent
import io.github.lcebot.ferryqr.dispatch.ResultCard
import io.github.lcebot.ferryqr.history.HistoryStore
import io.github.lcebot.ferryqr.scan.Found
import io.github.lcebot.ferryqr.scan.thumbnail
import io.github.lcebot.ferryqr.ui.FerryTheme
import io.github.lcebot.ferryqr.ui.ImageScanSheet
import io.github.lcebot.ferryqr.ui.ProvideFavoriteNaming
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Handles images shared to FerryQR or opened with it. It only shows a sheet over the app the image
 * came from; the scanner and the camera are never started.
 */
class ImageScanActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        val uri = imageUri(intent)
        if (uri == null) {
            finish()
            return
        }
        val vm = ViewModelProvider(this)[ImageScanViewModel::class.java]
        val naming = ViewModelProvider(this)[FavoriteNamingModel::class.java]
        vm.load(uri)
        setContent {
            // The sheet's window is translucent over the app the image came from.
            FerryTheme(seeThrough = true) {
                ProvideFavoriteNaming(naming) { ImageScanSheet(vm, onClose = ::finish) }
            }
        }
    }

    private fun imageUri(intent: Intent): Uri? = when (intent.action) {
        Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
        Intent.ACTION_VIEW -> intent.data
        else -> null
    }
}

/**
 * A shared or opened image as its sheet shows it. Read, it keeps only the pictures the sheet needs,
 * cut from the image as soon as it is read: the image itself, up to a few dozen megabytes, goes.
 */
sealed interface ImageScan {
    data object Unreadable : ImageScan

    /**
     * The [codes] found, each with its crop when it was only located and, when there are several, its
     * thumbnail; or with none, [miniCrop], the one mini program code located when nothing was read.
     */
    class Read(val codes: List<SheetCode>, val miniCrop: Bitmap?) : ImageScan

    companion object {
        fun of(scan: StillScan): ImageScan = when (scan) {
            StillScan.Unreadable -> Unreadable
            StillScan.Empty -> Read(emptyList(), miniCrop = null)
            is StillScan.LocatedMini -> Read(emptyList(), miniCrop = scan.crop)
            is StillScan.Codes -> {
                val frame = scan.frame.bitmap
                val kept = scan.codes.mapNotNull { code ->
                    // A located code that cannot be cut from the image would leave WeChat nothing to scan.
                    val crop = (code.found as? Found.Located)?.let { it.crop(frame) ?: return@mapNotNull null }
                    code to crop
                }
                // Thumbnails are cut only for the chooser, which shows only for more than one code.
                val many = kept.size > 1
                Read(
                    codes = kept.map { (code, crop) ->
                        SheetCode(code, if (many) code.found.thumbnail(frame) else null, crop)
                    },
                    miniCrop = null,
                ).also { scan.release() }
            }
        }
    }
}

/**
 * A [code] of an image as its sheet shows it, with the pictures the sheet keeps of it once the image
 * goes: the [crop] of a code only located, for WeChat, and a [thumbnail] for its chooser.
 */
class SheetCode(val code: PickCode, val thumbnail: Bitmap?, val crop: Bitmap?)

class ImageScanViewModel(app: Application) : AndroidViewModel(app) {

    private val stills = StillReader(app)
    private val history = HistoryStore.get(app)
    private var loaded = false

    /**
     * The content of the code shown last, null for a mini program code only located, which a
     * recreated activity shows again, as after a change of theme or language, without recording it twice.
     */
    private var recorded: ReadContent? = null

    /**
     * Whether a code of the image was recorded already. Only the first is a new scan; switching to
     * another code of the same image records it as opening it would.
     */
    private var scanned = false

    /** When history last held the code [recorded] before this image's scan, for its card to note. */
    private var seenBefore: Long? = null

    /** When the image was read, which dates its codes as the time of a scan dates a code read by the camera. */
    private var scannedAt = 0L

    /** Null while the image is still being read. */
    private val _result = MutableStateFlow<ImageScan?>(null)
    val result = _result.asStateFlow()

    private val _outcomes = Channel<ImageScan>(Channel.BUFFERED)

    /**
     * The image as it is read, once, for the sheet to let the user feel how the reading went. Kept
     * until the sheet takes it, and never sent again, so a sheet made again, as after a change of theme or language, does
     * not play it a second time.
     */
    val outcomes = _outcomes.receiveAsFlow()

    private val cards = CardHolder(app, viewModelScope)

    /** The card of the code the sheet shows. */
    val card: StateFlow<ResultCard?> = cards.card

    /** Messages about that card, for the sheet to show. */
    val cardMessages: Flow<String> = cards.messages

    /** The image is read once per activity, so an activity made again shows the same result. */
    fun load(uri: Uri) {
        if (loaded) return
        loaded = true
        viewModelScope.launch {
            val scan = stills.read(uri)
            scannedAt = System.currentTimeMillis()
            // Cutting the thumbnails and crops from the image takes a moment, so it stays off the main thread.
            val read = withContext(Dispatchers.Default) { ImageScan.of(scan) }
            _result.value = read
            _outcomes.send(read)
        }
    }

    /**
     * Shows the card of the code at [index] among those [scan] read, or with no index, the card of
     * the mini program code located when nothing was read. Showing the same code again, as a
     * recreated activity does, neither builds its card again, since its source is equal to the one
     * shown, nor records it. Switching to another code records that one, as opening it would, and
     * keeps the card shown until the next is built, so the sheet never empties. A mini program code
     * that could not be read has no content to route; WeChat gets its picture.
     */
    fun show(scan: ImageScan.Read, index: Int?) {
        val code = index?.let { scan.codes[it] }
        val content = code?.code?.content
        val fresh = code != null && content != recorded
        val first = fresh && content != null && !scanned
        if (fresh) {
            recorded = content
            seenBefore = content?.let(::record)
        }
        val source = when {
            content != null -> CardSource.Read(content, Origin.IMAGE, scannedAt, seenBefore = seenBefore)
            code != null -> code.crop?.let { CardSource.LocatedMini(it, Origin.IMAGE) }
            else -> scan.miniCrop?.let { CardSource.LocatedMini(it, Origin.IMAGE) }
        }
        cards.show(source, keep = true)
        if (first && source is CardSource.Read) copy(source)
    }

    /**
     * Records [content] as its card is asked for, and returns when history last held it before, only
     * for the image's first code: that is the new scan the image brings, and switching to another
     * code records it as opening it would.
     */
    private fun record(content: ReadContent): Long? {
        val seen = history.record(content)
        if (scanned) return null
        scanned = true
        return seen
    }

    /**
     * Copies the content of [source], the image's first code, where the settings ask for it. The
     * sheet never hands a code straight on, so its routing is worked out only for the copy, as the
     * card works it out.
     */
    private fun copy(source: CardSource.Read) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            NewScans.copy(app, source, cards) {
                withContext(Dispatchers.Default) { Dispatcher.plan(FerryEnv(app), source.content, source.origin) }
            }
        }
    }
}
