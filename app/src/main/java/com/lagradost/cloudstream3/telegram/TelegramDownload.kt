package com.lagradost.cloudstream3.telegram

import android.content.Context
import androidx.core.net.toUri
import com.lagradost.cloudstream3.APIHolder.getApiFromNameNull
import com.lagradost.cloudstream3.plugins.PluginManager
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.player.RepoLinkGenerator
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.M3u8Helper
import com.lagradost.cloudstream3.utils.M3u8Helper2
import com.lagradost.cloudstream3.utils.downloader.DownloadUtils.appendAndDontOverride
import com.lagradost.cloudstream3.utils.downloader.TransferPolicy
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

internal class MissingQuality : Exception()
internal class FileTooLarge : Exception()

/** A private staging area keeps uploads separate from the user's offline library. */
internal class TelegramDownload(
    private val context: Context,
    private val limit: Long,
    private val segmentProgress: ((Long, Long, Long) -> Unit)? = null,
    private val progress: (Long, Long) -> Unit
) {
    private val connections = VideoDownloadManager.maxConcurrentConnections(context).coerceIn(1, 10)

    private companion object {
        val pluginLoad = Mutex()
    }

    private suspend fun links(episode: ResultEpisode, emit: (ExtractorLink) -> Unit) {
        if (getApiFromNameNull(episode.apiName) == null && !PluginManager.isSafeMode()) {
            pluginLoad.withLock {
                if (!PluginManager.loadedOnlinePlugins)
                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllOnlinePlugins(context)
                if (!PluginManager.loadedLocalPlugins)
                    PluginManager.___DO_NOT_CALL_FROM_A_PLUGIN_loadAllLocalPlugins(context, false)
            }
        }
        RepoLinkGenerator(listOf(episode)).generateLinks(
            clearCache = true, sourceTypes = LOADTYPE_INAPP_DOWNLOAD + ExtractorLinkType.DASH, offset = 0,
            isCasting = false, callback = { it.first?.let(emit) }, subtitleCallback = {}
        )
    }

    suspend fun alternatives(episode: ResultEpisode): List<ExtractorLink> {
        val found = java.util.concurrent.CopyOnWriteArrayList<ExtractorLink>()
        try { withTimeoutOrNull(30000) { links(episode) { found.add(it) } } }
        catch (_: Exception) { currentCoroutineContext().ensureActive() }
        return found.toList()
    }

    suspend fun stage(dir: File, title: String, first: ExtractorLink?, episode: ResultEpisode?,
                      quality: Int, uri: String?): File {
        val name = TransferPolicy.fileName(title)
        if (uri != null) {
            val target = File(dir, "$name.mp4")
            val input = context.contentResolver.openInputStream(uri.toUri()) ?: throw IOException()
            input.use {
                val size = runCatching { (it as? java.io.FileInputStream)?.channel?.size() }
                    .getOrNull()?.takeIf { bytes -> bytes > 0 } ?: 0L
                if (size > limit) throw FileTooLarge()
                target.outputStream().buffered(128 * 1024).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        total += count
                        if (total > limit) throw FileTooLarge()
                        output.write(buffer, 0, count)
                        progress(total, size)
                    }
                }
            }
            return namedDocument(target)
        }
        // Resolve later episodes just before use. Expired links never change the chosen quality.
        var last: Exception? = null
        suspend fun trySource(link: ExtractorLink): File? {
            val target = File(dir, "$name.mp4")
            try {
                coroutineScope {
                    val verifier = launch {
                        val side = AdaptiveSelection.read(link)
                        val verifier = if (side == null) link.extractorData else side.verifier
                        verifier?.let { data ->
                            getApiFromNameNull(link.source)?.extractorVerifierJob(data)
                        }
                    }
                    try {
                        when (link.type) {
                            ExtractorLinkType.VIDEO -> direct(link, target)
                            ExtractorLinkType.DASH -> AdaptiveMedia(link,limit,progress).dash(target)
                            ExtractorLinkType.M3U8 -> {
                                val tracks = AdaptiveSelection.read(link)?.tracks.orEmpty()
                                if (!AdaptiveMedia(link,limit,progress).hls(target,tracks)) hls(link, target)
                            }
                            else -> throw IOException()
                        }
                    } finally {
                        verifier.cancel()
                    }
                }
                if (target.length() <= 0) throw IOException()
                return namedDocument(target)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                target.delete()
                last = e
                return null
            }
        }
        if (first != null) trySource(first)?.let { return it }
        if (episode != null) {
            // A provider can keep searching for minutes after finding a usable mirror.
            // Consume the first match immediately and retain late links only as fallbacks.
            return coroutineScope {
                val mirrors = Channel<ExtractorLink>(Channel.UNLIMITED)
                val extractor = launch(Dispatchers.IO) {
                    try {
                        withTimeoutOrNull(60_000L) {
                            links(episode) { link -> mirrors.trySend(link) }
                        }
                    } catch (e: Exception) {
                        currentCoroutineContext().ensureActive()
                    } finally {
                        mirrors.close()
                    }
                }
                var found = false
                try {
                    for (link in mirrors) {
                        found = true
                        val options = when (link.type) {
                            ExtractorLinkType.VIDEO -> listOf(link)
                            ExtractorLinkType.M3U8, ExtractorLinkType.DASH -> TransferPicker.variants(listOf(link),true)
                            else -> emptyList()
                        }
                        for (choice in options) {
                            if (choice.quality != quality) continue
                            if (last is FileTooLarge && choice.url == first?.url) continue
                            trySource(choice)?.let { return@coroutineScope it }
                        }
                    }
                    throw last ?: if (found) MissingQuality() else IOException()
                } finally {
                    extractor.cancel()
                    mirrors.cancel()
                }
            }
        }
        throw last ?: IOException()
    }

    /** Preserve the actual container when Telegram receives a document, including raw HLS. */
    private fun namedDocument(file: File): File {
        val header = ByteArray(377)
        val length = file.inputStream().use { it.read(header) }
        val ext = when {
            length >= 377 && header[0] == 0x47.toByte() && header[188] == header[0] &&
                header[376] == header[0] -> "ts"
            length >= 4 && header[0] == 0x1a.toByte() && header[1] == 0x45.toByte() &&
                header[2] == 0xdf.toByte() && header[3] == 0xa3.toByte() -> "mkv"
            else -> return file
        }
        val renamed = File(file.parentFile, file.nameWithoutExtension + "." + ext)
        return if (file.renameTo(renamed)) renamed else file
    }

    private suspend fun direct(link: ExtractorLink, file: File) = coroutineScope {
        val stream = VideoDownloadManager.streamLazy(
            link.url.replace(" ", "%20"),
            link.headers.appendAndDontOverride(mapOf("user-agent" to VideoDownloadManager.USER_AGENT)),
            link.referer, 0
        )
        val length = stream.totalLength
        if (length != null && length > limit) throw FileTooLarge()
        if (length != null && file.parentFile!!.usableSpace < length) throw IOException()
        val next = AtomicInteger()
        val total = AtomicLong()
        file.createNewFile()
        // Independent descriptors allow parallel writes without a multi-megabyte reorder queue.
        List(minOf(connections, stream.size)) {
            launch(Dispatchers.IO) {
                RandomAccessFile(file, "rw").use { out ->
                    val buffer = ByteArray(stream.bufferSize)
                    while (isActive) {
                        val index = next.getAndIncrement()
                        if (index >= stream.size) break
                        val ok = stream.resolveSafe(index, buffer = buffer) { part ->
                            ensureActive()
                            if (part.endByte > limit) throw FileTooLarge()
                            if (out.filePointer != part.startByte) out.seek(part.startByte)
                            out.write(part.bytes, 0, part.size.toInt())
                            progress(total.addAndGet(part.size), length ?: 0L)
                        }
                        if (!ok) throw IOException()
                    }
                }
            }
        }.joinAll()
        if (total.get() != file.length() || (length != null && length != file.length())) throw IOException()
    }

    private suspend fun hls(link: ExtractorLink, file: File) = coroutineScope {
        val playlist = M3u8Helper.M3u8Stream(link.url, link.quality,
            link.getAllHeaders().appendAndDontOverride(mapOf("user-agent" to VideoDownloadManager.USER_AGENT)))
        val segments = M3u8Helper2.hslLazy(playlist, requireAudio = true)
        val window = ArrayDeque<Deferred<ByteArray>>()
        fun segment(index: Int) = async(Dispatchers.IO) {
            segments.resolveLinkSafe(index)?.takeIf { it.isNotEmpty() } ?: throw IOException()
        }
        file.outputStream().buffered(128 * 1024).use { output ->
            var size = 0L
            repeat(minOf(connections, segments.size)) { window.addLast(segment(it)) }
            for (index in 0 until segments.size) {
                val data = window.removeFirst().await()
                size += data.size
                if (size > limit) throw FileTooLarge()
                if (index + connections < segments.size) window.addLast(segment(index + connections))
                output.write(data)
                segmentProgress?.invoke(index + 1L, segments.size.toLong(), size)
                    ?: progress(index + 1L, segments.size.toLong())
            }
        }
    }
}
