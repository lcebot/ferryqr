/*
 * Material's DropdownMenuPopup, from androidx.compose.material3, with one change: the popup stays
 * while its open and close animation runs, not only while the menu is open or has finished
 * opening. Material's keeps it while the menu is expanded or its transition has reached expanded,
 * so a menu closed before it has finished opening, as an entry's is when the long press that opened
 * it turns into a drag, would lose its popup at once; the transition, torn down with it, then reports
 * the menu expanded, and a new popup window opens a frame or two later only to fade out, so the menu
 * vanishes and comes back before it closes. Here it fades out from where it is. The scale and alpha
 * targets are Material's. Once Material's keeps its popup while the transition runs, this file goes
 * and the menus use DropdownMenuPopup again.
 *
 * Copyright 2025 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.rememberTransition
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DropdownMenuPopupPositionProvider
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorPosition
import androidx.compose.material3.MenuDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties

private const val EXPANDED_SCALE = 1f
private const val CLOSED_SCALE = 0.8f
private const val EXPANDED_ALPHA = 1f
private const val CLOSED_ALPHA = 0f

/** Material's DropdownMenuPopup, its popup kept while its transition runs, as this file's notice tells. */
@Composable
internal fun MenuPopup(
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    popupPositionProvider: DropdownMenuPopupPositionProvider =
        MenuDefaults.rememberDropdownMenuPopupPositionProvider(MenuAnchorPosition.Below),
    properties: PopupProperties = MenuDefaults.DefaultMenuProperties,
    content: @Composable ColumnScope.() -> Unit,
) {
    val expandedState = remember { MutableTransitionState(false) }
    expandedState.targetState = expanded
    if (expandedState.currentState || expandedState.targetState || !expandedState.isIdle) {
        Popup(
            popupPositionProvider = popupPositionProvider,
            onDismissRequest = onDismissRequest,
            properties = properties,
        ) {
            MenuPopupContent(expandedState, { popupPositionProvider.transformOrigin }, content)
        }
    }
}

@Composable
private fun MenuPopupContent(
    expandedState: MutableTransitionState<Boolean>,
    transformOrigin: () -> TransformOrigin,
    content: @Composable ColumnScope.() -> Unit,
) {
    val transition = rememberTransition(expandedState, "DropDownMenu")
    val motion = MaterialTheme.motionScheme
    val scale by transition.animateFloat(transitionSpec = { motion.fastSpatialSpec() }) { expanded ->
        if (expanded) EXPANDED_SCALE else CLOSED_SCALE
    }
    val alpha by transition.animateFloat(transitionSpec = { motion.fastEffectsSpec() }) { expanded ->
        if (expanded) EXPANDED_ALPHA else CLOSED_ALPHA
    }
    Column(
        modifier = Modifier.width(IntrinsicSize.Max).graphicsLayer {
            scaleX = scale
            scaleY = scale
            this.alpha = alpha
            this.transformOrigin = transformOrigin()
        },
        content = content,
    )
}
