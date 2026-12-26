package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.ui.player.LOADTYPE_INAPP_DOWNLOAD
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/** Expand master playlists before presenting qualities, so "best" cannot override a choice. */
internal object TransferPicker {
    private val probes = Semaphore(50)

    private suspend fun probe(url: String, link: ExtractorLink): Boolean {
        val headers = link.getAllHeaders().filterKeys { !it.equals("Range", true) }
        for (range in listOf(true, false)) {
            val response = app.get(url, headers = if (range) headers + ("Range" to "bytes=0-1023")
                else headers, timeout = 5L, verify = false)
            val body = response.body
            try {
                if (range && response.code in listOf(400, 403, 405, 416)) continue
                if (response.code != 200 && response.code != 206) return false
                if (!com.lagradost.cloudstream3.utils.downloader.TransferPolicy
                        .mediaResponse(response.headers["Content-Type"])) return false
                val buffer = ByteArray(512)
                val n = body.byteStream().read(buffer)
                if (n <= 0) return false
                val start = String(buffer, 0, n, Charsets.US_ASCII).trimStart().lowercase()
                return !start.startsWith("<html") && !start.startsWith("<!doctype html") &&
                    !start.startsWith("<?xml") && !start.startsWith("{")
            } finally {
                body.close()
            }
        }
        return false
    }

    /** Check only the interactive choices. Background jobs already validate the actual transfer. */
    suspend fun available(sources: List<ExtractorLink>, adaptive: Boolean = false): List<ExtractorLink> = coroutineScope {
        variants(sources,adaptive).map { link ->
            async(Dispatchers.IO) {
                try {
                    probes.withPermit {
                        if (link.type == ExtractorLinkType.DASH) return@withPermit link
                        val media = if (link.type == ExtractorLinkType.M3U8) {
                            val response = app.get(link.url, headers = link.getAllHeaders(),
                                timeout = 5L, verify = false)
                            val playlist = response.text
                            if (response.code !in 200..299 || !playlist.contains("#EXTINF"))
                                return@withPermit null
                            val segment = playlist.lineSequence().map { it.trim() }
                                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                                ?: return@withPermit null
                            java.net.URI(link.url).resolve(segment).toString()
                        } else link.url
                        link.takeIf { probe(media, link) }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }.awaitAll().filterNotNull()
    }

    suspend fun variants(links: Collection<ExtractorLink>, adaptive: Boolean = false): List<ExtractorLink> = coroutineScope {
        links.filter { it.type in LOADTYPE_INAPP_DOWNLOAD || (adaptive && it.type == ExtractorLinkType.DASH) }.map { link ->
            async(Dispatchers.IO) {
                if (link.type == ExtractorLinkType.DASH) return@async try {
                    probes.withPermit { AdaptiveMedia(link,Long.MAX_VALUE) { _,_ -> }.variants() }
                } catch (_: Exception) { currentCoroutineContext().ensureActive(); emptyList() }
                if (link.type != ExtractorLinkType.M3U8) return@async listOf(link)
                try {
                    probes.withPermit {
                        val response = app.get(link.url, headers = link.getAllHeaders(),
                            timeout = 6L, verify = false)
                        val text = response.text
                        if (response.code !in 200..299 || !text.contains("#EXTM3U"))
                            return@withPermit emptyList()
                        val master = HlsPlaylistParser.parse(link.url, text)
                            ?: return@withPermit listOf(link)
                        master.variants.mapNotNull { variant ->
                            if (variant.isTrickPlay()) return@mapNotNull null
                            val side = if (adaptive) AdaptiveSelection.from(master,variant,link.extractorData) else null
                            if (!variant.isPlayableStandalone(master) && side?.tracks?.any { it.audio } != true)
                                return@mapNotNull null
                            newExtractorLink(link.source, link.name, variant.url.toString(), link.type) {
                                referer = link.referer
                                headers = link.headers
                                extractorData = side?.encode() ?: link.extractorData
                                quality = variant.format.height.takeIf { it > 0 } ?: link.quality
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyList()
                }
            }
        }.awaitAll().flatten().distinctBy { it.url to it.quality }.sortedByDescending { it.quality }
    }

    fun show(
        activity: Activity,
        episodes: List<ResultEpisode>,
        sources: List<ExtractorLink>,
        title: String,
        localUri: String? = null,
        provider: String? = null,
        download: ((List<ExtractorLink>) -> Unit)? = null
    ) {
        val scope = (activity as? LifecycleOwner)?.lifecycleScope ?: return
        scope.launch {
            val loading = if (localUri == null && sources.isNotEmpty())
                AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setMessage(R.string.loading).setOnCancelListener { cancel() }.show()
            else null
            val links = try {
                if (localUri == null) available(sources,download == null) else emptyList()
            } finally {
                loading?.dismiss()
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (links.isEmpty() && localUri == null) {
                Toast.makeText(activity, R.string.tg_no_live_links, Toast.LENGTH_SHORT).show()
                return@launch
            }
            val batch = episodes.size > 1
            val options = if (batch) links.distinctBy { it.quality } else links
            val labels = if (localUri != null) arrayOf(activity.getString(R.string.tg_original))
            else options.map { link ->
                val quality = Qualities.getStringByIntFull(link.quality).takeUnless { link.quality <= 0 }
                    ?: activity.getString(R.string.tg_source_quality)
                if (batch) quality else "$quality · ${link.name}"
            }.toTypedArray()
            fun choose(upload: Boolean, ask: Boolean = false) {
                val heading = if (upload) R.string.tg_quality else R.string.download_quality_prompt
                val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setTitle(if (batch) activity.getString(R.string.tg_batch_quality,
                        activity.getString(heading), episodes.size) else activity.getString(heading))
                    .setItems(labels) { _, which ->
                        val selected = options.getOrNull(which)
                        if (upload) {
                            TelegramSettings.chooseMode(activity, ask) { video ->
                                TelegramWorker.enqueue(activity, episodes, selected, title, localUri, video, provider)
                            }
                        } else if (selected != null) {
                            val backups = links.filter {
                                it.quality == selected.quality && it.url != selected.url
                            }
                            download?.invoke(listOf(selected) + backups)
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                if (!upload) dialog.setNeutralButton(R.string.tg_upload) { _, _ ->
                    TelegramSettings.open(activity) { show(activity,episodes,sources,title,localUri,provider) }
                }
                if (upload && !ask) dialog.setNeutralButton(R.string.tg_send_as) { _, _ ->
                    choose(true, true)
                }
                dialog.show()
            }
            choose(download == null)
        }
    }
}
