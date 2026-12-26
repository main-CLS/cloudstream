package com.lagradost.cloudstream3.telegram

import android.app.ActivityManager
import android.content.Context
import android.graphics.BitmapFactory
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import com.arthenica.ffmpegkit.*
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.downloader.UploadSlots
import dev.g000sha256.tdl.dto.InputFileLocal
import dev.g000sha256.tdl.dto.InputThumbnail
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.io.File

internal data class Prepared(val file: File, val info: MediaInfo? = null, val thumb: InputThumbnail? = null)

internal object MediaEngine {
    private val probes = Semaphore(2)
    private val frames = Semaphore(1)
    private val remux = UploadSlots()
    private val audio = UploadSlots()
    private val video = UploadSlots()
    private val init by lazy {
        FFmpegKitConfig.setLogRedirectionStrategy(LogRedirectionStrategy.NEVER_PRINT_LOGS)
        FFmpegKitConfig.setSessionHistorySize(16)
    }

    suspend fun probe(file: File): MediaInfo = probes.withPermit {
        init
        currentCoroutineContext().ensureActive()
        requireMedia(file.canRead() && file.length() > 0)
        val args = listOf("-v","error","-show_streams","-show_format","-of","json") + localInput(file)
        val session = FFprobeKit.executeWithArguments(args.toTypedArray())
        currentCoroutineContext().ensureActive()
        requireMedia(ReturnCode.isSuccess(session.returnCode))
        MediaInfo.parse(session.output)
    }

    private suspend fun execute(args: List<String>, update: (Long) -> Unit = {}): Boolean {
        init
        currentCoroutineContext().ensureActive()
        val done = CompletableDeferred<Boolean>()
        val session = FFmpegKit.executeWithArgumentsAsync(args.toTypedArray(),
            { done.complete(ReturnCode.isSuccess(it.returnCode)) }, {}, { update(it.time.toLong()) })
        return try {
            done.await()
        } catch (e: CancellationException) {
            FFmpegKit.cancel(session.sessionId)
            // The worker owns the output directory. Never delete it underneath a native writer.
            withContext(NonCancellable) { done.await() }
            throw e
        }
    }

    private suspend fun thumbnail(file: File, info: MediaInfo): InputThumbnail? = frames.withPermit {
        val jpg = File(file.parentFile, "preview.jpg")
        for (fraction in listOf(0.1,0.35,0.65)) {
            val args = listOf("-v","error","-y","-threads","2","-ss",(info.duration*fraction).toString()) +
                localInput(file) + listOf("-map","0:"+info.video.index,"-frames:v","1","-vf",
                    "scale=320:320:force_original_aspect_ratio=decrease","-q:v","5","-threads","1",jpg.absolutePath)
            if (!execute(args) || jpg.length() !in 1..199999L) continue
            val bitmap = BitmapFactory.decodeFile(jpg.absolutePath) ?: continue
            try {
                var min = 255
                var max = 0
                for (x in 0 until bitmap.width step 5) for (y in 0 until bitmap.height step 5) {
                    val rgb = bitmap.getPixel(x,y)
                    val value = ((rgb shr 16 and 255) + (rgb shr 8 and 255)*2 + (rgb and 255))/4
                    min = minOf(min,value)
                    max = maxOf(max,value)
                }
                if (max > 28 && max - min > 18)
                    return@withPermit InputThumbnail(InputFileLocal(jpg.absolutePath), bitmap.width, bitmap.height)
            } finally { bitmap.recycle() }
        }
        null
    }

    private fun softwareEncoder(info: MediaInfo): String? = runCatching {
        android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).codecInfos
            .firstOrNull { codec ->
                codec.isEncoder && (if (Build.VERSION.SDK_INT >= 29) codec.isSoftwareOnly
                    else codec.name.startsWith("OMX.google.")) &&
                    "video/avc" in codec.supportedTypes &&
                    codec.getCapabilitiesForType("video/avc").videoCapabilities
                        ?.isSizeSupported(info.width,info.height) == true
            }?.name
    }.getOrNull()

    private fun cool(context: Context, heavy: Boolean, p: MediaOptions): Boolean {
        val power = context.getSystemService(PowerManager::class.java) ?: return true
        if (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE)
            return false
        return !heavy || !(power.isPowerSaveMode || p.charging) ||
            context.getSystemService(BatteryManager::class.java)?.isCharging == true
    }

    suspend fun combine(args: List<String>) = remux.run { requireMedia(execute(args), Problem.STREAMS) }

    init {
        listOf(remux, audio, video).forEach { it.resize(1) }
    }

    suspend fun prepare(context: Context, source: File, options: MediaOptions, asVideo: Boolean,
                        limit: Long, preview: Boolean = true,
                        status: (Int,Long,Long,String) -> Unit): Prepared = withContext(Dispatchers.IO) {
        if (source.length() > limit) throw FileTooLarge()
        if (!asVideo && !options.processDocument) return@withContext Prepared(source)
        try {
            status(R.string.media_analyse,0,0,"")
            val input = probe(source)
            val detail = input.width.toString()+"×"+input.height+" · "+input.video.codec+" · "+
                input.audio.joinToString { it.language.ifBlank { "?" } }.take(96)
            status(R.string.media_detect,0,0,detail)
            val plan = MediaPlan.build(input,options,progressive(source),asVideo)
            val summary = detail+" → "+(plan.ordered.firstOrNull()?.language ?: "—")
            var output = source
            var info = input
            if (!plan.direct) {
                val slots = when {
                    plan.encode -> video
                    plan.convert.isNotEmpty() -> audio
                    else -> remux
                }
                val high = Runtime.getRuntime().availableProcessors() >= 6 &&
                    context.getSystemService(ActivityManager::class.java)?.isLowRamDevice == false
                slots.resize(if (high && options.parallel) 2 else 1)
                status(R.string.media_reorder,0,0,summary)
                slots.run {
                    requireMedia(cool(context,plan.encode,options), Problem.POWER)
                    val dir = File(source.parentFile,"prepared").apply { mkdirs() }
                    val estimate = if (plan.encode) maxOf(source.length(),
                        (input.width.toLong()*input.height*5*input.duration/8).toLong()) else source.length()
                    requireMedia(dir.usableSpace > estimate + 32L*1024*1024, Problem.SPACE)
                    output = File(dir,source.nameWithoutExtension + if (asVideo) ".mp4" else ".mkv")
                    val phase = when {
                        plan.encode -> R.string.media_video
                        plan.convert.isNotEmpty() -> R.string.media_audio
                        else -> R.string.media_remux
                    }
                    val duration = (input.duration*1000).toLong()
                    status(phase,0,duration,summary)
                    suspend fun convert(encoder: String?) = execute(plan.command(source, output, encoder)) { ms ->
                        if (ms >= duration && asVideo) status(R.string.media_fast,0,0,summary)
                        else if (ms > 0) status(phase,ms,duration,summary)
                    }
                    var success = (!plan.encode || options.hardware) && convert(null)
                    if (!success && plan.encode && options.software && cool(context,true,options)) {
                        softwareEncoder(input)?.let { success = convert(it) }
                    }
                    requireMedia(success, if (plan.encode) Problem.VIDEO else Problem.INVALID)
                    if (output.length() > limit) throw FileTooLarge()
                    status(R.string.media_validate,0,0,summary)
                    info = probe(output)
                }
            }
            status(R.string.media_validate,0,0,summary)
            plan.validate(info,!asVideo || progressive(output))
            if (!asVideo) return@withContext Prepared(output)
            // A readable moov does not guarantee the first frame can be decoded.
            frames.withPermit {
                requireMedia(execute(listOf("-v","error","-xerror","-threads","2") + localInput(output) +
                    listOf("-map","0:"+info.video.index,"-frames:v","1","-abort_on","empty_output","-f","null","-")))
            }
            val thumb = if (preview) {
                status(R.string.media_thumb,0,0,summary)
                try { thumbnail(output,info) } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
            } else null
            Prepared(output,info,thumb)
        } catch (e: MediaFailure) {
            throw e
        } catch (e: FileTooLarge) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw MediaFailure(Problem.INVALID)
        }
    }
}
