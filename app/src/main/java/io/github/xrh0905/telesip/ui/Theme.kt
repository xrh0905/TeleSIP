package io.github.xrh0905.telesip.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.xrh0905.telesip.R

private val Light = lightColorScheme(
    primary = Color(0xFF006B60),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFCDF4E9),
    onPrimaryContainer = Color(0xFF004F46),
    secondary = Color(0xFF41655E),
    onSecondary = Color.White,
    secondaryContainer = Color(0xFFDBECE7),
    onSecondaryContainer = Color(0xFF163C35),
    tertiary = Color(0xFF815306),
    tertiaryContainer = Color(0xFFFFEDC9),
    onTertiaryContainer = Color(0xFF63400B),
    background = Color(0xFFF3F7F6),
    onBackground = Color(0xFF142321),
    surface = Color.White,
    onSurface = Color(0xFF142321),
    surfaceVariant = Color(0xFFE4ECEA),
    onSurfaceVariant = Color(0xFF506260),
    surfaceContainer = Color(0xFFE9F0EE),
    surfaceContainerLow = Color(0xFFF6FAF9),
    surfaceContainerHigh = Color(0xFFE7F0ED),
    surfaceContainerHighest = Color(0xFFE1EBE9),
    outline = Color(0xFF667B77),
    outlineVariant = Color(0xFFD3E0DD),
)

private val Dark = darkColorScheme(
    primary = Color(0xFF73E0C8),
    onPrimary = Color(0xFF00382F),
    primaryContainer = Color(0xFF104B42),
    onPrimaryContainer = Color(0xFFACF4DE),
    secondary = Color(0xFFA5CEC4),
    onSecondary = Color(0xFF153C35),
    secondaryContainer = Color(0xFF284A44),
    onSecondaryContainer = Color(0xFFD8F2EA),
    tertiary = Color(0xFFFFD28D),
    tertiaryContainer = Color(0xFF51380F),
    onTertiaryContainer = Color(0xFFFFE5B9),
    background = Color(0xFF0E1717),
    onBackground = Color(0xFFE5F2EF),
    surface = Color(0xFF192624),
    onSurface = Color(0xFFE5F2EF),
    surfaceVariant = Color(0xFF263734),
    onSurfaceVariant = Color(0xFFAEC3BE),
    surfaceContainer = Color(0xFF182623),
    surfaceContainerLow = Color(0xFF14201F),
    surfaceContainerHigh = Color(0xFF223430),
    surfaceContainerHighest = Color(0xFF2B3E3A),
    outline = Color(0xFF889F99),
    outlineVariant = Color(0xFF334A45),
)

@Composable
internal fun TeleSipTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
}

@Composable
internal fun Glyph(
    @DrawableRes image: Int,
    description: String? = null,
    size: Dp = 24.dp,
    tint: Color = androidx.compose.material3.LocalContentColor.current,
) {
    Icon(painterResource(image), description, Modifier.size(size), tint)
}

@Composable
internal fun PageHeader(
    title: String,
    onBack: () -> Unit,
    actions: @Composable RowScope.() -> Unit = {},
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(end = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(onClick = onBack) {
            Glyph(R.drawable.ic_back, stringResource(R.string.back))
        }
        Text(
            title,
            Modifier.weight(1f),
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        actions()
    }
}
