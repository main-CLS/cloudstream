package com.lagradost.cloudstream3.telegram

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import kotlin.math.abs

@Serializable
internal data class MediaOptions(
    val automatic: Boolean = true,
    val primary: String = "hin",
    val secondary: String = "eng",
    val others: String = "",
    val keepAll: Boolean = true,
    val preserveAudio: Boolean = true,
    val preferDub: Boolean = true,
    val strict: Boolean = false,
    val skip: Boolean = false,
    val pauseUnknown: Boolean = false,
    val manual: Boolean = false,
    val track: Int? = null,
    val original: Boolean = false,
    val processVideo: Boolean = true,
    val processDocument: Boolean = false,
    val local: Boolean = false,
    val textSubs: Boolean = false,
    val hardware: Boolean = false,
    val software: Boolean = false,
    val charging: Boolean = false,
    val parallel: Boolean = false
)

internal enum class Problem {
    INVALID, HINDI, CHOOSE, SUBTITLES, VIDEO, HDR, SPACE, DISABLED, POWER, STREAMS
}

internal class MediaFailure(val problem: Problem, val choices: List<String> = emptyList()) : Exception()
internal fun requireMedia(ok: Boolean, problem: Problem = Problem.INVALID) {
    if (!ok) throw MediaFailure(problem)
}

internal object Languages {
    private val codes by lazy {
        val map = mutableMapOf<String, String>()
        for (code in Locale.getISOLanguages()) {
            val locale = Locale.forLanguageTag(code)
            val iso = runCatching { locale.isO3Language }.getOrNull() ?: continue
            map[code] = iso
            map[locale.getDisplayLanguage(Locale.ENGLISH).lowercase()] = iso
        }
        map + mapOf("हिन्दी" to "hin", "हिंदी" to "hin", "fre" to "fra", "ger" to "deu",
            "chi" to "zho", "jpn" to "jpn", "eng" to "eng", "hin" to "hin")
    }
    fun code(raw: String): String {
        val key = raw.trim().lowercase().substringBefore('-').substringBefore('_')
        if (key in setOf("und", "mul", "zxx", "unk", "mis")) return ""
        return codes[key] ?: key.takeIf { it.matches(Regex("[a-z]{3}")) }.orEmpty()
    }

    fun infer(tag: String, title: String): String = code(tag).ifEmpty {
        val words = title.lowercase().split(Regex("[^\\p{L}\\p{M}]+"))
        words.mapNotNull { codes[it] }.distinct().singleOrNull().orEmpty()
    }

    fun order(audio: List<Track>, options: MediaOptions): List<Track> {
        val choices = audio.mapIndexed { n, t -> "#"+(n+1)+" · "+t.label }
        val normal = audio.filterNot { it.special }
        if (options.strict && normal.none { code(it.tag) == "hin" }) throw MediaFailure(Problem.HINDI)
        val manual = options.track?.let { audio.getOrNull(it) }
        if (audio.isNotEmpty() && manual == null && (options.manual || options.track != null ||
                (options.pauseUnknown && audio.any { it.language.isEmpty() })))
            throw MediaFailure(Problem.CHOOSE, choices)
        val ranks = if (options.automatic) (listOf(options.primary, options.secondary) +
            options.others.split(',')).map(::code).filter { it.isNotEmpty() }.distinct() else emptyList()
        fun rank(t: Track) = ranks.indexOf(t.language).takeIf { it >= 0 } ?: Int.MAX_VALUE
        val suitable = normal.ifEmpty { audio }
        val preferred = suitable.filter { rank(it) < Int.MAX_VALUE }
            .minWithOrNull(compareBy<Track> { rank(it) }
                .thenByDescending { options.preferDub && it.dub }
                .thenByDescending { it.codec == "aac" }
                .thenByDescending { it.channels }.thenByDescending { it.rate }.thenByDescending { it.default })
        val first = manual ?: preferred ?: audio.firstOrNull { it.default } ?: suitable.firstOrNull()
            ?: return emptyList()
        if (!options.keepAll) return listOf(first)
        return listOf(first) + audio.filterNot { it.index == first.index }.sortedBy(::rank)
    }
}

internal data class Track(
    val index: Int, val type: String, val codec: String, val tag: String = "", val title: String = "",
    val default: Boolean = false, val comment: Boolean = false, val dub: Boolean = false,
    val channels: Int = 0, val rate: Long = 0, val start: Double? = null, val forced: Boolean = false
) {
    val language get() = Languages.infer(tag, title)
    val special get() = comment || Regex("commentary|audio description|descriptive|visually impaired|director.s comments", RegexOption.IGNORE_CASE).containsMatchIn(title)
    val label get() = listOf(language.ifEmpty { "?" }, codec, channels.toString()+"ch",
        title.filterNot { it.isISOControl() }.take(40).takeUnless { "://" in it }.orEmpty()).joinToString(" ")
}

internal data class MediaInfo(
    val format: String, val duration: Double, val width: Int, val height: Int,
    val pixel: String, val hdr: Boolean, val tracks: List<Track>, val rotated: Boolean = false
) {
    val video get() = tracks.single { it.type == "video" }
    val audio get() = tracks.filter { it.type == "audio" }
    val subs get() = tracks.filter { it.type == "subtitle" }
    val mp4 get() = "mp4" in format.split(',')

    companion object {
        private fun JsonObject.value(key: String) = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
        fun parse(json: String): MediaInfo {
            val root = Json.parseToJsonElement(json).jsonObject
            val format = root.getValue("format").jsonObject
            val streams = root.getValue("streams").jsonArray.map { it.jsonObject }
            requireMedia(streams.size in 1..128)
            val tracks = streams.mapNotNull { s ->
                val tags = s["tags"]?.jsonObject ?: JsonObject(emptyMap())
                val flags = s["disposition"]?.jsonObject ?: JsonObject(emptyMap())
                fun flag(name: String) = flags.value(name) == "1"
                if (flag("attached_pic")) return@mapNotNull null
                Track(s.value("index").toInt(), s.value("codec_type"), s.value("codec_name"),
                    tags.value("language"), tags.value("title").ifBlank { tags.value("handler_name") },
                    flag("default"), flag("comment") || flag("visual_impaired") || flag("hearing_impaired") ||
                        flag("descriptions"), flag("dub"), s.value("channels").toIntOrNull() ?: 0,
                    s.value("bit_rate").toLongOrNull() ?: 0, s.value("start_time").toDoubleOrNull(), flag("forced"))
            }
            val v = tracks.singleOrNull { it.type == "video" } ?: throw MediaFailure(Problem.STREAMS)
            val stream = streams.first { it.value("index") == v.index.toString() }
            val side = stream["side_data_list"]?.jsonArray.orEmpty()
            val brand = format["tags"]?.jsonObject?.value("major_brand")?.trim()
            val container = if (brand == "qt" || brand?.startsWith("3g") == true) brand else format.value("format_name")
            val result = MediaInfo(container, format.value("duration").toDoubleOrNull() ?: 0.0,
                stream.value("width").toInt(), stream.value("height").toInt(), stream.value("pix_fmt"),
                stream.value("color_transfer") in setOf("smpte2084","arib-std-b67") ||
                    side.any { "DOVI" in it.toString() || "Mastering display" in it.toString() }, tracks,
                side.any { abs(it.jsonObject.value("rotation").toIntOrNull() ?: 0) % 180 == 90 })
            requireMedia(result.duration.isFinite() && result.duration > 0 && result.width in 1..16384 &&
                result.height in 1..16384 && v.codec.isNotBlank())
            return result
        }
    }
}

/** Inspect box boundaries, including extended lengths. Never search compressed payload for atom names. */
internal fun progressive(file: File): Boolean = runCatching {
    RandomAccessFile(file, "r").use { input ->
        var metadata = false
        var media = false
        var header = false
        var boxes = 0
        while (input.filePointer < input.length()) {
            if (++boxes > 100000) return false
            val start = input.filePointer
            var size = input.readInt().toLong() and 0xffffffffL
            val type = input.readInt()
            val extended = size == 1L
            if (extended) size = input.readLong()
            if (!extended && size == 0L) size = input.length() - start
            if (size < (if (extended) 16 else 8) || size > input.length() - start) return false
            when (type) {
                0x66747970 -> header = true
                0x6d6f6f76 -> metadata = true
                0x6d6f6f66 -> return false
                0x6d646174 -> if (!metadata || size <= 8) return false else media = true
            }
            input.seek(start + size)
        }
        header && metadata && media
    }
}.getOrDefault(false)

internal const val FORMATS = "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpegts,mpeg,flv,ogg,asf,aac,webvtt,srt,ass"
internal fun localInput(file: File) = listOf("-protocol_whitelist","file","-format_whitelist",FORMATS,"-i",file.absolutePath)

internal data class MediaPlan(val input: MediaInfo, val ordered: List<Track>, val video: Boolean,
    val encode: Boolean, val convert: Set<Int>, val direct: Boolean) {
    companion object {
        fun build(info: MediaInfo, p: MediaOptions, fast: Boolean, video: Boolean): MediaPlan {
            val audio = Languages.order(info.audio, p)
            val encode = video && !(info.video.codec == "h264" && info.pixel in listOf("yuv420p","yuvj420p") ||
                p.original && info.video.codec == "hevc")
            requireMedia(!encode || !info.hdr, Problem.HDR)
            requireMedia(!encode || p.hardware || p.software, Problem.VIDEO)
            val convert = if (!video) emptySet() else audio.filter {
                it.codec != "aac" && !(p.original && p.preserveAudio && it.codec in listOf("ac3","eac3","alac","mp3"))
            }.map { it.index }.toSet()
            if (video) requireMedia(info.subs.all { it.codec == "mov_text" || p.textSubs &&
                it.codec in listOf("subrip","ass","ssa","webvtt","text") }, Problem.SUBTITLES)
            val ordered = audio == info.audio && audio.withIndex().all { (n,t) -> t.default == (n == 0) }
            val direct = ordered && (!video || (info.mp4 && fast && !encode && convert.isEmpty() &&
                info.subs.all { it.codec == "mov_text" }))
            requireMedia(!video || p.processVideo || direct, Problem.DISABLED)
            return MediaPlan(info, audio, video, encode, convert, direct)
        }
    }

    fun command(source: File, output: File, encoder: String? = null): List<String> = buildList {
        addAll(listOf("-v","error","-xerror","-y","-threads","2","-noautorotate"))
        addAll(localInput(source))
        addAll(listOf("-map","0:"+input.video.index))
        ordered.forEach { addAll(listOf("-map","0:"+it.index)) }
        input.subs.forEach { addAll(listOf("-map","0:"+it.index)) }
        if (!video) addAll(listOf("-map","0:t?"))
        addAll(listOf("-map_metadata","0","-c","copy"))
        if (encode) addAll(listOf("-c:v:0","h264_mediacodec","-pix_fmt","yuv420p","-b:v",
            maxOf(input.video.rate, input.width.toLong()*input.height*5L).toString()))
        if (encode && encoder != null) addAll(listOf("-codec_name:v:0",encoder))
        ordered.forEachIndexed { i,t ->
            addAll(listOf("-disposition:a:"+i, if (i == 0) "+default" else "-default"))
            if (t.language.isNotBlank()) addAll(listOf("-metadata:s:a:"+i,"language="+t.language))
            if (t.title.isNotBlank()) addAll(listOf("-metadata:s:a:"+i,"handler_name="+t.title))
            if (t.index in convert) addAll(listOf("-c:a:"+i,"aac","-b:a:"+i,
                (96*t.channels.coerceIn(1,8)).toString()+"k"))
        }
        if (video) {
            input.subs.forEachIndexed { i,t ->
                val flags = listOfNotNull("default".takeIf { t.default },"forced".takeIf { t.forced })
                addAll(listOf("-disposition:s:"+i,flags.joinToString("+").ifBlank { "0" }))
                if (t.codec != "mov_text") addAll(listOf("-c:s:"+i,"mov_text"))
            }
            addAll(listOf("-movflags","+faststart"))
        }
        add(output.absolutePath)
    }

    fun validate(result: MediaInfo, fast: Boolean) {
        requireMedia(!video || (result.mp4 && fast))
        requireMedia(result.width == input.width && result.height == input.height &&
            result.rotated == input.rotated && (!input.hdr || result.hdr) &&
            abs(result.duration - input.duration) < 1.5 &&
            result.video.codec == (if (encode) "h264" else input.video.codec))
        requireMedia(result.audio.size == ordered.size && result.subs.size == input.subs.size)
        result.audio.zip(ordered).forEachIndexed { n,(out,src) ->
            requireMedia(out.default == (n == 0) && out.language == src.language &&
                out.codec == (if (src.index in convert) "aac" else src.codec) && out.channels == src.channels)
            val before = input.video.start
            val after = result.video.start
            if (before != null && after != null && src.start != null && out.start != null)
                requireMedia(abs((src.start-before)-(out.start-after)) < 0.25)
        }
        result.subs.zip(input.subs).forEach { (out,src) ->
            requireMedia(out.language == src.language && out.forced == src.forced && out.default == src.default, Problem.SUBTITLES)
        }
    }
}
