package io.github.alexliz.mediaorganiser.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val Light = lightColorScheme(
    primary = Color(0xFF1F5F5B), onPrimary = Color.White,
    primaryContainer = Color(0xFFBCECE6), onPrimaryContainer = Color(0xFF00201E),
    secondary = Color(0xFF4A6360), secondaryContainer = Color(0xFFCCE8E4), onSecondaryContainer = Color(0xFF05201D),
)
private val Dark = darkColorScheme(
    primary = Color(0xFF9FD0CA), onPrimary = Color(0xFF003734),
    primaryContainer = Color(0xFF1F5F5B), onPrimaryContainer = Color(0xFFBCECE6),
    secondary = Color(0xFFB1CCC8), secondaryContainer = Color(0xFF334B48), onSecondaryContainer = Color(0xFFCCE8E4),
)

@Composable
fun MediaOrganiserTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
