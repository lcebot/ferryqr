package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.unit.dp

/**
 * A tile picked out of several, as the format picker and the image's code chooser offer them. M3 has
 * no selectable card, so the tile is a selectable [Surface] that takes the primary container and a
 * primary border while [selected], and its fill, content and border change together on the fast
 * effects spec.
 */
@Composable
fun SelectableTile(
    selected: Boolean,
    onClick: () -> Unit,
    shape: Shape,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val effects = MaterialTheme.motionScheme.fastEffectsSpec<Color>()
    val container by animateColorAsState(
        if (selected) colors.primaryContainer else colors.surfaceContainerHigh,
        effects,
        label = "tile-container",
    )
    val contentColor by animateColorAsState(
        if (selected) colors.onPrimaryContainer else colors.onSurface,
        effects,
        label = "tile-content",
    )
    // The border is always drawn and fades with the fill and the content on the same spec, so the
    // parts of the tile change together. It fades through the primary colour made clear, so no other
    // hue shows on the way.
    val borderColor by animateColorAsState(
        if (selected) colors.primary else colors.primary.copy(alpha = 0f),
        effects,
        label = "tile-border",
    )
    Surface(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        shape = shape,
        color = container,
        contentColor = contentColor,
        border = BorderStroke(2.dp, borderColor),
        modifier = modifier,
        content = content,
    )
}
