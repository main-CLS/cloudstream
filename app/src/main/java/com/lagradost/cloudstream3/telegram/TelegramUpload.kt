package com.lagradost.cloudstream3.telegram

import android.media.MediaMetadataRetriever
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collect
import java.io.File

internal object TelegramUpload {
    fun height(source: File): Int = runCatching {
        val reader = MediaMetadataRetriever()
        try {
            reader.setDataSource(source.absolutePath)
            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        } finally {
            reader.release()
        }
    }.getOrDefault(0)

    internal fun videoContent(prepared: Prepared, caption: FormattedText): InputMessageVideo {
        val info = checkNotNull(prepared.info)
        val width = if (info.rotated) info.height else info.width
        val height = if (info.rotated) info.width else info.height
        val video = InputVideo(InputFileLocal(prepared.file.absolutePath), prepared.thumb, null, 0,
            intArrayOf(), info.duration.toInt().coerceAtLeast(1), width, height, progressive(prepared.file))
        return InputMessageVideo(video, caption, false, null, false)
    }

    /** A pending Message isn't a receipt. Keep the local file until the matching TDLib update. */
    suspend fun send(
        client: TdlClient,
        ownerId: Long,
        prepared: Prepared,
        captionText: String,
        video: Boolean,
        progress: (Long, Long) -> Unit
    ) = coroutineScope {
        check(client.getMe().checked().id == ownerId)
        val chat = client.createPrivateChat(ownerId, false).checked()
        val caption = FormattedText(captionText, emptyArray())
        val file = prepared.file
        val content = if (video) videoContent(prepared, caption) else InputMessageDocument(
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
            fun verify(message: Message) {
                check(message.sendingState == null && message.chatId == chat.id)
                check(if (video) message.content is MessageVideo else message.content is MessageDocument)
            }
            if (pending.sendingState == null) return@coroutineScope verify(pending)
            try {
                while (true) {
                    when (val result = receipts.receive()) {
                        is UpdateMessageSendSucceeded -> if (result.oldMessageId == pending.id &&
                            result.message.chatId == chat.id) {
                            verify(result.message)
                            break
                        }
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
