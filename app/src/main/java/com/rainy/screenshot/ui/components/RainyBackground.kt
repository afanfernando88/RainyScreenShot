package com.rainy.screenshot.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import com.rainy.screenshot.ui.theme.CherryPinkDeep
import com.rainy.screenshot.ui.theme.CherryPinkLight
import com.rainy.screenshot.ui.theme.DarkBackground
import com.rainy.screenshot.ui.theme.DarkSurface

@Composable
fun RainyBackground(
    modifier: Modifier = Modifier,
    expressiveDynamic: Boolean = false,
    content: @Composable () -> Unit
) {
    val dark = isSystemInDarkTheme()
    val brush = when {
        expressiveDynamic -> Brush.verticalGradient(
            colors = listOf(
                MaterialTheme.colorScheme.background,
                MaterialTheme.colorScheme.surfaceContainerLow
            )
        )
        dark -> Brush.verticalGradient(
            colors = listOf(DarkBackground, DarkSurface)
        )
        else -> Brush.linearGradient(
            colors = listOf(CherryPinkLight, CherryPinkDeep)
        )
    }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(brush)
    ) {
        content()
    }
}
