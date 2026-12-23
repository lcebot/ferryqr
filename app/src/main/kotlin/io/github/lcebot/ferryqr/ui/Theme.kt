@file:OptIn(ExperimentalMaterial3ExpressiveApi::class)

package io.github.lcebot.ferryqr.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle

/**
 * The app's theme, around the whole of each activity's content, with the icons on the activity's
 * system bars toned by what lies under them, as [ProvideBarTone] tones them. A [seeThrough] activity,
 * whose window shows another app under its bars, cannot see what lies there, so its bars keep the
 * theme's default.
 */
@Composable
fun FerryTheme(seeThrough: Boolean = false, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    // A wallpaper change recreates the activity and with it this context; nothing else changes the palette.
    val colors = remember(context, dark) {
        when {
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
            dark -> darkColorScheme()
            else -> expressiveLightColorScheme()
        }
    }
    MaterialExpressiveTheme(
        colorScheme = colors,
        motionScheme = MotionScheme.expressive(),
    ) {
        ProvideBarTone(seeThrough, content)
    }
}

/**
 * Figures of one width, for a number that changes while it is read, so the text around it keeps
 * still as the digits change. The font feature keeps the theme's own typeface, where a monospace
 * family would set the number apart from the text around it.
 */
fun TextStyle.withTabularFigures(): TextStyle = copy(fontFeatureSettings = "tnum")
