package com.lagradost.cloudstream3.telegram

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.dash.manifest.Representation
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.net.URI

@Serializable
internal data class Rendition(val url: String, val audio: Boolean, val language: String,
                              val name: String, val flags: Int)

@Serializable
internal data class AdaptiveSelection(val verifier: String?, val tracks: List<Rendition>) {
    fun encode() = PREFIX + Json.encodeToString(serializer(),this)
    companion object {
        private const val PREFIX = "cloudstream:renditions:1:"
        fun read(link: ExtractorLink): AdaptiveSelection? {
            val data = link.extractorData?.takeIf { it.startsWith(PREFIX) } ?: return null
            return Json.decodeFromString(serializer(),data.removePrefix(PREFIX))
        }

        fun from(master: HlsPlaylistParser.HlsMultivariantPlaylist, variant: HlsPlaylistParser.Variant,
                 verifier: String?): AdaptiveSelection? {
            fun group(items: List<HlsPlaylistParser.Rendition>, id: String?, audio: Boolean) =
                items.filter { it.groupId == id }.mapNotNull { row ->
                    row.url?.let { Rendition(it.toString(),audio,row.format.language.orEmpty(),
                        row.name,row.format.selectionFlags) }
                }
            val tracks = group(master.audios,variant.audioGroupId,true) +
                group(master.subtitles,variant.subtitleGroupId,false)
            return if (tracks.isEmpty()) null else AdaptiveSelection(verifier,tracks)
        }
    }
}

/** Resolve clear VOD segments over the existing HTTP client. Native demuxers see local paths only. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class AdaptiveMedia(private val link: ExtractorLink, private val limit: Long,
                             private val progress: (Long,Long) -> Unit) {
    private val headers = link.getAllHeaders().filterKeys { !it.equals("Range",true) }
    private var bytes = 0L

    private suspend fun manifest(url: String): String {
        val response = app.get(url,headers = headers,timeout = 15L)
        response.body.use { body ->
            if (response.code !in 200..299) throw IOException()
            val reader = body.charStream()
            val text = StringBuilder()
            val chunk = CharArray(8192)
            while (true) {
                val n = reader.read(chunk)
                if (n < 0) break
                if (text.length + n > 4*1024*1024) throw IOException()
                text.append(chunk,0,n)
            }
            return text.toString()
        }
    }

    private suspend fun stream(file: File, urls: Sequence<String>) {
        file.outputStream().buffered(128*1024).use { output ->
            val buf = ByteArray(64*1024)
            for (url in urls) {
                currentCoroutineContext().ensureActive()
                if (URI(url).scheme !in setOf("https","http")) throw IOException()
                val response = app.get(url,headers = headers,timeout = 30L)
                response.body.use { body ->
                    if (response.code != 200) throw IOException()
                    val input = body.byteStream()
                    val before = bytes
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buf)
                        if (n < 0) break
                        bytes += n
                        if (bytes > limit) throw FileTooLarge()
                        output.write(buf,0,n)
                        progress(bytes,0L)
                    }
                    if (bytes == before) throw IOException()
                }
            }
        }
    }

    private suspend fun hlsParts(url: String, content: String, file: File) {
        val parts = segments(url,content)
        stream(file,parts.asSequence())
    }

    suspend fun hls(target: File, tracks: List<Rendition>): Boolean {
        val text = manifest(link.url)
        if (tracks.isEmpty() && !text.contains("#EXT-X-MAP")) return false
        if (tracks.isEmpty()) hlsParts(link.url,text,target)
        else assemble(target,tracks) { i,file ->
            if (i == 0) hlsParts(link.url,text,file)
            else tracks[i-1].url.let { hlsParts(it,manifest(it),file) }
        }
        return true
    }

    private suspend fun dashManifest(): Pair<Long,List<Pair<Int,List<Representation>>>> {
        val text = manifest(link.url)
        if (text.contains("<!DOCTYPE",true) || text.contains("ContentProtection",true)) throw IOException()
        val mpd = DashManifestParser().parse(Uri.parse(link.url),text.byteInputStream())
        if (mpd.dynamic || mpd.periodCount != 1 || mpd.durationMs <= 0) throw IOException()
        val groups = mpd.getPeriod(0).adaptationSets.map { set ->
            set.type to set.representations.filter { it.format.drmInitData == null && it.index != null }
        }
        return mpd.getPeriodDurationUs(0) to groups
    }

    suspend fun variants(): List<ExtractorLink> = dashManifest().second.filter { it.first == C.TRACK_TYPE_VIDEO }
        .flatMap { it.second }.map { rep ->
            newExtractorLink(link.source,link.name,link.url,link.type) {
                headers = link.headers
                referer = link.referer
                quality = rep.format.height
                extractorData = link.extractorData
            }
        }

    suspend fun dash(target: File) {
        val (duration,groups) = dashManifest()
        val video = groups.filter { it.first == C.TRACK_TYPE_VIDEO }.flatMap { it.second }
            .filter { it.format.height == link.quality }.maxByOrNull { it.format.bitrate } ?: throw MissingQuality()
        val extra = groups.filter { it.first == C.TRACK_TYPE_AUDIO || it.first == C.TRACK_TYPE_TEXT }
            .map { (type,rows) ->
                val row = rows.maxByOrNull { it.format.bitrate } ?: throw IOException()
                row to Rendition("",type == C.TRACK_TYPE_AUDIO,row.format.language.orEmpty(),
                    row.format.label.orEmpty(),row.format.selectionFlags)
            }
        val inputs = listOf(video) + extra.map { it.first }
        assemble(target,extra.map { it.second }) { n,file ->
            val rep = inputs[n]
            val index = rep.index ?: throw IOException()
            val count = index.getSegmentCount(duration)
            if (count !in 1..100000L) throw IOException()
            val base = rep.baseUrls.first().url
            val urls = sequence {
                rep.initializationUri?.let { yield(it) }
                for (i in 0 until count) yield(index.getSegmentUrl(index.firstSegmentNum+i))
            }.map {
                if (it.start != 0L || it.length >= 0L) throw IOException()
                it.resolveUriString(base)
            }
            stream(file,urls)
        }
    }

    private suspend fun assemble(target: File, tracks: List<Rendition>, fetch: suspend (Int,File)->Unit) {
        if (tracks.size > 32) throw IOException()
        val dir = File(target.parentFile,"renditions").apply { mkdirs() }
        try {
            val args = mutableListOf("-v","error","-xerror","-y","-copyts","-start_at_zero")
            for (i in 0..tracks.size) {
                val file = File(dir,"part-"+i)
                fetch(i,file)
                args.addAll(localInput(file))
            }
            requireMedia(dir.usableSpace > bytes+32L*1024*1024, Problem.SPACE)
            args.addAll(listOf("-map","0:v:0"))
            tracks.forEachIndexed { i,t ->
                val kind = if (t.audio) "a" else "s"
                val spec = kind+":"+tracks.take(i).count { it.audio == t.audio }
                val flags = listOfNotNull("default".takeIf { t.flags and 1 != 0 },
                    "forced".takeIf { t.flags and 2 != 0 }).joinToString("+").ifEmpty { "0" }
                args.addAll(listOf("-map",(i+1).toString()+":"+kind+":0","-metadata:s:"+spec,
                    "language="+Languages.code(t.language).ifBlank { "und" },"-metadata:s:"+spec,
                    "title="+t.name,"-disposition:"+spec,flags))
            }
            args.addAll(listOf("-map","0:a?","-map","0:s?","-c","copy","-f","matroska",target.absolutePath))
            MediaEngine.combine(args)
            if (target.length() > limit) throw FileTooLarge()
        } finally { dir.deleteRecursively() }
    }

    companion object {
        fun segments(url: String, content: String): List<String> {
            val base = URI(url)
            if (!content.contains("#EXT-X-ENDLIST")) throw IOException()
            val parts = mutableListOf<String>()
            for (line in content.lineSequence().map(String::trim)) {
                when {
                    line.startsWith("#EXT-X-KEY:") && !line.contains("METHOD=NONE") -> throw IOException()
                    line.startsWith("#EXT-X-BYTERANGE") || line == "#EXT-X-DISCONTINUITY" -> throw IOException()
                    line.startsWith("#EXT-X-MAP:") -> {
                        if (parts.isNotEmpty() || line.contains("BYTERANGE")) throw IOException()
                        val ref = Regex("URI=\"([^\"]+)\"").find(line)?.groupValues?.get(1) ?: throw IOException()
                        parts.add(base.resolve(ref).toString())
                    }
                    line.isNotBlank() && !line.startsWith("#") -> parts.add(base.resolve(line).toString())
                }
            }
            if (parts.isEmpty()) throw IOException()
            return parts
        }
    }
}
