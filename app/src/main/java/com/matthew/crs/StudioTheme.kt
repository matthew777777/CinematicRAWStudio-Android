// SPDX-License-Identifier: GPL-3.0-or-later
package com.matthew.crs

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Light, dark, or whatever the system uses. Kept in the "appearance" preferences. */
enum class ThemeMode(val title: String) { System("Follow System"), Light("Light"), Dark("Dark") }

object AppTheme {
    private const val PREFS = "appearance"
    var mode by mutableStateOf(ThemeMode.System)
        private set

    fun load(context: Context) {
        val saved = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("theme", null)
        mode = ThemeMode.entries.firstOrNull { it.name == saved } ?: ThemeMode.System
    }

    fun set(context: Context, m: ThemeMode) {
        mode = m
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("theme", m.name).apply()
        applyToSystem(context)
    }

    /** Android 12+: the launch screen and the app's configuration follow the choice too. */
    fun applyToSystem(context: Context) {
        if (Build.VERSION.SDK_INT < 31) return
        val ui = context.getSystemService(UiModeManager::class.java) ?: return
        val night = when (mode) {
            ThemeMode.System -> UiModeManager.MODE_NIGHT_AUTO
            ThemeMode.Light -> UiModeManager.MODE_NIGHT_NO
            ThemeMode.Dark -> UiModeManager.MODE_NIGHT_YES
        }
        if (ui.nightMode != night) ui.setApplicationNightMode(night)
    }

    /** Dark outside Compose (window background, system bars). */
    fun isDark(context: Context): Boolean = when (mode) {
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
        ThemeMode.System -> context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }
}

// Palette shared with RawLens res/values/colors.xml: cozy dark + sea sand.
private val DarkColors = darkColorScheme(
        primary = Color(0xFFDDC08D), onPrimary = Color(0xFF241B0C),
        primaryContainer = Color(0xFF30291F), onPrimaryContainer = Color(0xFFDDC08D),
        secondary = Color(0xFFDDC08D), secondaryContainer = Color(0xFF30291F),
        onSecondaryContainer = Color(0xFFDDC08D),
        background = Color(0xFF070809), onBackground = Color(0xFFF7F8F4),
        surface = Color(0xFF121417), onSurface = Color(0xFFF7F8F4),
        surfaceVariant = Color(0xFF20242A), onSurfaceVariant = Color(0xFF9DA4A8),
        outline = Color(0xFF45494D), outlineVariant = Color(0xFF292D31),
        surfaceContainer = Color(0xFF121417), surfaceContainerHigh = Color(0xFF1B1F24),
        surfaceContainerHighest = Color(0xFF20242A), surfaceContainerLow = Color(0xFF0D0F11),
        error = Color(0xFFFF7A7A),
)

// The same sea-sand accent on warm paper, deep enough to read on white.
private val LightColors = lightColorScheme(
        primary = Color(0xFF7A5A1C), onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFF1E2C4), onPrimaryContainer = Color(0xFF2A1E07),
        secondary = Color(0xFF7A5A1C), secondaryContainer = Color(0xFFF1E2C4),
        onSecondaryContainer = Color(0xFF2A1E07),
        background = Color(0xFFF6F5F1), onBackground = Color(0xFF16181A),
        surface = Color(0xFFFBFAF7), onSurface = Color(0xFF16181A),
        surfaceVariant = Color(0xFFE6E4DE), onSurfaceVariant = Color(0xFF55595D),
        outline = Color(0xFF8A8E92), outlineVariant = Color(0xFFD2D0CA),
        surfaceContainer = Color(0xFFF0EEE9), surfaceContainerHigh = Color(0xFFEAE8E2),
        surfaceContainerHighest = Color(0xFFE4E2DC), surfaceContainerLow = Color(0xFFF4F3EF),
        error = Color(0xFFB3261E),
)

// Shapes follow RawLens drawables: chips 14 dp (control_chip), bottom panels
// 16 dp (control_panel), dialogs and cards 20 dp (quick_panel).
@Composable
fun StudioTheme(content: @Composable () -> Unit) {
    val base = Typography()
    val dark = when (AppTheme.mode) {
        ThemeMode.Light -> false
        ThemeMode.Dark -> true
        ThemeMode.System -> isSystemInDarkTheme()
    }
    MaterialTheme(colorScheme = if (dark) DarkColors else LightColors, shapes = Shapes(
        extraSmall = RoundedCornerShape(8.dp),
        small = RoundedCornerShape(14.dp),
        medium = RoundedCornerShape(16.dp),
        large = RoundedCornerShape(20.dp),
        extraLarge = RoundedCornerShape(20.dp),
    ), typography = base.copy(
        // RawLens small labels: bold, slightly spaced.
        labelSmall = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.4.sp),
        labelMedium = base.labelMedium.copy(letterSpacing = 0.3.sp),
    )) {
        // Text and icons outside any other Surface (the startup screen, for one)
        // take the theme's colour instead of Compose's default black.
        Surface(Modifier, color = MaterialTheme.colorScheme.background, contentColor = MaterialTheme.colorScheme.onBackground, content = content)
    }
}

/** Material's slider in the size of the grading controls: a 10 dp track and a slim [handle]. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun StudioSlider(value: Float, onValueChange: (Float) -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f, steps: Int = 0, onValueChangeFinished: (() -> Unit)? = null, handle: Dp = 36.dp) {
    val touches = remember { MutableInteractionSource() }
    val colors = SliderDefaults.colors(inactiveTrackColor = MaterialTheme.colorScheme.outline.copy(alpha = .5f))
    val state = remember(steps, valueRange) { SliderState(value, steps, valueRange) }
    state.value = value
    Slider(state, onValueChange, modifier, enabled, onValueChangeFinished, colors, touches,
        thumb = { SliderDefaults.Thumb(touches, colors = colors, enabled = enabled, thumbSize = DpSize(4.dp, handle)) },
        track = { SliderDefaults.Track(it, Modifier.height(10.dp), enabled, colors, drawStopIndicator = null) })
}
