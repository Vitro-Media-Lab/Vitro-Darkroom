package com.vitromedialab.dtdarkroom.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/*
 * Strictly neutral greys (R = G = B everywhere) so nothing around the image
 * biases colour judgement. No accent hue: "active" is shown with lightness.
 */
object Dt {
    val surround = Color(0xFF262626)     // around the image
    val panel = Color(0xFF1C1C1C)        // module panel, bars
    val panelRaised = Color(0xFF242424)  // section headers
    val track = Color(0xFF333333)        // slider track
    val fill = Color(0xFF5E5E5E)         // slider fill
    val fillActive = Color(0xFF7A7A7A)   // slider fill while dragging
    val line = Color(0xFF3A3A3A)
    val text = Color(0xFFD4D4D4)
    val textDim = Color(0xFF8C8C8C)
    val textFaint = Color(0xFF5C5C5C)
    val on = Color(0xFFE6E6E6)           // enabled indicator
    val off = Color(0xFF4A4A4A)
    val bar = Color(0xFF181818)          // top bar and the system bar areas around it
    val divider = Color(0xFF303030)      // hairline between the image frame and the panels
    val scrim = Color(0xD9181818)        // status chips over the image
}

private val scheme = darkColorScheme(
    primary = Color(0xFFBDBDBD), onPrimary = Color(0xFF111111),
    secondary = Color(0xFF9E9E9E), onSecondary = Color(0xFF111111),
    background = Dt.surround, onBackground = Dt.text,
    surface = Dt.panel, onSurface = Dt.text,
    surfaceVariant = Dt.panelRaised, onSurfaceVariant = Dt.textDim,
    surfaceContainer = Dt.panel, surfaceContainerHigh = Dt.panelRaised,
    outline = Dt.line, outlineVariant = Dt.line,
)

@Composable
fun DtTheme(content: @Composable () -> Unit) = MaterialTheme(colorScheme = scheme, content = content)
