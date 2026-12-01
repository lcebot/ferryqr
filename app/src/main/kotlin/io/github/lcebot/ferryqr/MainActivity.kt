package io.github.lcebot.ferryqr

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.core.view.WindowCompat
import androidx.lifecycle.ViewModelProvider
import io.github.lcebot.ferryqr.ui.FerryApp
import io.github.lcebot.ferryqr.ui.FerryTheme
import io.github.lcebot.ferryqr.ui.ProvideFavoriteNaming

/** The scanner, under every other page of the app. */
class MainActivity : ComponentActivity() {

    private lateinit var vm: ScanViewModel
    private val naming by lazy { ViewModelProvider(this)[FavoriteNamingModel::class.java] }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Made before the content, so what the scanner loads off the main thread as it starts, the
        // settings among it, is under way well before the first composition asks for it.
        vm = ViewModelProvider(this)[ScanViewModel::class.java]
        WindowCompat.enableEdgeToEdge(window)
        setContent {
            FerryTheme {
                ProvideFavoriteNaming(naming) { FerryApp(vm) }
            }
        }
        // An activity made again keeps the intent it was started with, which was taken up then.
        if (savedInstanceState == null) scanIfAsked(intent)
        addOnNewIntentListener { scanIfAsked(it) }
    }

    /** Back to scanning when [intent] asks for the scanner. */
    private fun scanIfAsked(intent: Intent) {
        if (intent.getBooleanExtra(EXTRA_SCAN, false)) vm.scanAsked()
    }

    companion object {
        /** Marks an intent that asks for the scanner itself, as the Quick Settings tile's does. */
        const val EXTRA_SCAN = "io.github.lcebot.ferryqr.extra.SCAN"
    }
}
