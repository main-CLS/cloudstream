package com.lagradost.cloudstream3.syncproviders

import com.lagradost.cloudstream3.ui.WatchType
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.StringReader
import java.util.zip.GZIPInputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler

/** Manual transfers only. No passwords, playback URLs, cookies or account tokens. */
internal object WatchlistFiles {
    private const val MAX_BYTES = 8 * 1024 * 1024
    private val statuses = mapOf(
        WatchType.WATCHING to "Watching",
        WatchType.COMPLETED to "Completed",
        WatchType.ONHOLD to "On-Hold",
        WatchType.DROPPED to "Dropped",
        WatchType.PLANTOWATCH to "Plan to Watch"
    )

    data class Entry(
        val title: String,
        val state: WatchType,
        val mal: Int?,
        val episodes: Int = 0,
        val type: String = "anime",
        val year: Int? = null,
        val simkl: Int? = null,
        val tmdb: Int? = null,
        val imdb: String? = null,
        val season: Int? = null,
        val episode: Int? = null
    )

    // Newest bookmark wins when multiple extensions offer the same show.
    fun eligible(entries: List<Entry>, csv: Boolean): List<Entry> = entries.filter {
        it.state in statuses && it.title.isNotBlank() && (it.mal != null || csv)
    }.distinctBy {
        when {
            it.mal != null -> "mal/" + it.mal
            it.simkl != null -> "simkl/" + it.simkl
            it.imdb != null -> it.imdb
            it.tmdb != null -> it.type + "/" + it.tmdb
            else -> listOf(it.type, it.title, it.year)
        }
    }

    private fun titleXml(title: String) = title.filter { it >= ' ' && it < '\uFFFE' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun xml(rows: List<Entry>): String = buildString {
        appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
        appendLine("<myanimelist><myinfo><user_export_type>1</user_export_type>")
        append("<user_total_anime>").append(rows.size).appendLine("</user_total_anime></myinfo>")
        rows.forEach {
            appendLine("<anime>")
            append("<series_animedb_id>").append(requireNotNull(it.mal)).appendLine("</series_animedb_id>")
            append("<series_title>").append(titleXml(it.title)).appendLine("</series_title>")
            append("<my_status>").append(statuses.getValue(it.state)).appendLine("</my_status>")
            append("<my_watched_episodes>").append(it.episodes).appendLine("</my_watched_episodes>")
            appendLine("<my_start_date>0000-00-00</my_start_date><my_finish_date>0000-00-00</my_finish_date>")
            appendLine("<my_score>0</my_score><my_rewatching>0</my_rewatching>")
            // Add missing titles by default. A local bookmark has no authoritative remote score.
            appendLine("<update_on_import>0</update_on_import></anime>")
        }
        appendLine("</myanimelist>")
    }

    fun csv(rows: List<Entry>): String = buildString {
        appendLine("Type,SIMKL_ID,TMDB_ID,IMDB_ID,MAL_ID,Title,Year,Watchlist,LastEpWatched")
        for (row in rows) {
            val title = row.title.replace('\r', ' ').replace('\n', ' ').trim()
                .replace("\"", "\"\"").let { if (it.firstOrNull() in listOf('=', '+', '-', '@')) "'$it" else it }
            val last = if (row.type != "movie" && row.episode != null && row.season != null)
                "S" + row.season.toString().padStart(2, '0') + "E" + row.episode.toString().padStart(2, '0')
            else null
            val status = statuses.getValue(row.state).lowercase().replace('-', ' ')
            appendLine(listOf(row.type, row.simkl, row.tmdb, row.imdb, row.mal, "\"$title\"",
                row.year, status, last).joinToString(",") { it?.toString().orEmpty() })
        }
    }

    fun read(input: InputStream): List<Entry> {
        val stream = input.buffered()
        stream.mark(2)
        val gzip = stream.read() == 0x1f && stream.read() == 0x8b
        stream.reset()
        val xml = (if (gzip) GZIPInputStream(stream) else stream).use { source ->
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(16384)
            while (true) {
                val count = source.read(buffer)
                if (count < 0) break
                require(bytes.size() + count <= MAX_BYTES)
                bytes.write(buffer, 0, count)
            }
            bytes.toString("UTF-8").removePrefix("\uFEFF")
        }
        // Parse only this decoded string. No DTD, network or local entity resolution.
        require(!xml.contains("<!DOCTYPE", ignoreCase = true) && '\u0000' !in xml)
        val rows = linkedMapOf<Int, Entry>()
        val handler = object : DefaultHandler() {
            private var depth = 0
            private var anime = false
            private val fields = mutableMapOf<String, String>()
            private val text = StringBuilder()

            override fun resolveEntity(publicId: String?, systemId: String?): InputSource =
                throw IllegalArgumentException("External entity")

            override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
                depth++
                require(depth <= 16)
                if (depth == 1) require(qName == "myanimelist")
                if (depth == 2) {
                    anime = qName == "anime"
                    fields.clear()
                }
                text.setLength(0)
            }

            override fun characters(ch: CharArray, start: Int, length: Int) {
                if (anime && depth == 3 && text.length < 2048) text.append(ch, start, minOf(2048, length))
            }

            override fun endElement(uri: String, localName: String, qName: String) {
                if (anime && depth == 3) fields[qName] = text.toString().trim()
                if (anime && depth == 2) {
                    val id = fields["series_animedb_id"]?.toIntOrNull()
                    val title = fields["series_title"].orEmpty()
                    val state = statuses.entries.find { it.value.equals(fields["my_status"], true) }?.key
                    val count = (fields["my_watched_episodes"] ?: "0").toIntOrNull()
                    if (id != null && id > 0 && title.isNotBlank() && title.length <= 1024 &&
                        state != null && count != null && count in 0..999999) {
                        val entry = Entry(title, state, id, count)
                        if ((rows[id]?.episodes ?: -1) <= count) rows[id] = entry
                    }
                    anime = false
                }
                depth--
            }
        }
        SAXParserFactory.newInstance().newSAXParser().parse(InputSource(StringReader(xml)), handler)
        require(rows.isNotEmpty())
        return rows.values.toList()
    }
}
