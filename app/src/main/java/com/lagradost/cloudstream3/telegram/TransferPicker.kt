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
    private val probes = Semaphore(4)

    suspend fun variants(links: Collection<ExtractorLink>): List<ExtractorLink> = coroutineScope {
        links.filter { it.type in LOADTYPE_INAPP_DOWNLOAD }.map { link ->
            async(Dispatchers.IO) {
                if (link.type != ExtractorLinkType.M3U8) return@async listOf(link)
                try {
                    probes.withPermit {
                        val text = app.get(link.url, headers = link.getAllHeaders(),
                            timeout = 8L, verify = false).text
                        val master = HlsPlaylistParser.parse(link.url, text)
                            ?: return@withPermit listOf(link)
                        master.variants.filter { it.isPlayableStandalone(master) }.map { variant ->
                            newExtractorLink(link.source, link.name, variant.url.toString(), link.type) {
                                referer = link.referer
                                headers = link.headers
                                extractorData = link.extractorData
                                quality = variant.format.height.takeIf { it > 0 } ?: link.quality
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Preserve links when the provider won't let us inspect the manifest early.
                    listOf(link)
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
            val loading = if (sources.any { it.type == ExtractorLinkType.M3U8 })
                AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setMessage(R.string.loading).setOnCancelListener { cancel() }.show()
            else null
            val links = try {
                if (localUri == null) variants(sources) else emptyList()
            } finally {
                loading?.dismiss()
            }
            if (activity.isFinishing || activity.isDestroyed) return@launch
            if (links.isEmpty() && localUri == null) {
                Toast.makeText(activity, R.string.no_links_found_toast, Toast.LENGTH_SHORT).show()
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
            fun choose(upload: Boolean) {
                val heading = if (upload) R.string.tg_quality else R.string.download_quality_prompt
                val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setTitle(if (batch) activity.getString(R.string.tg_batch_quality,
                        activity.getString(heading), episodes.size) else activity.getString(heading))
                    .setItems(labels) { _, which ->
                        val selected = options.getOrNull(which)
                        if (upload) {
                            TelegramSettings.chooseMode(activity) { video ->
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
                    TelegramSettings.open(activity) { choose(true) }
                }
                dialog.show()
            }
            choose(download == null)
        }
    }
}
