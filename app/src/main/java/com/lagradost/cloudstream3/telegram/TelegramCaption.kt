package com.lagradost.cloudstream3.telegram

import com.lagradost.cloudstream3.isEpisodeBased
import com.lagradost.cloudstream3.ui.result.ResultEpisode

/** Keep provider identifiers unchanged for link resolution. Only the Telegram label is editable. */
internal object TelegramCaption {
    private fun String.shortened(limit: Int): String =
        take(limit).dropLastWhile { it.isHighSurrogate() }.trim()

    fun title(fallback: String, episode: ResultEpisode?): String {
        val show = episode?.headerName?.trim().orEmpty().ifEmpty { fallback.trim() }
        if (episode == null || !episode.tvType.isEpisodeBased()) return show
        val number = episode.season?.let { "S" + it + "E" } ?: "E"
        val name = episode.name?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals(show, ignoreCase = true)
        }
        return listOfNotNull(show, number + episode.episode, name).joinToString(" · ")
    }

    private val ending = Regex("""(?i)(?:\s*·\s*|\s+)\d{2,5}p$""")

    fun knownHeight(height: Int): Boolean = height in 100..16384 &&
        height != com.lagradost.cloudstream3.utils.Qualities.Unknown.value

    fun withQuality(title: String, height: Int, maxLength: Int = 900): String {
        if (!knownHeight(height)) return title.shortened(maxLength)
        val suffix = " · " + height + "p"
        return title.trim().replace(ending, "").shortened(maxLength - suffix.length).trimEnd() + suffix
    }

    fun format(title: String, provider: String?, alias: String, showSource: Boolean): String {
        val source = provider?.trim().orEmpty()
        val label = if (showSource && source.isNotBlank())
            alias.trim().ifEmpty { source }.shortened(100) else ""
        val suffix = if (label.isEmpty() || title.trim().equals(label, true)) "" else "\n" + label
        return title.trim().ifEmpty { "CloudStream" }.shortened(1024 - suffix.length) + suffix
    }
}
