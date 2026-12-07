package com.khronos.semanticpickersearch.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

private val EmeraldDarkScheme = darkColorScheme(
    primary = Color(0xFF70DBBF),
    onPrimary = Color(0xFF00382C),
    primaryContainer = Color(0xFF005141),
    onPrimaryContainer = Color(0xFF8DF8DB),
    secondary = Color(0xFFFFD54F),
    onSecondary = Color(0xFF3E2E00),
    secondaryContainer = Color(0xFF324B45),
    onSecondaryContainer = Color(0xFFCDE8E0),
    tertiary = Color(0xFFA7CCE0),
    background = Color(0xFF0E1513),
    surface = Color(0xFF0E1513),
    surfaceVariant = Color(0xFF1A2320),
    surfaceContainerHigh = Color(0xFF212B28)
)

private val EmeraldLightScheme = lightColorScheme(
    primary = Color(0xFF006B57),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF8DF8DB),
    onPrimaryContainer = Color(0xFF002019),
    secondary = Color(0xFF4B635B),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFCDE8DF),
    onSecondaryContainer = Color(0xFF072019),
    background = Color(0xFFF5FBF8),
    surface = Color(0xFFF5FBF8),
    surfaceVariant = Color(0xFFDBE5E0)
)

@Composable
fun SemanticPickerTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    content: @Composable () -> Unit
) {
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val ctx = LocalContext.current
            if (darkTheme) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        }
        darkTheme -> EmeraldDarkScheme
        else -> EmeraldLightScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        content = content
    )
}
