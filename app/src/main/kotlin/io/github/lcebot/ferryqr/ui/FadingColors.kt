package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconToggleButtonColors
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color

/**
 * [colors] for an icon button that looks [enabled] or not, fading between the two. Material's buttons
 * take their disabled colours in one frame and give them back in another, which reads as a flicker
 * beside content that fades. The enabled and the disabled colours are both the one on its way, so it
 * does not matter which of them the button reads. [colors] are the ones to end at: colours already
 * animated would trail behind.
 */
@Composable
internal fun fading(colors: IconButtonColors, enabled: Boolean): IconButtonColors {
    val container = fading(if (enabled) colors.containerColor else colors.disabledContainerColor)
    val content = fading(if (enabled) colors.contentColor else colors.disabledContentColor)
    return colors.copy(container, content, disabledContainerColor = container, disabledContentColor = content)
}

/** The same for a toggle, whose checked colours stay as they are. */
@Composable
internal fun fading(colors: IconToggleButtonColors, enabled: Boolean): IconToggleButtonColors {
    val container = fading(if (enabled) colors.containerColor else colors.disabledContainerColor)
    val content = fading(if (enabled) colors.contentColor else colors.disabledContentColor)
    return colors.copy(container, content, disabledContainerColor = container, disabledContentColor = content)
}

@Composable
private fun fading(color: Color): Color {
    val shown by animateColorAsState(color, MaterialTheme.motionScheme.fastEffectsSpec(), label = "button-color")
    return shown
}
