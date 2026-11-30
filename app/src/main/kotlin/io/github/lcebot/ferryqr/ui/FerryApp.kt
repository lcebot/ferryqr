package io.github.lcebot.ferryqr.ui

import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import io.github.lcebot.ferryqr.GeneratorActivity
import io.github.lcebot.ferryqr.HistoryActivity
import io.github.lcebot.ferryqr.ScanViewModel
import io.github.lcebot.ferryqr.SettingsActivity

/**
 * The scanner. History, the create page and settings are activities of their own above it, so the
 * system plays its own predictive back animation between them, and the camera runs only while the
 * scanner is visible.
 */
@Composable
fun FerryApp(vm: ScanViewModel) {
    val context = LocalContext.current
    val once = rememberOpenOnce()
    fun open(page: Class<*>) = once { context.startActivity(Intent(context, page)) }
    ScanScreen(
        vm = vm,
        onOpenHistory = { open(HistoryActivity::class.java) },
        onOpenGenerator = { open(GeneratorActivity::class.java) },
        onOpenSettings = { open(SettingsActivity::class.java) },
    )
}
