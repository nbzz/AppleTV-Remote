package dev.atvremote.app

import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp

/** Fit the original image without letting a poster crowd the pad or a still crowd the title. */
internal fun artworkSize(width: Int, height: Int): DpSize {
    val ratio = width.toFloat() / height
    val maxWidth = if (width < height) 76f else 112f
    val maxHeight = if (width < height) 96f else 76f
    val displayHeight = minOf(maxHeight, maxWidth / ratio)
    return DpSize((displayHeight * ratio).dp, displayHeight.dp)
}
