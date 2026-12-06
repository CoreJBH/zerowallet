package com.corejbh.zerowallet.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

/**
 * Midnight navy glass: a deep navy canvas that falls from [CanvasTop] to [CanvasBottom] under
 * two soft cobalt auras, cards of translucent navy glass with a hairline border and an ice rim,
 * and cobalt gradient actions.
 *
 * Every colour the wallet draws goes through this file. A screen never names a hex value of its
 * own, so the whole look can move in one place - and a change here cannot leave one sheet on
 * the old palette.
 */
object Pal {
    /** Top of the page canvas. */
    val CanvasTop = Color(0xFF050B1D)

    /** Bottom of the page canvas. */
    val CanvasBottom = Color(0xFF081433)

    /** Canvas base for the places a gradient cannot be drawn (a system sheet's container). */
    val Background = CanvasTop

    /** Top of a glass card. */
    val GlassTop = Color(0xFF10214E)

    /** Bottom of a glass card. */
    val GlassBottom = Color(0xFF091330)

    /** Hairline around a glass card, a tile, a field or a chip. */
    val Border = Color(0xFF234382)

    /** Top of an inner tile or a row inside a card. */
    val TileTop = Color(0xFF0B1738)

    /** Bottom of an inner tile or a row inside a card. */
    val TileBottom = Color(0xFF071028)

    /** Resting surface: tiles, fields, the circle behind a glyph. */
    val Surface = TileTop

    /** Raised surface: chips, selected rows, a sheet's close button. */
    val SurfaceElevated = GlassTop

    val TextPrimary = Color(0xFFF1F5FF)
    val TextSecondary = Color(0xFF93A8D6)
    val TextTertiary = Color(0xFF6380B8)

    /** Royal blue for primary actions and active highlights. */
    val Accent = Color(0xFF3B82F6)

    /** Cobalt for accents on top of the accent: focus rings, dots, links. */
    val AccentBright = Color(0xFF60A5FA)

    /** Ice blue: the light end of an action gradient and the rim of a card. */
    val AccentIce = Color(0xFF93C5FD)

    /** The dark end of an action gradient. */
    val AccentDeep = Color(0xFF2563EB)

    /** The bolt icon's light end. */
    val Ice = Color(0xFFE0F2FE)

    val Positive = Color(0xFF4ADE80)
    val Warning = Color(0xFFFBBF24)
    val Danger = Color(0xFFFF7A7A)

    /** Type on top of the cobalt action gradient: the canvas navy, for contrast. */
    val OnAccent = Color(0xFF050B1D)
}

/**
 * The gradients the wallet draws. Kept together so a card, a tile and an action cannot drift
 * apart, and so the shapes stay brushes rather than colours that happen to look close.
 */
object Grad {
    /** The page: a vertical fall from [Pal.CanvasTop] to [Pal.CanvasBottom]. */
    val canvas = Brush.verticalGradient(listOf(Pal.CanvasTop, Pal.CanvasBottom))

    /** A glass card. */
    fun glass() = Brush.verticalGradient(listOf(Pal.GlassTop, Pal.GlassBottom))

    /** An inner tile or row. */
    fun tile() = Brush.verticalGradient(listOf(Pal.TileTop, Pal.TileBottom))

    /** A raised chip or a selected row. */
    fun raised() = Brush.verticalGradient(listOf(Pal.SurfaceElevated, Pal.GlassTop))

    /** The primary action: cobalt, light on the left, deep on the right. */
    fun action() = Brush.horizontalGradient(listOf(Pal.AccentBright, Pal.AccentDeep))

    /** A progress or capacity bar: ice into cobalt. */
    fun bar() = Brush.horizontalGradient(listOf(Pal.AccentIce, Pal.AccentDeep))

    /** The bolt the app is named after: ice at the top, cobalt at the foot. */
    fun bolt() = Brush.verticalGradient(listOf(Pal.Ice, Pal.AccentDeep))

    /** A card's top edge: ice in the middle, invisible at the corners. */
    fun rim() = Brush.horizontalGradient(
        listOf(
            Pal.AccentIce.copy(alpha = 0f),
            Pal.AccentIce.copy(alpha = 0.55f),
            Pal.AccentIce.copy(alpha = 0f)
        )
    )

    /** Nothing at all, for the unselected half of a control that still has to be a brush. */
    fun clear() = Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent))
}

/**
 * The page canvas: the navy fall plus the three auras that keep it from reading as a flat
 * rectangle. No grid, no scanline - the depth comes from light alone.
 *
 * Drawn behind the content of whatever it is applied to, so a scrolling list keeps the same
 * field under it and a resumed screen does not need to recompose to get its background back.
 */
fun Modifier.navyCanvas(): Modifier = drawBehind {
    drawRect(Grad.canvas)
    drawRect(
        Brush.radialGradient(
            colors = listOf(Pal.Accent.copy(alpha = 0.16f), Pal.Accent.copy(alpha = 0f)),
            center = Offset(size.width * 0.16f, size.height * 0.04f),
            radius = size.width * 0.95f
        )
    )
    drawRect(
        Brush.radialGradient(
            colors = listOf(Pal.AccentBright.copy(alpha = 0.10f), Pal.AccentBright.copy(alpha = 0f)),
            center = Offset(size.width * 0.90f, size.height * 0.44f),
            radius = size.width * 0.80f
        )
    )
    drawRect(
        Brush.radialGradient(
            colors = listOf(Pal.AccentDeep.copy(alpha = 0.14f), Pal.AccentDeep.copy(alpha = 0f)),
            center = Offset(size.width * 0.40f, size.height),
            radius = size.width * 0.95f
        )
    )
}

private val DarkScheme = darkColorScheme(
    primary = Pal.Accent,
    onPrimary = Pal.OnAccent,
    primaryContainer = Pal.SurfaceElevated,
    onPrimaryContainer = Pal.TextPrimary,
    secondary = Pal.AccentBright,
    onSecondary = Pal.Background,
    secondaryContainer = Pal.SurfaceElevated,
    onSecondaryContainer = Pal.TextPrimary,
    tertiary = Pal.TextSecondary,
    onTertiary = Pal.Background,
    background = Pal.Background,
    onBackground = Pal.TextPrimary,
    surface = Pal.Surface,
    onSurface = Pal.TextPrimary,
    surfaceVariant = Pal.SurfaceElevated,
    onSurfaceVariant = Pal.TextSecondary,
    outline = Pal.Border,
    outlineVariant = Pal.Border,
    error = Pal.Danger,
    onError = Pal.Background
)

@Composable
fun PureWalletTheme(content: @Composable () -> Unit) {
    // The wallet is always dark; the system setting is intentionally ignored.
    @Suppress("UNUSED_VARIABLE")
    val dark = isSystemInDarkTheme()
    MaterialTheme(colorScheme = DarkScheme, content = content)
}
