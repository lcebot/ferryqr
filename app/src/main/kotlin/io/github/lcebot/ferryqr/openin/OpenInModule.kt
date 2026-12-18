package io.github.lcebot.ferryqr.openin

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.widget.Toast
import io.github.lcebot.ferryqr.AppSettings
import io.github.lcebot.ferryqr.R
import io.github.lcebot.ferryqr.dispatch.ActiveFerries
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_CAMERA_FEED
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_ID
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_IMAGE
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_PROTOCOL
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_TEXT
import io.github.lcebot.ferryqr.openin.OpenInProtocol.EXTRA_TYPE
import io.github.lcebot.ferryqr.openin.OpenInProtocol.PROTOCOL
import io.github.lcebot.ferryqr.openin.OpenInProtocol.RESULT_ACCEPTED
import io.github.lcebot.ferryqr.openin.OpenInProtocol.RESULT_INCOMPATIBLE
import io.github.lcebot.ferryqr.openin.OpenInProtocol.RESULT_UNANSWERED
import io.github.libxposed.service.HookedTarget
import io.github.libxposed.service.XposedService
import io.github.libxposed.service.XposedServiceHelper
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A cold app registers its receiver only once its Application exists, so handoffs are retried. */
private const val HANDOFF_RETRY_MS = 250L
private const val HANDOFF_WINDOW_MS = 6_000L

private const val IMAGE_QUALITY = 92

private const val TAG = "FerryQR"

/** How long after FerryQR starts the framework may still be handing its service over. */
private const val BIND_GRACE_MS = 2000L

/** What the LSPosed framework reports about the module in one app, and how the app answered a handoff. */
enum class ModuleState {
    /** Not known yet: the framework may still be handing its service over as FerryQR starts. */
    Unknown,

    /**
     * No framework service reached FerryQR, so whether the module runs in the app is not known:
     * LSPosed is not running, the module is not enabled, or the framework did not hand its service over.
     */
    NotDetected,

    /** The module is enabled, but this app is not in its scope. */
    OutOfScope,

    /** The module is enabled for the app and loads whenever the app starts. */
    Enabled,

    /** The module is loaded in the running app. */
    Loaded,

    /**
     * The running app still holds the FerryQR from before an update, as when the framework has not
     * reloaded it yet. It serves handoffs meanwhile as long as it speaks the same protocol.
     */
    Outdated,

    /** The running app holds an older FerryQR that declined a handoff for its protocol, until it restarts. */
    Incompatible,
    ;

    /**
     * Whether the app takes content from FerryQR: the module is enabled for it, whether or not the
     * app is running, unless the running app holds an older FerryQR that declined this one.
     */
    val takesContent: Boolean get() = this == Enabled || this == Loaded || this == Outdated

    internal companion object {
        /**
         * The state of an app the framework finds [inScope] of the module, which is null without a
         * framework service, as when FerryQR is still [waiting] for it to start. [running] is whether
         * the app's running copy holds current code, null when it does not run, and [declined] is
         * whether that copy declined a handoff for its protocol.
         */
        fun of(inScope: Boolean?, running: Boolean?, declined: Boolean, waiting: Boolean): ModuleState = when {
            inScope == null -> if (waiting) Unknown else NotDetected
            !inScope -> OutOfScope
            running == null -> Enabled
            running -> Loaded
            declined -> Incompatible
            else -> Outdated
        }
    }
}

/**
 * FerryQR's end of the optional LSPosed module in other apps. Whether the module is enabled for an
 * app comes from the framework itself, through the libxposed service it hands FerryQR when FerryQR
 * starts, so it is known whether or not the app is running. Without the module there is no service,
 * nothing answers a handoff, and every call quietly comes to nothing.
 */
object OpenInModule {
    private val main = Handler(Looper.getMainLooper())

    /**
     * When FerryQR started listening for the framework, which hands its service over shortly after,
     * if at all; until [BIND_GRACE_MS] have passed, no service yet is not yet an answer.
     */
    private val listeningSince = SystemClock.elapsedRealtime()
    private val service = MutableStateFlow<XposedService?>(null)
    private val states = ConcurrentHashMap<String, MutableStateFlow<ModuleState>>()
    private val _readyApps = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The apps whose running module declined a handoff for an older protocol. A restart of the app,
     * which the framework reports, ends it.
     */
    private val incompatible = ConcurrentHashMap.newKeySet<String>()

    /**
     * The packages of the apps that take content from FerryQR, as [ModuleState.takesContent] says.
     * Whatever depends on readiness is built from one value of it, so every part agrees.
     */
    val readyApps: StateFlow<Set<String>> = _readyApps.asStateFlow()

    /**
     * Every question to the framework runs here, one at a time and off the main thread: each is a
     * binder call, and the answers must land in the order they were asked.
     */
    private val frameworkThread = Executors.newSingleThreadExecutor { Thread(it, "ferry-framework") }
    private val framework = frameworkThread.asCoroutineDispatcher()

    /**
     * Where pictures for handoffs are compressed, off the main thread. A picture that cannot be
     * compressed is logged and left unsent rather than ending the app.
     */
    private val compression = CoroutineScope(
        SupervisorJob() + Dispatchers.Default +
            CoroutineExceptionHandler { _, e -> Log.w(TAG, "picture for a handoff cannot be compressed", e) },
    )

    init {
        // The framework may hand the service over before this runs; XposedServiceHelper keeps it until then.
        XposedServiceHelper.registerListener(object : XposedServiceHelper.OnServiceListener {
            override fun onServiceBind(bound: XposedService) {
                service.value = bound
                frameworkThread.execute { update() }
            }

            override fun onServiceDied(dead: XposedService) {
                if (service.compareAndSet(dead, null)) frameworkThread.execute { update() }
            }
        })
    }

    private fun stateFlow(pkg: String) = states.computeIfAbsent(pkg) { MutableStateFlow(ModuleState.Unknown) }

    /** The module's state in [pkg]. Every call returns the same flow. */
    fun state(pkg: String): StateFlow<ModuleState> = stateFlow(pkg)

    /**
     * Asks the framework again. The scope and the running apps change while FerryQR stays open, as
     * when the user returns from LSPosed or an app restarts.
     */
    suspend fun refresh() = withContext(framework) { update() }

    private fun update() {
        val bound = service.value
        var scope = emptySet<String>()
        // Each main process, named after its package, and whether any copy of it runs current code.
        // A cloned app or a work profile runs a second process of the same name.
        var running = emptyMap<String, Boolean>()
        if (bound != null) {
            try {
                scope = bound.scope.toSet()
                running = try {
                    bound.runningTargets.groupBy({ it.processName }, { it.state == HookedTarget.State.UP_TO_DATE })
                        .mapValues { (_, current) -> current.any { it } }
                } catch (e: UnsupportedOperationException) {
                    // A framework older than API 102 cannot list running apps; scope alone still tells.
                    emptyMap()
                }
            } catch (e: RuntimeException) {
                // A dying service or a refused call leaves what is known as it is; a death notice
                // follows with its own update.
                return
            }
            // The service went away or was replaced while it was asked; the newer update decides.
            if (service.value !== bound) return
            incompatible.retainAll { running[it] == false }
        }
        val waiting = BIND_GRACE_MS - (SystemClock.elapsedRealtime() - listeningSince)
        // Still within the time the framework takes to hand its service over, so ask again after it.
        if (bound == null && waiting > 0) main.postDelayed({ frameworkThread.execute { update() } }, waiting)
        val ready = HashSet<String>()
        for (app in OpenInApps.all) {
            val state = ModuleState.of(
                inScope = if (bound == null) null else app.pkg in scope,
                running = running[app.pkg],
                declined = app.pkg in incompatible,
                waiting = waiting > 0,
            )
            stateFlow(app.pkg).value = state
            if (state.takesContent) ready += app.pkg
        }
        _readyApps.value = ready
    }

    /**
     * Asks [pkg] to open [text] as though its scanner had read it. Called right after the scanner
     * is launched; an app that is not running yet is asked again until it answers. [type] is a key
     * of the app's [Strategy.ReplaceResult.types], for apps whose result names the kind of code.
     * [picture] is the code drawn again, which the scanner is shown where the text cannot be returned
     * as a result; without it the text is shown as a QR code, which suits QR content only.
     */
    fun handoff(context: Context, pkg: String, text: String, type: String? = null, picture: Bitmap? = null) {
        // An app that does not take content only has its scanner opened, for the code to be scanned again.
        if (pkg !in _readyApps.value) return
        val id = handoffId()
        val app = context.applicationContext
        // Only apps whose result is replaced read it.
        val cameraFeed = AppSettings.of(app).cameraFeed(pkg).value
        fun send(jpeg: ByteArray?) = handoff(app, pkg, id) { intent ->
            intent.putExtra(EXTRA_TEXT, text).putExtra(EXTRA_CAMERA_FEED, cameraFeed)
            if (type != null) intent.putExtra(EXTRA_TYPE, type)
            if (jpeg != null) intent.putExtra(EXTRA_IMAGE, jpeg)
        }
        if (picture == null) send(null) else compressed(picture, ::send)
    }

    /** Like [handoff], for a code that cannot be read: the app's scanner is shown [image] instead. */
    fun handoff(context: Context, pkg: String, image: Bitmap) {
        if (pkg !in _readyApps.value) return
        val id = handoffId()
        val app = context.applicationContext
        compressed(image) { jpeg -> handoff(app, pkg, id) { it.putExtra(EXTRA_IMAGE, jpeg) } }
    }

    /**
     * The [EXTRA_ID] of a handoff that begins now, just after its scanner was launched. It is taken
     * before a picture is compressed, since the app compares it with when its scanner came up.
     */
    private fun handoffId() = SystemClock.elapsedRealtimeNanos()

    /**
     * Hands [image] to [send] as a JPEG. A handoff starts on the main thread as its app is launched,
     * so the image is compressed off that thread, and sent from it once done, while the app is
     * still starting up to answer.
     */
    private fun compressed(image: Bitmap, send: (ByteArray) -> Unit) {
        compression.launch {
            if (image.isRecycled) return@launch
            val jpeg = ByteArrayOutputStream().use { out ->
                image.compress(Bitmap.CompressFormat.JPEG, IMAGE_QUALITY, out)
                out.toByteArray()
            }
            main.post { send(jpeg) }
        }
    }

    /**
     * Sends what [content] puts in handoff [id] to [pkg], again until the app answers or the time
     * is up.
     */
    private fun handoff(context: Context, pkg: String, id: Long, content: (Intent) -> Unit) {
        val app = context.applicationContext
        val giveUpAt = SystemClock.uptimeMillis() + HANDOFF_WINDOW_MS
        fun attempt() {
            val intent = Intent(OpenInProtocol.ACTION_HANDOFF).also(content)
                .putExtra(EXTRA_ID, id)
                .putExtra(EXTRA_PROTOCOL, PROTOCOL)
            send(app, pkg, intent) { result ->
                when {
                    // The app has taken the content, which is the one moment FerryQR knows it arrived.
                    result == RESULT_ACCEPTED -> ferried(app, pkg)
                    result == RESULT_INCOMPATIBLE -> tooOld(app, pkg)
                    result == RESULT_UNANSWERED && SystemClock.uptimeMillis() < giveUpAt ->
                        main.postDelayed({ attempt() }, HANDOFF_RETRY_MS)
                }
            }
        }
        attempt()
    }

    private fun ferried(app: Context, pkg: String) {
        val name = ActiveFerries.of(pkg)?.name ?: return
        Toast.makeText(app, app.getString(R.string.ferried_to_app, app.getString(name)), Toast.LENGTH_SHORT).show()
    }

    /** The app's scanner opened, but its module is too old for this FerryQR and waits for a restart. */
    private fun tooOld(app: Context, pkg: String) {
        if (incompatible.add(pkg)) frameworkThread.execute { update() }
        val name = ActiveFerries.of(pkg)?.name ?: return
        Toast.makeText(app, app.getString(R.string.module_outdated, app.getString(name)), Toast.LENGTH_LONG).show()
    }

    private fun send(context: Context, pkg: String, intent: Intent, onResult: (Int) -> Unit) {
        val collector = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = onResult(resultCode)
        }
        try {
            context.sendOrderedBroadcast(
                intent.setPackage(pkg).addFlags(Intent.FLAG_RECEIVER_FOREGROUND),
                null,
                collector,
                main,
                RESULT_UNANSWERED,
                null,
                null,
            )
        } catch (e: RuntimeException) {
            onResult(RESULT_UNANSWERED)
        }
    }
}
