package io.github.lcebot.ferryqr

import android.content.Intent
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.graphics.toArgb
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import io.github.lcebot.ferryqr.history.FavoriteShortcuts
import io.github.lcebot.ferryqr.ui.FerrySettingsScreen
import io.github.lcebot.ferryqr.ui.FerryTheme
import io.github.lcebot.ferryqr.ui.GeneratorScreen
import io.github.lcebot.ferryqr.ui.HistoryScreen
import io.github.lcebot.ferryqr.ui.LocalNamingHost
import io.github.lcebot.ferryqr.ui.ProvideFavoriteNaming
import io.github.lcebot.ferryqr.ui.SettingsScreen

/**
 * A page above the scanner. Each is an activity of its own, so going back from it plays the
 * system's own predictive back animation, and its back arrow simply finishes it.
 */
abstract class PageActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.enableEdgeToEdge(window)
        setContent {
            FerryTheme {
                MatchWindowBackground()
                Page()
            }
        }
    }

    /**
     * On Android 12 and 13 the dynamic scheme's background is a tone no system colour resource
     * names, so the window, which shows through while the page opens and around it during a back
     * gesture, takes the exact colour from the composed theme. Elsewhere the resource already is it.
     */
    @Composable
    private fun MatchWindowBackground() {
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.S..Build.VERSION_CODES.TIRAMISU) return
        val background = MaterialTheme.colorScheme.background
        LaunchedEffect(background) { window.setBackgroundDrawable(ColorDrawable(background.toArgb())) }
    }

    @Composable
    protected abstract fun Page()
}

/**
 * Scan history. A favorite's app shortcut opens it on top of the scanner, with the favorite to
 * show, so going back still leads to the scanner.
 */
class HistoryActivity : PageActivity() {
    private val vm by lazy { ViewModelProvider(this)[HistoryViewModel::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Made again, the page has asked for the favorite already: the view model it keeps across a
        // configuration change goes on opening it, and saved state brings its card back after the
        // process is let go.
        if (savedInstanceState == null && intent?.action == FavoriteShortcuts.ACTION_SHOW) {
            intent.getStringExtra(FavoriteShortcuts.EXTRA_ENTRY)?.let(vm::openSavedOnce)
        }
    }

    // Favorites named on the page, its card's star among them, go through the page's own dialogs.
    @Composable
    override fun Page() = CompositionLocalProvider(LocalNamingHost provides vm) {
        HistoryScreen(vm, onBack = ::finish)
    }
}

class GeneratorActivity : PageActivity() {
    private val naming by lazy { ViewModelProvider(this)[FavoriteNamingModel::class.java] }

    @Composable
    override fun Page() = ProvideFavoriteNaming(naming) {
        GeneratorScreen(onBack = ::finish)
    }
}

class SettingsActivity : PageActivity() {
    @Composable
    override fun Page() = SettingsScreen(
        onBack = ::finish,
        onOpenFerry = { startActivity(Intent(this, FerrySettingsActivity::class.java)) },
    )
}

/** How codes reach other apps through the module, a page of its own under the settings. */
class FerrySettingsActivity : PageActivity() {
    @Composable
    override fun Page() = FerrySettingsScreen(onBack = ::finish)
}
