package com.lagradost.cloudstream3.telegram

import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaCodec.BufferInfo
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.flow.collect
import java.io.File
import java.nio.ByteBuffer

internal class UnsupportedVideo : Exception()

internal object TelegramUpload {
    // Only remuxing needs the large direct buffer. Native MP4s never wait for it.
    private val remuxSlots = Semaphore(2)

    fun height(source: File): Int = runCatching {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(source.absolutePath)
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        } finally {
            reader.release()
        }
    }.getOrDefault(0)

    /** HLS segments are usually TS. Repackage supported tracks without encoding them again. */
    suspend fun prepareVideo(source: File): File {
        if (source.inputStream().use { stream ->
                val header = ByteArray(8)
                stream.read(header) == 8 && String(header, 4, 4, Charsets.US_ASCII) == "ftyp"
            }) return source
        return remuxSlots.withPermit { remux(source) }
    }

    private suspend fun remux(source: File): File {
        val output = File(File(source.parentFile, "video").apply { mkdirs() }, source.nameWithoutExtension + ".mp4")
        val input = MediaExtractor()
        try {
            input.setDataSource(source.absolutePath)
            val muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            try {
                val tracks = mutableMapOf<Int, Int>()
                var video = false
                for (i in 0 until input.trackCount) {
                    val format = input.getTrackFormat(i)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/")) video = true
                    else if (!mime.startsWith("audio/")) continue
                    input.selectTrack(i)
                    tracks[i] = muxer.addTrack(format)
                }
                if (!video) throw UnsupportedVideo()
                muxer.start()
                val buffer = ByteBuffer.allocateDirect(8 * 1024 * 1024)
                val info = BufferInfo()
                val origin = input.sampleTime
                while (input.sampleTrackIndex >= 0) {
                    currentCoroutineContext().ensureActive()
                    buffer.clear()
                    val size = input.readSampleData(buffer, 0)
                    if (size < 0) break
                    val flags = if (input.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                        android.media.MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, (input.sampleTime - origin).coerceAtLeast(0), flags)
                    muxer.writeSampleData(tracks.getValue(input.sampleTrackIndex), buffer, info)
                    if (!input.advance()) break
                }
                muxer.stop()
            } finally {
                muxer.release()
            }
            return output
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            throw UnsupportedVideo()
        } finally {
            input.release()
        }
    }

    private fun videoContent(file: File, caption: FormattedText): InputMessageVideo {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(file.absolutePath)
            fun read(key: Int) = reader.extractMetadata(key)?.toIntOrNull() ?: 0
            val width = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            val height = read(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            val duration = read(MediaMetadataRetriever.METADATA_KEY_DURATION) / 1000
            if (width <= 0 || height <= 0) throw UnsupportedVideo()
            val video = InputVideo(InputFileLocal(file.absolutePath), null, null, 0,
                intArrayOf(), duration, width, height, false)
            return InputMessageVideo(video, caption, false, null, false)
        } catch (_: Exception) {
            throw UnsupportedVideo()
        } finally {
            reader.release()
        }
    }

    /** A pending Message isn't a receipt. Keep the local file until the matching TDLib update. */
    suspend fun send(
        client: TdlClient,
        ownerId: Long,
        source: File,
        captionText: String,
        video: Boolean,
        progress: (Long, Long) -> Unit
    ) = coroutineScope {
        check(client.getMe().checked().id == ownerId)
        val chat = client.createPrivateChat(ownerId, false).checked()
        val caption = FormattedText(captionText, emptyArray())
        val file = source
        val content = if (video) videoContent(file, caption) else InputMessageDocument(
            InputDocument(InputFileLocal(file.absolutePath), null, true), caption)
        val receipts = Channel<Update>(Channel.UNLIMITED)
        val listener = launch(start = CoroutineStart.UNDISPATCHED) {
            client.allUpdates.collect { event ->
                when (event) {
                    is UpdateMessageSendSucceeded, is UpdateMessageSendFailed -> receipts.send(event)
                    is UpdateFile -> if (event.file.local.path == file.absolutePath) {
                        progress(event.file.remote.uploadedSize, file.length())
                    }
                    is UpdateAuthorizationState -> if (event.authorizationState !is AuthorizationStateReady)
                        receipts.close()
                    else -> Unit
                }
            }
        }
        try {
            val pending = client.sendMessage(chat.id, inputMessageContent = content).checked()
            if (pending.sendingState == null) return@coroutineScope
            try {
                while (true) {
                    when (val result = receipts.receive()) {
                        is UpdateMessageSendSucceeded -> if (result.oldMessageId == pending.id &&
                            result.message.chatId == chat.id) break
                        is UpdateMessageSendFailed -> if (result.oldMessageId == pending.id &&
                            result.message.chatId == chat.id)
                            throw TelegramError(result.error.code, result.error.message)
                        else -> Unit
                    }
                }
            } catch (e: CancellationException) {
                // Delete just this pending upload, never a user's existing message.
                withContext(NonCancellable) {
                    withTimeoutOrNull(5000) {
                        client.deleteMessages(chat.id, longArrayOf(pending.id), true)
                    }
                }
                throw e
            }
        } finally {
            listener.cancel()
            receipts.cancel()
        }
    }
}
