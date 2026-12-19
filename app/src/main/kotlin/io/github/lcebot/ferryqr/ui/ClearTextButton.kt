@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Transition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import io.github.lcebot.ferryqr.R

/** The button at the end of a text field that clears [field]. */
@Composable
internal fun ClearTextButton(field: TextFieldState) {
    val haptics = rememberHaptics()
    IconButton(onClick = { haptics.tap(); field.clearText() }, shapes = IconButtonDefaults.shapes()) {
        Icon(painterResource(R.drawable.ic_close), stringResource(R.string.clear_text))
    }
}

/**
 * [ClearTextButton] for [field], shown while this transition's state says the field holds text: it
 * fades and grows in with the first character and goes the same way as the text is cleared, on the
 * fast springs, as a small part of the field.
 */
@Composable
internal fun Transition<Boolean>.ArrivingClearButton(field: TextFieldState) {
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    val scale = MaterialTheme.motionScheme.fastSpatialSpec<Float>()
    AnimatedVisibility(
        visible = { it },
        enter = fadeIn(fade) + scaleIn(scale),
        exit = fadeOut(fade) + scaleOut(scale),
    ) {
        ClearTextButton(field)
    }
}
