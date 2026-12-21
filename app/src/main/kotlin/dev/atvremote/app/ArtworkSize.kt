package dev.atvremote.app

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

// The controls inset their faces from the touch area on both sides.
internal val mediaControlInset = 4.dp
internal val mediaColumnGap = 14.dp

/** Move controls below the metadata if either the text or 48 dp targets would be squeezed. */
internal fun inlineArtworkWidth(contentWidth: Dp, buttonCount: Int, fontScale: Float): Dp? {
    if (buttonCount == 0) return null
    val controlsWidth = maxOf(48.dp * buttonCount, 168.dp * fontScale.coerceAtLeast(1f))
    val available = contentWidth - mediaColumnGap - (controlsWidth - mediaControlInset * 2)
    return available.coerceAtMost(100.dp).takeIf { it >= 76.dp }
}

/** With controls beside the artwork, a 2:3 poster spans the full stack of text and controls. */
internal fun artworkSize(width: Int, height: Int, inlineWidth: Dp? = null): DpSize {
    val ratio = width.toFloat() / height
    val maxWidth = inlineWidth?.value ?: if (width < height) 76f else 112f
    val maxHeight = if (inlineWidth != null) 150f else if (width < height) 96f else 76f
    val displayHeight = minOf(maxHeight, maxWidth / ratio)
    return DpSize((displayHeight * ratio).dp, displayHeight.dp)
}
