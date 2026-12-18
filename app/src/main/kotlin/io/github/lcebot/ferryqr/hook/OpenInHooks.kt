package io.github.lcebot.ferryqr.hook

import android.app.Activity
import android.app.Application
import android.app.Instrumentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.SystemClock
import io.github.lcebot.ferryqr.openin.OpenInApp
import io.github.lcebot.ferryqr.openin.OpenInApps
import io.github.lcebot.ferryqr.openin.OpenInProtocol
import io.github.lcebot.ferryqr.openin.Strategy
import io.github.lcebot.ferryqr.openin.TypeMapping
import io.github.libxposed.api.XposedInterface
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

/**
 * How long a handoff waits for the scanner to show up. It covers a cold start of the app, and for
 * a replaced result also the placeholder's wait and feed in [FrameFeed].
 */
private const val ARMED_MS = 12_000L

/**
 * Sets the module up in the main process of a supported app, the one that hosts its scanner and
 * takes handoffs. FerryQR learns whether the module is enabled from the framework, so the app's
 * other processes have no part in it.
 */
internal object OpenInHooks {
    private const val KEY_PACKAGE = "package"
    private const val KEY_CLASS_LOADER = "classLoader"
    private const val KEY_CONTEXT = "context"

    /** What this module generation set up in the process, to be let go of before a hot reload. */
    private class Installed(val app: OpenInApp, val classLoader: ClassLoader) {
        @Volatile
        var context: Context? = null

        @Volatile
        var receiver: BroadcastReceiver? = null

        /** Set once newer code took over; a registration still under way then stands down. */
        @Volatile
        var retired = false
    }

    @Volatile
    private var installed: Installed? = null

    /**
     * [context] is the app's Application when it already exists, as after a hot reload; otherwise
     * the receiver waits for it to be created.
     */
    fun install(
        xposed: XposedInterface,
        app: OpenInApp,
        classLoader: ClassLoader,
        mainProcess: Boolean,
        context: Context? = null,
    ) {
        if (!mainProcess) return
        val current = Installed(app, classLoader).also { installed = it }
        val handoff = try {
            when (val strategy = app.strategy) {
                is Strategy.FinishWithResult -> FinishWithResult(xposed, app.pkg, strategy, classLoader)
                is Strategy.ReplaceResult -> ReplaceResult(xposed, app.pkg, strategy, classLoader)
                is Strategy.FeedCamera -> feedCamera(xposed)
            }
        } catch (t: Throwable) {
            // Without its hooks a handoff would be accepted and then do nothing; declining at once
            // spares FerryQR its retries.
            HookLog.e("hooks failed in ${app.pkg}", t)
            Handoff { false }
        }
        val application = context ?: currentApplication()
        if (application != null) {
            try {
                register(current, application, handoff)
            } catch (t: Throwable) {
                HookLog.e("receiver setup failed", t)
            }
        } else {
            whenApplicationReady(xposed, app.pkg) { register(current, it, handoff) }
        }
    }

    /**
     * The Application of a process already past its start, for a hot reload that came while the
     * old code still waited for it. Null where the framework's internals cannot be reached.
     */
    private fun currentApplication(): Context? = try {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null) as? Context
    } catch (t: Throwable) {
        null
    }

    /**
     * Lets go of the app before newer module code takes over in it, and returns what that code needs
     * to carry on. A handoff under way at that moment is dropped, and a Camera1 scanner left open
     * gets its frames fed again only once it is opened anew, since its callback is found as it is
     * registered. The state holds only framework and app objects, never this generation's own, so
     * nothing keeps the old code alive. Null when nothing was set up in this process.
     */
    fun release(): Map<String, Any>? {
        val current = installed ?: return null
        installed = null
        current.retired = true
        val context = current.context
        val receiver = current.receiver
        if (context != null && receiver != null) {
            try {
                context.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // Already gone with its context.
            }
        }
        // A plain java.util.HashMap, since Kotlin's own map classes come with this generation's code.
        val state = java.util.HashMap<String, Any>()
        state[KEY_PACKAGE] = current.app.pkg
        state[KEY_CLASS_LOADER] = current.classLoader
        if (context != null) state[KEY_CONTEXT] = context
        return state
    }

    /** Sets this generation up from what the previous one handed over in [release]. */
    fun resume(xposed: XposedInterface, saved: Any?) {
        val state = saved as? Map<*, *> ?: return
        // A newer FerryQR may support fewer apps; one it dropped is simply left alone.
        val app = OpenInApps.find(state[KEY_PACKAGE] as? String ?: return) ?: return
        val classLoader = state[KEY_CLASS_LOADER] as? ClassLoader ?: return
        install(xposed, app, classLoader, mainProcess = true, context = state[KEY_CONTEXT] as? Context)
    }

    /**
     * Receivers need a Context, which does not exist yet when the module loads. The hook removes
     * itself once the Application is created, so nothing of it stays behind in the app.
     */
    private fun whenApplicationReady(xposed: XposedInterface, pkg: String, action: (Context) -> Unit) {
        val target = Instrumentation::class.java.getDeclaredMethod("callApplicationOnCreate", Application::class.java)
        val done = AtomicBoolean(false)
        var handle: XposedInterface.HookHandle? = null
        handle = xposed.after(target, "$pkg:application-create") { chain, _ ->
            val app = chain.getArg(0) as? Application ?: return@after
            if (!done.compareAndSet(false, true)) return@after
            // Removing a hook from inside its own callback is left to the next main loop turn.
            Handler(Looper.getMainLooper()).postGuarded { handle?.unhook() }
            try {
                action(app)
            } catch (t: Throwable) {
                HookLog.e("receiver setup failed", t)
            }
        }
    }

    private fun register(current: Installed, context: Context, handoff: Handoff) {
        val filter = IntentFilter(OpenInProtocol.ACTION_HANDOFF)
        val receiver = HandoffReceiver(handoff)
        if (current.retired) return
        // The permission is FerryQR's own signature permission, so only FerryQR can reach these.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, OpenInProtocol.PERMISSION, null, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter, OpenInProtocol.PERMISSION, null)
        }
        current.context = context
        current.receiver = receiver
        // Retired in between: newer code took over while this one registered, so it leaves at once.
        if (current.retired) {
            try {
                context.unregisterReceiver(receiver)
            } catch (e: IllegalArgumentException) {
                // Already gone.
            }
        }
    }

    private fun feedCamera(xposed: XposedInterface): Handoff {
        CameraHooks.install(xposed)
        return Handoff { intent ->
            FrameFeed.arm(
                intent.getStringExtra(OpenInProtocol.EXTRA_TEXT),
                intent.getByteArrayExtra(OpenInProtocol.EXTRA_IMAGE),
            )
        }
    }
}

/**
 * Takes one handoff broadcast on the main thread. Returns whether the app will open its content.
 * Each handoff reaches it once, since [HandoffReceiver] answers its retries.
 */
private fun interface Handoff {
    fun accept(intent: Intent): Boolean
}

/**
 * Answers FerryQR's handoff broadcasts. A retry of the handoff answered last, told apart by its
 * [OpenInProtocol.EXTRA_ID], gets the same answer without reaching [handoff] again, so it can
 * neither restart that handoff nor carry it out twice.
 *
 * This runs as the app's own code, outside the framework's protection of hook callbacks, so a
 * failure declines the handoff rather than crashing the app.
 */
private class HandoffReceiver(private val handoff: Handoff) : BroadcastReceiver() {
    private var lastId = 0L
    private var lastResult = OpenInProtocol.RESULT_DECLINED

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != OpenInProtocol.ACTION_HANDOFF) return
        resultCode = try {
            answer(context, intent)
        } catch (t: Throwable) {
            HookLog.e("handoff failed", t)
            OpenInProtocol.RESULT_DECLINED
        }
    }

    private fun answer(context: Context, intent: Intent): Int {
        if (!permissionIsFerryQRs(context)) return OpenInProtocol.RESULT_DECLINED
        if (intent.getIntExtra(OpenInProtocol.EXTRA_PROTOCOL, 0) != OpenInProtocol.PROTOCOL) {
            return OpenInProtocol.RESULT_INCOMPATIBLE
        }
        val id = intent.getLongExtra(OpenInProtocol.EXTRA_ID, 0L)
        if (id != 0L && id == lastId) return lastResult
        val result = if (handoff.accept(intent)) OpenInProtocol.RESULT_ACCEPTED else OpenInProtocol.RESULT_DECLINED
        lastId = id
        lastResult = result
        return result
    }

    /**
     * Whether the permission the receiver requires of its sender may still be FerryQR's. Once
     * FerryQR is uninstalled while the app keeps running, an app installed after it could define
     * and hold the same permission, so a permission seen to belong to another package is refused.
     * The system hides the defining package from an app that cannot see it, as the hosts usually
     * cannot see FerryQR, and a permission whose owner cannot be told is taken as FerryQR's, since
     * refusing it would refuse every handoff.
     */
    private fun permissionIsFerryQRs(context: Context): Boolean {
        val owner = try {
            context.packageManager.getPermissionInfo(OpenInProtocol.PERMISSION, 0).packageName
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
        if (owner == null || owner == OpenInProtocol.PACKAGE) return true
        HookLog.w("handoff declined: its permission is defined by $owner")
        return false
    }
}

/**
 * Runs [action] on this handler's thread. What runs there is the app's own code, outside the
 * framework's protection of hook callbacks, so a failure is logged rather than crashing the app.
 */
private fun Handler.postGuarded(action: () -> Unit) {
    post {
        try {
            action()
        } catch (t: Throwable) {
            HookLog.e("posted task failed", t)
        }
    }
}

/**
 * Closes the camera screen as soon as it is created, returning the content to the screen that
 * opened it. The screen is found through the framework's Instrumentation, so the hook holds even
 * where the screen inherits onCreate, and costs one name comparison per activity.
 *
 * The screens are matched by name, which holds even where the app loads them through another
 * class loader. When the class loader the module is given finds none of the camera screens, or
 * none of the screens that open them, setting up logs it once, so a version that renamed them
 * shows up in the log while matching goes on.
 */
private class FinishWithResult(
    xposed: XposedInterface,
    pkg: String,
    private val strategy: Strategy.FinishWithResult,
    classLoader: ClassLoader,
) : Handoff {
    private class Armed(val text: String, val until: Long)

    /** [at] is the elapsedRealtimeNanos of its creation, comparable with a handoff's id. */
    private class Shown(val activity: WeakReference<Activity>, val at: Long)

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var armed: Armed? = null

    /**
     * The camera screen created last. A handoff that arrives just after it came up closes it, while
     * one created before the handoff began was opened by the user, and the handoff waits instead.
     */
    @Volatile
    private var shown: Shown? = null

    init {
        if (strategy.activities.none { exists(it, classLoader) } || strategy.callers.none { exists(it, classLoader) }) {
            HookLog.w("scanner screens of $pkg not found by its class loader; matching them by name")
        }
        val created = listOf(
            Instrumentation::class.java.getMethod("callActivityOnCreate", Activity::class.java, Bundle::class.java),
            Instrumentation::class.java.getMethod(
                "callActivityOnCreate", Activity::class.java, Bundle::class.java, PersistableBundle::class.java,
            ),
        )
        for ((i, method) in created.withIndex()) {
            xposed.after(method, "$pkg:activity-create:$i") { chain, _ ->
                val activity = chain.getArg(0) as? Activity ?: return@after
                if (activity.javaClass.name !in strategy.activities) return@after
                if (activity.callingActivity?.className !in strategy.callers) return@after
                shown = Shown(WeakReference(activity), SystemClock.elapsedRealtimeNanos())
                val a = armed ?: return@after
                armed = null
                if (SystemClock.uptimeMillis() <= a.until) main.postGuarded { finish(activity, a.text) }
            }
        }
    }

    override fun accept(intent: Intent): Boolean {
        val text = intent.getStringExtra(OpenInProtocol.EXTRA_TEXT) ?: return false
        val id = intent.getLongExtra(OpenInProtocol.EXTRA_ID, 0L)
        val open = shown
            ?.takeIf { id != 0L && it.at >= id }
            ?.activity?.get()
            ?.takeUnless { it.isFinishing || it.isDestroyed }
        if (open != null) {
            main.postGuarded { finish(open, text) }
        } else {
            armed = Armed(text, SystemClock.uptimeMillis() + ARMED_MS)
        }
        return true
    }

    private fun finish(activity: Activity, text: String) {
        if (activity.isFinishing || activity.isDestroyed) return
        val data = Intent()
        for ((key, value) in strategy.extras) data.putExtra(key, value.replace(Strategy.TEXT, text))
        activity.setResult(Activity.RESULT_OK, data)
        activity.finish()
    }

    /** Looks [name] up without initialising it, so none of the app's code runs early. */
    private fun exists(name: String, classLoader: ClassLoader): Boolean = try {
        Class.forName(name, false, classLoader)
        true
    } catch (e: ClassNotFoundException) {
        false
    } catch (e: LinkageError) {
        false
    }
}

/**
 * Builds the scanner's result object with the content in place of what its decoder read. The
 * decoder only builds one once it reads a code, so a small placeholder code is shown to its camera
 * through [FrameFeed], and every result made from that placeholder carries the content instead.
 * Every constructor of the result class is hooked, so a result built through another overload than
 * the known one carries the content too rather than the placeholder; only the known one has its
 * other arguments mapped, as only its meaning is known.
 *
 * Pictures, and text while the camera feed is asked for, are shown to the camera as they are. Text
 * also goes that way when the result class is missing from this version of the app, or when the
 * framework runs the hook yet leaves the arguments as they were, which would let the placeholder
 * through to the app.
 */
private class ReplaceResult(
    xposed: XposedInterface,
    private val pkg: String,
    private val strategy: Strategy.ReplaceResult,
    classLoader: ClassLoader,
) : Handoff {
    private class Armed(val placeholder: String, val text: String, val data: ByteArray, val type: TypeMapping?, val until: Long)

    @Volatile
    private var armed: Armed? = null

    /** The known result constructor, hooked; text is shown to the camera when it is null. */
    private val known: Constructor<*>?

    /**
     * Whether a result built through [known] carries the content, found once by building one as the
     * first handoff arrives rather than as the app starts, since most starts never see a handoff.
     */
    private val replaces: Boolean by lazy { known != null && carriesContent(known) }

    init {
        // The camera carries every picture and every placeholder, so without it nothing reaches the app.
        CameraHooks.install(xposed)
        known = try {
            val type = Class.forName(strategy.className, false, classLoader)
            val knownParams = strategy.params.map { classOf(it, classLoader) }.toTypedArray()
            var hookedKnown: Constructor<*>? = null
            for ((i, ctor) in type.declaredConstructors.withIndex()) {
                val params = ctor.parameterTypes
                val isKnown = params.contentEquals(knownParams)
                // Only a String argument can carry the placeholder, and the known constructor takes
                // it as its text. Worked out here, so a result built while nothing is armed costs
                // the app no more than a read.
                val strings = if (isKnown) {
                    intArrayOf(strategy.textArg)
                } else {
                    params.indices.filter { params[it] == String::class.java }.toIntArray()
                }
                if (strings.isEmpty()) continue
                xposed.around(ctor, "$pkg:result:$i") { chain -> replace(chain, strings, isKnown) }
                if (isKnown) hookedKnown = ctor
            }
            if (hookedKnown == null) HookLog.w("result constructor of $pkg not found, text goes through the camera")
            hookedKnown
        } catch (t: Throwable) {
            HookLog.w("result of $pkg cannot be replaced, text goes through the camera", t)
            null
        }
    }

    /**
     * Builds a result from a placeholder of its own through [ctor] and looks for the content among its
     * fields. The decoder may build a result meanwhile, which finds its argument unlike this
     * placeholder and is left as it is.
     */
    private fun carriesContent(ctor: Constructor<*>): Boolean = try {
        val placeholder = "FERRYQR CHECK"
        val content = "FERRYQR CHECKED"
        armed = Armed(placeholder, content, content.toByteArray(Charsets.UTF_8), null, SystemClock.uptimeMillis() + ARMED_MS)
        val args = ctor.parameterTypes.map { blank(it) }.toTypedArray()
        args[strategy.textArg] = placeholder
        val result = ctor.newInstance(*args)
        val carries = generateSequence<Class<*>>(result.javaClass) { it.superclass }
            .flatMap { it.declaredFields.asSequence() }
            .filter { it.type == String::class.java && !Modifier.isStatic(it.modifiers) }
            .any { field ->
                field.isAccessible = true
                field.get(result) == content
            }
        if (!carries) HookLog.w("results of $pkg keep what was read, text goes through the camera")
        carries
    } catch (t: Throwable) {
        HookLog.w("results of $pkg cannot be checked, text goes through the camera", t)
        false
    } finally {
        armed = null
    }

    /** A value of [type] for an argument whose meaning is unknown. */
    private fun blank(type: Class<*>): Any? = when {
        type == String::class.java -> ""
        type.isArray -> java.lang.reflect.Array.newInstance(type.componentType!!, 0)
        !type.isPrimitive -> null
        type == Boolean::class.javaPrimitiveType -> false
        type == Char::class.javaPrimitiveType -> ' '
        type == Byte::class.javaPrimitiveType -> 0.toByte()
        type == Short::class.javaPrimitiveType -> 0.toShort()
        type == Long::class.javaPrimitiveType -> 0L
        type == Float::class.javaPrimitiveType -> 0f
        type == Double::class.javaPrimitiveType -> 0.0
        else -> 0
    }

    override fun accept(intent: Intent): Boolean {
        val id = intent.getLongExtra(OpenInProtocol.EXTRA_ID, 0L)
        val text = intent.getStringExtra(OpenInProtocol.EXTRA_TEXT)
        if (text == null || intent.getBooleanExtra(OpenInProtocol.EXTRA_CAMERA_FEED, false) || !replaces) {
            armed = null
            // A picture shows the code as it is; text alone is drawn as a QR code.
            val picture = intent.getByteArrayExtra(OpenInProtocol.EXTRA_IMAGE)
            return FrameFeed.arm(if (picture != null) null else text, picture)
        }
        val type = strategy.types[intent.getStringExtra(OpenInProtocol.EXTRA_TYPE) ?: OpenInApps.DEFAULT_TYPE]
            ?: strategy.types[OpenInApps.DEFAULT_TYPE]
        // Upper case letters and digits fit the smallest QR version, which any decoder reads at once.
        val serial = (if (id != 0L) id else SystemClock.elapsedRealtimeNanos()).toULong().toString(36).uppercase()
        val placeholder = "FERRYQR $serial"
        armed = Armed(placeholder, text, text.toByteArray(Charsets.UTF_8), type, SystemClock.uptimeMillis() + ARMED_MS)
        return FrameFeed.arm(placeholder, null)
    }

    /**
     * Builds a result through a constructor whose String arguments are at [strings], with the content
     * in place of the placeholder; a [known] constructor also gets the content's bytes, charset and type.
     */
    private fun replace(chain: XposedInterface.Chain, strings: IntArray, known: Boolean): Any? {
        val a = armed ?: return chain.proceed()
        var at = -1
        for (i in strings) {
            val arg: Any? = chain.getArg(i)
            // A known constructor reached from another overload already finds the content in place of
            // the placeholder, and still takes the content's bytes, charset and type.
            if (arg == a.placeholder || known && arg == a.text) {
                at = i
                break
            }
        }
        if (at < 0) return chain.proceed()
        if (SystemClock.uptimeMillis() > a.until) {
            armed = null
            return chain.proceed()
        }
        // While the placeholder is fed the decoder may read it several times; each result is replaced.
        val args = chain.args.toTypedArray()
        args[at] = a.text
        if (known) {
            args[strategy.dataArg] = a.data.copyOf()
            args[strategy.charsetArg] = Charsets.UTF_8.name()
            a.type?.let {
                args[strategy.typeIdArg] = it.id
                args[strategy.typeNameArg] = it.name
            }
        }
        return chain.proceed(args)
    }

    private fun classOf(name: String, classLoader: ClassLoader): Class<*> = when {
        name.endsWith("[]") -> java.lang.reflect.Array.newInstance(classOf(name.dropLast(2), classLoader), 0).javaClass
        else -> PRIMITIVES[name] ?: Class.forName(if ('.' in name) name else "java.lang.$name", false, classLoader)
    }

    private companion object {
        val PRIMITIVES: Map<String, Class<*>> = listOf(
            Boolean::class, Byte::class, Char::class, Short::class, Int::class, Long::class, Float::class, Double::class,
        ).associate { it.javaPrimitiveType!!.name to it.javaPrimitiveType!! }
    }
}
