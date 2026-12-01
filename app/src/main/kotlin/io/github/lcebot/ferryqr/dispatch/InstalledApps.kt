package io.github.lcebot.ferryqr.dispatch

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.LruCache
import java.util.concurrent.atomic.AtomicInteger

/** Rendered size of an app glyph; buttons draw it at 18 to 24dp, so this stays sharp at any density. */
private const val GLYPH_PX = 96

/** An adaptive icon layer spans 108 units, of which the central 72 are visible. */
private const val LAYER_UNITS = 108f
private const val VISIBLE_UNITS = 72f

/** Enough for every app the result cards, the create page and the ferry page offer. */
private const val APP_CACHE = 32

/**
 * An app's icon as a button shows it. A [themed] one is the layer Android tints for themed launcher
 * icons, which follows the content colour like any other icon; any other is the full-colour icon.
 */
internal class AppGlyph(val image: Bitmap, val themed: Boolean)

/**
 * What the ferry page shows that only the package manager and the system's services can say: which
 * of the apps FerryQR reaches are installed, which features this device has, where each kind of
 * content goes, and what the apps it goes to are called.
 */
internal class SystemFacts(
    private val installedPackages: Set<String>,
    val supported: Set<SystemFeature>,
    val handling: Map<DefaultApp, Handling>,
    val labels: Map<String, String>,
) {
    fun installed(pkg: String) = pkg in installedPackages
}

/**
 * What FerryQR keeps for the whole process about the apps installed: the browsers, which every link
 * card asks for, what apps are called and the icons drawn of them, which every card, the create
 * page and the ferry page show, and the [SystemFacts] the ferry page read last. It only has to be
 * current when a page refreshes itself, which calls [invalidate], since apps may have been
 * installed, removed or updated, or a default browser chosen, while FerryQR was away.
 */
internal object InstalledApps {

    /** The browsers and the one links open in, as last asked. */
    private class Browsers(val all: Set<String>, val chosen: String?)

    @Volatile
    private var browsers: Browsers? = null

    private fun browsersOf(context: Context): Browsers = browsers ?: run {
        val all = PackageQueries.browsers(context)
        // Without a default browser or an only one, the system asks which app to use, and a link
        // with a verified App Link goes to its app instead.
        val chosen = PackageQueries.defaultForWebLinks(context)?.takeIf { it in all } ?: all.singleOrNull()
        Browsers(all, chosen)
    }.also { browsers = it }

    /** The apps that open any web link. */
    fun browsers(context: Context): Set<String> = browsersOf(context).all

    /** The default browser, or the only one; null when the system would ask. */
    fun browser(context: Context): String? = browsersOf(context).chosen

    /** What apps call themselves, by package; an app that is missing is asked again, as it may be installed meanwhile. */
    private val labels = LruCache<String, String>(APP_CACHE)

    /** What the installed app [pkg] calls itself, in the phone's language, or null for an app that is not visible or not installed. */
    fun label(context: Context, pkg: String): String? =
        labels.get(pkg) ?: PackageQueries.appLabel(context, pkg)?.also { labels.put(pkg, it) }

    /** What the app [pkg] is called, or the package itself for one that cannot be seen. */
    fun labelOrPackage(context: Context, pkg: String): String = label(context, pkg) ?: pkg

    private class Drawn(val glyph: AppGlyph, val generation: Int)

    /** Glyphs drawn so far, by package; an app that is missing is asked again, as it may be installed meanwhile. */
    private val glyphs = LruCache<String, Drawn>(APP_CACHE)

    /** Counts the calls to [invalidate], which tells a glyph drawn since the last one from an older one. */
    private val generation = AtomicInteger()

    /** The icon of [pkg] drawn since the last [invalidate], if any, which can be shown at once. */
    fun currentGlyph(pkg: String): AppGlyph? = glyphs.get(pkg)?.takeIf { it.generation == generation.get() }?.glyph

    /** The icon of [pkg] drawn last, which shows while [glyph] makes sure it is still the app's. */
    fun lastGlyph(pkg: String): AppGlyph? = glyphs.get(pkg)?.glyph

    /**
     * The icon of the installed app [pkg], or null for an app that is not visible or not installed.
     * One drawn before the last [invalidate] is drawn again, and when it looks the same it is given
     * as the same glyph, so whatever shows it has nothing to change. Asking the package manager and
     * drawing the icon happen here, so this runs off the main thread.
     */
    fun glyph(context: Context, pkg: String): AppGlyph? {
        val now = generation.get()
        val last = glyphs.get(pkg)
        if (last != null && last.generation == now) return last.glyph
        val drawn = draw(context, pkg)
        if (drawn == null) {
            glyphs.remove(pkg)
            return null
        }
        val glyph = last?.glyph?.takeIf { it.themed == drawn.themed && it.image.sameAs(drawn.image) } ?: drawn
        glyphs.put(pkg, Drawn(glyph, now))
        return glyph
    }

    /**
     * The last [SystemFacts] read in this process. A ferry page opened again, or rebuilt for a new
     * configuration, starts from them rather than from blank statuses, and corrects them once its
     * own read is in.
     */
    @Volatile
    var lastSystemFacts: SystemFacts? = null
        private set

    /**
     * Asks everything [SystemFacts] holds in one pass, which belongs off the main thread as each
     * question is a binder call, and keeps the answer as [lastSystemFacts].
     */
    fun readSystemFacts(context: Context): SystemFacts {
        val env = FerryEnv(context)
        val handling = DefaultApps.all.associateWith { it.handling(env) }
        return SystemFacts(
            installedPackages = ActiveFerries.all.filter { it.installed(env) }.mapTo(HashSet()) { it.pkg },
            supported = SystemFeatures.all.filterTo(HashSet()) { it.supported(env) },
            handling = handling,
            labels = handling.values.filterIsInstance<Handling.App>()
                .mapNotNull { app -> label(context, app.pkg)?.let { app.pkg to it } }
                .toMap(),
        ).also { lastSystemFacts = it }
    }

    /**
     * Lets go of what was learned about the installed apps, for a page that refreshes itself. The
     * glyphs and [lastSystemFacts] stay as starting values until they are read again, so a page
     * refreshing itself never empties the icons and statuses it shows.
     */
    fun invalidate() {
        browsers = null
        labels.evictAll()
        generation.incrementAndGet()
    }

    private fun draw(context: Context, pkg: String): AppGlyph? {
        val icon = PackageQueries.appIcon(context, pkg) ?: return null
        if (icon is AdaptiveIconDrawable) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                icon.monochrome?.let { return AppGlyph(layer(it), themed = true) }
            }
        }
        return AppGlyph(render(icon), themed = false)
    }

    /** Draws only the visible centre of an adaptive icon layer, which carries 18 units of bleed per side. */
    private fun layer(drawable: Drawable): Bitmap {
        val full = (GLYPH_PX * LAYER_UNITS / VISIBLE_UNITS).toInt()
        val inset = (full - GLYPH_PX) / 2
        val bitmap = Bitmap.createBitmap(GLYPH_PX, GLYPH_PX, Bitmap.Config.ARGB_8888)
        drawable.setBounds(-inset, -inset, full - inset, full - inset)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }

    private fun render(drawable: Drawable): Bitmap {
        val bitmap = Bitmap.createBitmap(GLYPH_PX, GLYPH_PX, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, GLYPH_PX, GLYPH_PX)
        drawable.draw(Canvas(bitmap))
        return bitmap
    }
}
