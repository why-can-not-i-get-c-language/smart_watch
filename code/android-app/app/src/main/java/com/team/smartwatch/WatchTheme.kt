package com.team.smartwatch

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color

private val BlackTheme = darkColorScheme(
    primary = Color(0xFFB8F46E), onPrimary = Color(0xFF213708),
    primaryContainer = Color(0xFF243420), onPrimaryContainer = Color(0xFFF3F6FA),
    secondary = Color(0xFFA6D9FF), onSecondary = Color(0xFF093450),
    tertiary = Color(0xFFFFC278), onTertiary = Color(0xFF472800),
    background = Color.Black, onBackground = Color(0xFFF4F4F4),
    surface = Color(0xFF141414), onSurface = Color(0xFFF4F4F4),
    surfaceContainer = Color(0xFF1C1C1C), surfaceContainerHighest = Color(0xFF282828),
    onSurfaceVariant = Color(0xFFBBBBBB),
    outline = Color(0xFF999999), outlineVariant = Color(0xFF454545),
)

private val WhiteTheme = lightColorScheme(
    primary = Color(0xFF395F16), onPrimary = Color.White,
    primaryContainer = Color(0xFFE1EED5), onPrimaryContainer = Color(0xFF243614),
    secondary = Color(0xFF155C8A), onSecondary = Color.White,
    tertiary = Color(0xFF884600), onTertiary = Color.White,
    background = Color.White, onBackground = Color(0xFF191919),
    surface = Color(0xFFFAFAFA), onSurface = Color(0xFF191919),
    surfaceContainer = Color(0xFFF3F3F3), surfaceContainerHighest = Color(0xFFEBEBEB),
    onSurfaceVariant = Color(0xFF505050),
    outline = Color(0xFF727272), outlineVariant = Color(0xFFC9C9C9),
)

@Composable
internal fun WatchAppTheme(
    activity: ComponentActivity,
    content: @Composable (darkTheme: Boolean, onToggleTheme: () -> Unit) -> Unit,
) {
    val preferences = remember(activity) { activity.getSharedPreferences("watch_appearance", Context.MODE_PRIVATE) }
    var darkTheme by remember(preferences) { mutableStateOf(preferences.getBoolean("dark_theme", true)) }
    val toggleTheme = remember(preferences) {
        {
            darkTheme = !darkTheme
            preferences.edit().putBoolean("dark_theme", darkTheme).apply()
        }
    }
    val systemBarStyle = remember(darkTheme) {
        if (darkTheme) SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        else SystemBarStyle.light(android.graphics.Color.TRANSPARENT, 0xFF1C1C1C.toInt())
    }
    SideEffect {
        activity.enableEdgeToEdge(statusBarStyle = systemBarStyle, navigationBarStyle = systemBarStyle)
    }
    MaterialTheme(colorScheme = if (darkTheme) BlackTheme else WhiteTheme) {
        content(darkTheme, toggleTheme)
    }
}
