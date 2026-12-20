@file:OptIn(ExperimentalLayoutApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imeAnimationTarget
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.unit.Density
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** How long what follows the keyboard waits for it to start going down before it goes on anyway. */
private const val LEAVING_TIMEOUT_MS = 300L

/** How long the focus waits for the keyboard to be down before it lets go anyway. */
private const val DOWN_TIMEOUT_MS = 1000L

/**
 * Puts the soft keyboard away without cutting its slide short. A Compose text field letting its
 * focus go asks the keyboard to restart its input, which cuts the keyboard off as it slides down, so
 * the keyboard is hidden while the field keeps its focus, and the focus goes only once the keyboard
 * is down. Every page puts its keyboard away through this, so none lets the focus go first.
 */
@Stable
internal class KeyboardAway(
    private val keyboard: SoftwareKeyboardController?,
    private val focus: FocusManager,
    private val ime: WindowInsets,
    private val imeTarget: WindowInsets,
    private val density: Density,
    private val scope: CoroutineScope,
) {
    private var going: Job? = null

    /** Whether the keyboard is on its way down with the focus held until it is. */
    var waiting by mutableStateOf(false)
        private set

    /**
     * Hides the keyboard and lets the focus go once it is down. [then] runs as soon as the keyboard
     * is on its way, or at once with no keyboard up: a window opened then, such as a sheet or a
     * menu, would take the focus from the page, and the keyboard would leave without the page
     * following it, while opened as the keyboard starts down, both move at once. A later call takes
     * the place of one still waiting, whose [then] is dropped.
     */
    fun putAway(then: () -> Unit = {}) {
        cancel()
        if (ime.getBottom(density) == 0) {
            then()
            focus.clearFocus()
            return
        }
        keyboard?.hide()
        waiting = true
        going = scope.launch {
            val _ = withTimeoutOrNull(LEAVING_TIMEOUT_MS) {
                snapshotFlow { imeTarget.getBottom(density) }.first { it == 0 }
            }
            then()
            val _ = withTimeoutOrNull(DOWN_TIMEOUT_MS) {
                snapshotFlow { ime.getBottom(density) }.first { it == 0 }
            }
            focus.clearFocus()
            going = null
            waiting = false
        }
    }

    /** Leaves the focus where it is, for a field that takes the keyboard back before it was down. */
    fun cancel() {
        going?.cancel()
        going = null
        waiting = false
    }
}

@Composable
internal fun rememberKeyboardAway(): KeyboardAway {
    val keyboard = LocalSoftwareKeyboardController.current
    val focus = LocalFocusManager.current
    val ime = WindowInsets.ime
    val imeTarget = WindowInsets.imeAnimationTarget
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    return remember(keyboard, focus, ime, imeTarget, density, scope) {
        KeyboardAway(keyboard, focus, ime, imeTarget, density, scope)
    }
}
