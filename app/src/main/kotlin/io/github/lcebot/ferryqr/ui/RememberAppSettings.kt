package io.github.lcebot.ferryqr.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import io.github.lcebot.ferryqr.AppSettings

/** The app's settings, for a screen or a part of one to read and change. */
@Composable
internal fun rememberAppSettings(): AppSettings {
    val context = LocalContext.current
    return remember(context) { AppSettings.of(context) }
}
