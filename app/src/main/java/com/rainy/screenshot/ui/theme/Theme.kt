package com.rainy.screenshot.ui.theme

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat

private val LightColors = lightColorScheme(
    primary = StrawberryPink,
    onPrimary = PureWhite,
    primaryContainer = StrawberryPinkSoft,
    onPrimaryContainer = InkWarm,
    secondary = StrawberryPinkDark,
    onSecondary = PureWhite,
    secondaryContainer = Color(0xFFFFE4EC),
    onSecondaryContainer = InkWarm,
    tertiary = StatusGreen,
    onTertiary = PureWhite,
    background = CherryPinkLight,
    onBackground = InkWarm,
    surface = PureWhite,
    onSurface = InkWarm,
    surfaceVariant = SnowWhite,
    onSurfaceVariant = InkMuted,
    outline = InkOutline,
    outlineVariant = Color(0xFFEFE0E5),
    error = StatusRed,
    onError = PureWhite
)

private val DarkColors = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkBackground,
    primaryContainer = StrawberryPinkDark,
    onPrimaryContainer = PureWhite,
    secondary = StrawberryPink,
    onSecondary = DarkBackground,
    secondaryContainer = Color(0xFF4A2E3A),
    onSecondaryContainer = DarkOnSurface,
    tertiary = StatusGreen,
    onTertiary = DarkBackground,
    background = DarkBackground,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = Color(0xFF352329),
    onSurfaceVariant = Color(0xFFC9B8BE),
    outline = Color(0xFF4D3A42),
    outlineVariant = Color(0xFF3A2A30),
    error = Color(0xFFFF6B8E),
    onError = PureWhite
)

private val ExpressiveShapes = Shapes(
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(20.dp),
    large = RoundedCornerShape(28.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

@Composable
fun RainyScreenShotTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    expressiveDynamic: Boolean = false,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val colorScheme = when {
        expressiveDynamic && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> DarkColors
        else -> LightColors
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            @Suppress("DEPRECATION")
            window.statusBarColor = colorScheme.background.toArgb()
            WindowCompat.getInsetsController(window, view)
                .isAppearanceLightStatusBars = !darkTheme
        }
    }

    MaterialTheme(
        colorScheme = colorScheme,
        typography = RainyTypography,
        shapes = if (expressiveDynamic) ExpressiveShapes else MaterialTheme.shapes,
        content = content
    )
}
