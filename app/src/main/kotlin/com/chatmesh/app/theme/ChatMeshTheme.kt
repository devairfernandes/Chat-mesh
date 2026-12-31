package com.chatmesh.app.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat

private val LightColors = lightColorScheme(
    primary = Color(0xFF0F6B5D),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFBCEEE2),
    onPrimaryContainer = Color(0xFF00201A),
    secondary = Color(0xFF4A635D),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE8E0),
    onSecondaryContainer = Color(0xFF06201B),
    background = Color(0xFFF6FAF9),
    onBackground = Color(0xFF141D1B),
    surface = Color(0xFFF6FAF9),
    onSurface = Color(0xFF141D1B),
    surfaceVariant = Color(0xFFE0EAE7),
    onSurfaceVariant = Color(0xFF3F4E4A)
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF8CD5C6),
    onPrimary = Color(0xFF00372F),
    primaryContainer = Color(0xFF0F4C42),
    onPrimaryContainer = Color(0xFFC7F3E9),
    secondary = Color(0xFFB1CCC4),
    onSecondary = Color(0xFF1D352F),
    secondaryContainer = Color(0xFF283A36),
    onSecondaryContainer = Color(0xFFD0EBE4),
    background = Color(0xFF0F1514),
    onBackground = Color(0xFFE1EAE8),
    surface = Color(0xFF0F1514),
    onSurface = Color(0xFFE1EAE8),
    surfaceVariant = Color(0xFF1D2725),
    onSurfaceVariant = Color(0xFFB2C1BD)
)

@Composable
fun ChatMeshTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val insetsController = WindowCompat.getInsetsController(window, view)
            insetsController.isAppearanceLightStatusBars = !darkTheme
            insetsController.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
