package dev.atvremote.app

import dev.atvremote.protocol.mrp.NowPlaying

internal data class MediaLabels(
    val title: String?,
    val detail: String?,
    val episodeNumber: String? = null,
) {
    // System media controls have only one line for the secondary information.
    val subtitle: String?
        get() = if (episodeNumber == null) detail else listOfNotNull(episodeNumber, detail).joinToString(" · ")
}

// Infuse can report the episode number twice when there is no episode name.
private val episodeTitle = Regex(
    """^(.+?)\s+[-–—]\s+第\s*(\d+)\s*季\s*[·∙•]\s*第\s*(\d+)\s*集(?:\s+[-–—]\s+(.+))?$"""
)

internal fun NowPlaying.mediaLabels(): MediaLabels {
    val name = title?.trim()?.takeIf { it.isNotEmpty() }
    val artistName = artist?.trim()?.takeIf { it.isNotEmpty() && it != name }
    val match = name?.let(episodeTitle::matchEntire) ?: return MediaLabels(name, artistName)
    val (series, season, episode, suffix) = match.destructured
    val number = "第 $season 季 · 第 $episode 集"
    val episodeName = suffix.trim().takeUnless {
        it.isEmpty() || it.replace(" ", "") == "第${episode}集"
    }
    return MediaLabels(series, episodeName, number)
}
