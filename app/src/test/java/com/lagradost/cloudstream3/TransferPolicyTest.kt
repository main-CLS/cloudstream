package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.telegram.Transfer
import com.lagradost.cloudstream3.telegram.TelegramCaption
import com.lagradost.cloudstream3.telegram.TransferPicker
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.ui.result.VideoWatchState
import com.lagradost.cloudstream3.utils.downloader.DownloadObjects
import kotlinx.serialization.json.Json
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.downloader.TransferPolicy
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import com.lagradost.cloudstream3.utils.newExtractorLink
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class TransferPolicyTest {
    @Test fun qualitySuffixUsesPixelsAndSurvivesLongNames() {
        for (q in listOf(360, 480, 720, 1080, 2160)) {
            val name = TelegramCaption.withQuality("Series · S2E4", q)
            assertEquals("Series · S2E4 · " + q + "p", name)
            assertEquals(name, TelegramCaption.withQuality(name, q))
            val long = TelegramCaption.withQuality("🎬".repeat(300), q, 54)
            assertTrue(long.endsWith(" " + q + "p"))
            assertTrue(long.length <= 54)
            assertFalse(long.substringBefore(" · ").last().isHighSurrogate())
        }
        assertEquals("Movie", TelegramCaption.withQuality("Movie", 400))
        assertEquals("Movie", TelegramCaption.withQuality("Movie", 0))
    }

    @Test fun parallelQueueHasFiftySlotsAndReleasesOnCancellation() = runBlocking {
        val slots = com.lagradost.cloudstream3.utils.downloader.UploadSlots()
        // Cold-start default must work without touching the settings sliders.
        assertEquals(0, slots.active)
        val started = AtomicInteger()
        val gate = CompletableDeferred<Unit>()
        val jobs = List(100) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                slots.run {
                    started.incrementAndGet()
                    gate.await()
                }
            }
        }
        assertEquals(50, started.get())
        assertEquals(50, slots.active)
        jobs.last().cancelAndJoin()
        jobs.first().cancelAndJoin()
        yield()
        assertEquals(51, started.get())
        gate.complete(Unit)
        jobs.joinAll()
        assertEquals(99, started.get())
        assertEquals(0, slots.active)
        slots.resize(1)
        val pause = CompletableDeferred<Unit>()
        val a = launch(start = CoroutineStart.UNDISPATCHED) { slots.run { pause.await() } }
        val b = launch(start = CoroutineStart.UNDISPATCHED) { slots.run { pause.await() } }
        assertEquals(1, slots.active)
        slots.resize(2)
        yield()
        assertEquals(2, slots.active)
        pause.complete(Unit)
        joinAll(a, b)
        assertEquals(0, slots.active)
    }

    @Test fun parallelMediaLimitsConnectionsWhenManyTransfersAreActive() {
        assertEquals(10, TransferPolicy.connections(10, 1))
        assertEquals(6, TransferPolicy.connections(10, 8))
        assertEquals(1, TransferPolicy.connections(10, 100))
        assertEquals(1, TransferPolicy.connections(0, 0))
    }

    @Test fun onlyNewerStableForkApksAreUpdates() {
        val repo = com.lagradost.cloudstream3.ui.settings.GithubReleases
        for (name in listOf("4.9.2", "4.9.3", "4.8.90", "4.10.0-beta", "v4.11.0")) {
            assertNull(repo.newerVersion("CloudStream-MainCLS-$name.apk", "4.9.3"))
        }
        assertNull(repo.newerVersion("CloudStream-5.1.0.apk", "4.9.3"))
        assertEquals("4.10.0", repo.newerVersion("CloudStream-MainCLS-4.10.0.apk", "4.9.3"))
    }

    @Test fun captionChangesOnlyProviderAndPreservesUnicode() {
        val title = "Example · S2E8 · Example Returns"
        assertEquals(title + "\nExample", TelegramCaption.format(title, "Example", "", true))
        assertEquals(title + "\nCustom", TelegramCaption.format(title, "Example", " Custom ", true))
        assertEquals(title, TelegramCaption.format(title, "Example", "Custom", false))
        assertEquals(title, TelegramCaption.format(title, null, "Custom", true))
        val long = TelegramCaption.format("🎬".repeat(700), "abc", "XY", true)
        assertTrue(long.length <= 1024)
        assertFalse(long.substringBefore('\n').last().isHighSurrogate())
    }

    @Test fun exactBatchQualityNeverFallsBack() {
        val qualities = listOf(2160, 720, 480, 720)
        assertEquals(listOf(720, 720), TransferPolicy.matching(qualities, 720) { it })
        assertTrue(TransferPolicy.matching(qualities, 1080) { it }.isEmpty())
        assertEquals(qualities, TransferPolicy.matching(qualities, null) { it })
    }

    @Test fun largeProgressAndUntrustedTitles() {
        assertEquals(50, TransferPolicy.percent(2147483648L, 4294967296L))
        assertEquals(0, TransferPolicy.percent(120, 0))
        assertEquals(100, TransferPolicy.percent(110, 100))
        assertFalse(TransferPolicy.fileName("../../season/episode.mp4").contains('/'))
        assertEquals("CloudStream", TransferPolicy.fileName("..."))
    }

    @Test fun rangesAreInclusiveAndRejectWrongOffsets() {
        assertEquals("bytes=10-19", TransferPolicy.range(10, 20))
        assertEquals("bytes=20-", TransferPolicy.range(20, null))
        assertTrue(TransferPolicy.accepts(0, 200, null))
        assertFalse(TransferPolicy.accepts(65536, 200, null))
        assertTrue(TransferPolicy.accepts(65536, 206, "bytes 65536-74536/80000"))
        assertFalse(TransferPolicy.accepts(65536, 206, "bytes 0-65536/80000"))
        assertFalse(TransferPolicy.accepts(0, 503, null))
    }

    @Test fun restoreLargeSeriesAndOldDownloadQueue() = runBlocking {
        val first = ResultEpisode("Example", null, null, 1, 1, 1, "data", "provider", 1, 0,
            0, 0, null, null, false, TvType.TvSeries, 71, VideoWatchState.None)
        assertEquals("Example · S1E1 · Pilot", TelegramCaption.title("Other", first.copy(name = "Pilot")))
        assertEquals("Example", TelegramCaption.title("Other", first.copy(tvType = TvType.Movie)))
        val link = newExtractorLink("Test", "Mirror", "https://example.org/file", ExtractorLinkType.VIDEO) {
            quality = 1080
            headers = mapOf("test" to "value")
        }
        val item = DownloadObjects.DownloadQueueItem(first, false, "Example", TvType.TvSeries,
            null, "provider", 71, "https://example.org/")
        val legacy = Json.encodeToString(DownloadObjects.DownloadQueueItem.serializer(), item)
        assertFalse(legacy.contains("requestedQuality"))
        assertNull(Json.decodeFromString(DownloadObjects.DownloadQueueItem.serializer(), legacy).requestedQuality)
        val transfer = Transfer(123L, (1..110).map { first.copy(id = it, episode = it) },
            link, "Example", null, true, 8, 7, true)
        val jobs = transfer.copy(next = 0, sent = 0, awaitingReceipt = false).split()
        assertEquals(110, jobs.size)
        assertEquals(110, jobs.map { it.episodes.single().id }.distinct().size)
        assertEquals(1, jobs.count { it.selected != null })
        assertTrue(jobs.all { it.requestedQuality == 1080 })
        val later = Json.encodeToString(Transfer.serializer(), jobs.last())
        assertEquals(1080, Json.decodeFromString(Transfer.serializer(), later).requestedQuality)
        val data = Json.encodeToString(Transfer.serializer(), transfer)
        val restored = Json.decodeFromString(Transfer.serializer(), data)
        assertTrue(data.length > 10240)
        assertEquals(110, restored.episodes.size)
        assertEquals(8, restored.next)
        assertTrue(restored.awaitingReceipt)
        assertEquals(1080, restored.selected?.quality)
        assertEquals("value", restored.selected?.headers?.get("test"))
        assertEquals(123L, restored.account)
    }

    @Test fun pickerRejectsDeadMirrorsAndBrokenPlaylists() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { call ->
            val path = call.requestURI.path
            val body = when (path) {
                "/good.m3u8" -> "#EXTM3U\n#EXTINF:6,\nlive.ts\n"
                "/dead.m3u8" -> "#EXTM3U\n#EXTINF:6,\nmissing.ts\n"
                "/html" -> "<html>expired</html>"
                "/missing.ts", "/removed" -> null
                else -> "video bytes"
            }?.toByteArray()
            if (body == null || (path == "/plain" && call.requestHeaders.containsKey("Range"))) {
                call.sendResponseHeaders(if (body == null) 404 else 403, -1)
                call.close()
            } else {
                call.sendResponseHeaders(200, body.size.toLong())
                call.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val links = listOf("removed", "html", "plain", "good.m3u8", "dead.m3u8").map { name ->
                newExtractorLink("Test", name, "http://127.0.0.1:" + server.address.port + "/" + name,
                    if (name.endsWith(".m3u8")) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO) { quality = 720 }
            }
            assertEquals(listOf("plain", "good.m3u8"), TransferPicker.available(links).map { it.name })
        } finally {
            server.stop(0)
        }
    }

    @Test fun fiftyConcurrentTransfersPreserveEachPayload() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 100)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        server.executor = pool
        server.createContext("/") { call ->
            val id = call.requestURI.path.drop(1).toInt()
            val range = call.requestHeaders.getFirst("Range")
            val size = 128 * 1024
            val begin = range?.substringAfter("bytes=")?.substringBefore('-')?.toInt() ?: 0
            val end = range?.substringAfter('-')?.toIntOrNull() ?: (size - 1)
            if (range != null) call.responseHeaders.add("Content-Range", "bytes $begin-$end/$size")
            val data = ByteArray(end - begin + 1) { (id + begin + it).toByte() }
            call.sendResponseHeaders(if (range == null) 200 else 206, data.size.toLong())
            call.responseBody.use { it.write(data) }
        }
        server.start()
        try {
            withTimeout(60000L) {
                val base = "http://127.0.0.1:" + server.address.port
                (1..50).map { id ->
                    async(Dispatchers.IO) {
                        val stream = VideoDownloadManager.streamLazy("$base/$id", emptyMap(), "", 0)
                        val result = java.io.ByteArrayOutputStream()
                        assertTrue(stream.resolveSafe(0, buffer = ByteArray(stream.bufferSize)) {
                            result.write(it.bytes, 0, it.size.toInt())
                        })
                        assertArrayEquals(ByteArray(128 * 1024) { (id + it).toByte() }, result.toByteArray())
                    }
                }.awaitAll()
            }
            Unit
        } finally {
            server.stop(0)
            pool.shutdownNow()
        }
    }

    @Test fun rangeDeniedFallsBackAndErrorPagesAreRejected() = runBlocking {
        val payload = ByteArray(128 * 1024) { it.toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { call ->
            if (call.requestMethod == "HEAD" || call.requestHeaders.containsKey("Range")) {
                call.sendResponseHeaders(403, -1)
                call.close()
            } else {
                val html = call.requestURI.path == "/error"
                call.responseHeaders.add("Content-Type", if (html) "text/html; charset=utf-8" else "video/mp4")
                call.sendResponseHeaders(200, payload.size.toLong())
                call.responseBody.use { it.write(payload) }
            }
        }
        server.start()
        try {
            val url = "http://127.0.0.1:" + server.address.port
            val stream = VideoDownloadManager.streamLazy(url, emptyMap(), "", 4096)
            assertFalse(stream.isResumed)
            val output = java.io.ByteArrayOutputStream()
            assertTrue(stream.resolveSafe(0, buffer = ByteArray(stream.bufferSize)) {
                output.write(it.bytes, 0, it.size.toInt())
            })
            assertArrayEquals(payload, output.toByteArray())
            val html = VideoDownloadManager.streamLazy("$url/error", emptyMap(), "", 0)
            assertFalse(html.resolveSafe(0, buffer = ByteArray(html.bufferSize)) { fail() })
        } finally {
            server.stop(0)
        }
    }

    @Test fun parallelDownloadAndTruncatedLastRange() = runBlocking {
        val payload = ByteArray(174019) { (it * 37).toByte() }
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = AtomicInteger()
        server.createContext("/") { call ->
            call.responseHeaders.add("Accept-Ranges", "bytes")
            if (call.requestMethod == "HEAD") {
                call.responseHeaders.add("Content-Length", payload.size.toString())
                call.sendResponseHeaders(200, -1)
                call.close()
            } else {
                val range = call.requestHeaders.getFirst("Range").removePrefix("bytes=")
                val start = range.substringBefore("-").toInt()
                val end = range.substringAfter("-").toInt()
                val last = if (end == payload.lastIndex && start == 163840) end - 900 else end
                requests.incrementAndGet()
                call.responseHeaders.add("Content-Range", "bytes $start-$last/${payload.size}")
                call.sendResponseHeaders(206, last - start + 1L)
                call.responseBody.use { it.write(payload, start, last - start + 1) }
            }
        }
        server.start()
        try {
            val stream = VideoDownloadManager.streamLazy("http://127.0.0.1:${server.address.port}/data",
                emptyMap(), "", 0, chuckSize = 32768)
            val result = ByteArray(payload.size)
            (0 until stream.size).map { index ->
                launch(Dispatchers.IO) {
                    assertTrue(stream.resolveSafe(index, buffer = ByteArray(stream.bufferSize)) { part ->
                        part.bytes.copyInto(result, part.startByte.toInt(), 0, part.size.toInt())
                    })
                }
            }.joinAll()
            assertEquals(8, requests.get())
            assertArrayEquals(payload, result)
            assertFalse(stream.resolveSafe(0, buffer = ByteArray(stream.bufferSize)) {
                throw java.io.IOException("Simulated disk full")
            })
        } finally {
            server.stop(0)
        }
    }

    @Test fun hlsMasterExposesActualChoicesAndPreservesHeaders() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/master.m3u8") { call ->
            val body = """#EXTM3U
#EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=1280x720
720.m3u8
#EXT-X-STREAM-INF:BANDWIDTH=2400000,RESOLUTION=1920x1080
1080.m3u8
""".toByteArray()
            call.sendResponseHeaders(200, body.size.toLong())
            call.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val source = newExtractorLink("test", "host", "http://127.0.0.1:${server.address.port}/master.m3u8",
                ExtractorLinkType.M3U8) { headers = mapOf("X-Test" to "yes") }
            val choices = TransferPicker.variants(listOf(source))
            assertEquals(listOf(1080, 720), choices.map { it.quality })
            assertTrue(choices.last().url.endsWith("/720.m3u8"))
            assertEquals(source.headers, choices.last().headers)
        } finally {
            server.stop(0)
        }
    }
}
