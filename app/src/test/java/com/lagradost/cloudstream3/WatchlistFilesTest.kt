package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.syncproviders.WatchlistFiles
import com.lagradost.cloudstream3.syncproviders.WatchlistFiles.Entry
import com.lagradost.cloudstream3.ui.WatchType
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class WatchlistFilesTest {
    private val title = "A & B <ep> \"東京\" 🌠"
    private val sample = Entry(title, WatchType.ONHOLD, 123, 4)

    @Test fun xmlRoundTripEveryStatus() {
        val rows = WatchType.entries.filterNot { it == WatchType.NONE }.mapIndexed { i, state ->
            sample.copy(mal = 100 + i, state = state)
        }
        val xml = WatchlistFiles.xml(rows)
        assertTrue(xml.contains("A &amp; B &lt;ep&gt;"))
        assertTrue(xml.contains("<update_on_import>0</update_on_import>"))
        assertEquals(rows, WatchlistFiles.read(xml.byteInputStream()))
    }

    @Test fun readsGzipCdataAndRetainsHighestProgress() {
        val xml = WatchlistFiles.xml(listOf(sample, sample.copy(episodes = 1)))
            .replace("A &amp; B &lt;ep&gt;", "<![CDATA[A & B <ep>]]>")
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { it.write(("\uFEFF" + xml).toByteArray()) }
        assertEquals(listOf(sample), WatchlistFiles.read(buffer.toByteArray().inputStream()))
    }

    @Test fun blocksInvalidXmlAndDecompressionBombs() {
        val bad = listOf("<mal/>", "<myanimelist/>", "<myanimelist>",
            "<!DOCTYPE xml [<!ENTITY foo SYSTEM 'file:///foo'>]><myanimelist/>",
            WatchlistFiles.xml(listOf(sample.copy(mal = -1))),
            WatchlistFiles.xml(listOf(sample.copy(episodes = -5))))
        bad.forEach { assertTrue(runCatching { WatchlistFiles.read(it.byteInputStream()) }.isFailure) }
        val buffer = ByteArrayOutputStream()
        GZIPOutputStream(buffer).use { out ->
            val block = ByteArray(16384) { 32.toByte() }
            repeat(513) { out.write(block) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            WatchlistFiles.read(buffer.toByteArray().inputStream())
        }
    }

    @Test fun eligibleRowsExcludeDuplicatesAndMissingMalOnlyForXml() {
        val movie = Entry("Movie", WatchType.COMPLETED, null, type = "movie", imdb = "tt1234567")
        val rows = listOf(sample, sample.copy(title = "Second extension"), movie,
            movie.copy(title = "Alternative title"), sample.copy(mal = 3, state = WatchType.NONE))
        assertEquals(listOf(sample), WatchlistFiles.eligible(rows, false))
        assertEquals(listOf(sample, movie), WatchlistFiles.eligible(rows, true))
    }

    @Test fun simklFormattingDoesNotIntroduceExtraColumnsOrFormulas() {
        val row = sample.copy(title = "=1,\"quoted\"\nTitle", episode = 4, season = 2)
        val csv = WatchlistFiles.csv(listOf(row)).trim().lines()
        assertEquals(2, csv.size)
        assertEquals("anime,,,,123,\"'=1,\"\"quoted\"\" Title\",,on hold,S02E04", csv.last())
        assertTrue(WatchlistFiles.csv(listOf(row.copy(type = "movie"))).trim().endsWith("on hold,"))
    }
}
