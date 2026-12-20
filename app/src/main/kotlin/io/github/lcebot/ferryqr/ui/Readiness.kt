package io.github.lcebot.ferryqr.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.lcebot.ferryqr.dispatch.InstalledApps
import io.github.lcebot.ferryqr.openin.OpenInModule
import kotlinx.coroutines.launch

/**
 * Asks again what decides where content can go each time the screen comes back: what is known of
 * the installed apps is let go, and the framework is asked about the module, since coming back from
 * LSPosed, or from an app that restarted, the scope may have changed, and an app may have been
 * installed or removed, or a default browser chosen, meanwhile. [alsoRead] runs on each of those
 * returns as well, after the installed apps are let go and alongside the framework's answer, for
 * what else the screen reads. Each screen that offers apps asks on its own return rather than one
 * observer asking for the whole process, since only those screens read the answer, and each needs
 * it as it comes back.
 */
@Composable
internal fun RefreshAppFactsOnResume(alsoRead: suspend () -> Unit = {}) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val read by rememberUpdatedState(alsoRead)
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            InstalledApps.invalidate()
            launch { OpenInModule.refresh() }
            read()
        }
    }
}

/**
 * What decides which apps a screen offers: [ready], the packages of the apps that take content
 * through the module, and [epoch], which moves on each time the screen comes back and what is known
 * of the installed apps is let go, since an app may have been installed or removed meanwhile.
 * Lists of apps keyed on both are read again whenever either changes.
 */
@Immutable
internal data class AppFacts(val ready: Set<String>, val epoch: Int)

/**
 * The [AppFacts] for a screen offering apps. The module's apps are read so that the screen draws
 * again once the framework reports the module, which may come after the screen first drew, as when
 * a shortcut opens a page before the scanner ever ran.
 */
@Composable
internal fun appFacts(): AppFacts {
    var epoch by remember { mutableIntStateOf(0) }
    RefreshAppFactsOnResume { epoch++ }
    val ready by OpenInModule.readyApps.collectAsState()
    return AppFacts(ready, epoch)
}
