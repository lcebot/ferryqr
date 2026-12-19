package io.github.lcebot.ferryqr

import android.app.Application
import android.content.ComponentCallbacks
import android.content.res.Configuration
import android.os.LocaleList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn

/**
 * The languages the app shows text in, for as long as [scope] lasts. A view model outlives its page
 * across a change of language, while what it made holds words in the language it was made in, so it
 * follows the language itself and makes them again when it changes. This listens on the application,
 * which hears of the change with its resources already in the new language and before the page is
 * made again, so what is made in the new language is on its way by the time the page shows. A page
 * passing in its own language would be heard only once made again, and would show the old words
 * until then.
 */
internal fun Application.languages(scope: CoroutineScope): StateFlow<LocaleList> =
    configurationChanges().map { it.locales }.stateIn(scope, SharingStarted.Eagerly, resources.configuration.locales)

/**
 * Each change to the app's configuration, as the application hears of it, with its resources
 * already changed to match, as they are when the wallpaper gives the system new accent colours.
 * Each is a copy, so it stays as it was however long it waits to be collected.
 */
internal fun Application.configurationChanges(): Flow<Configuration> = callbackFlow<Configuration> {
    val changes = object : ComponentCallbacks {
        override fun onConfigurationChanged(newConfig: Configuration) {
            val _ = trySend(Configuration(newConfig))
        }

        @Suppress("OVERRIDE_DEPRECATION")
        override fun onLowMemory() = Unit
    }
    registerComponentCallbacks(changes)
    awaitClose { unregisterComponentCallbacks(changes) }
}
