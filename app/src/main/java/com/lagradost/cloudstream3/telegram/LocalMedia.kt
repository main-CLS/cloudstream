package com.lagradost.cloudstream3.telegram

import android.content.Context
import android.widget.Toast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.utils.downloader.DownloadFileManagement.getBasePath
import com.lagradost.cloudstream3.utils.downloader.VideoDownloadManager
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

/** Only publish a new sibling in the user's chosen folder. Never replace a managed download. */
internal object LocalMedia {
    fun snapshot(context: Context): String? = MediaSettings.read(context).takeIf { it.local }?.let {
        Json.encodeToString(MediaOptions.serializer(),it.copy(processVideo = true))
    }

    suspend fun copy(context: Context, id: Int, name: String, folder: String?, settings: String) =
        withContext(Dispatchers.IO) {
            val token = UUID.randomUUID().toString()
            val dir = File(context.cacheDir,"local-$token")
            try {
                val options = Json.decodeFromString(MediaOptions.serializer(),settings)
                val info = checkNotNull(VideoDownloadManager.getDownloadFileInfo(context,id))
                check(dir.mkdirs())
                requireMedia(dir.usableSpace > info.fileLength + 32L*1024*1024,Problem.SPACE)
                val source = TelegramDownload(context,Long.MAX_VALUE) { _,_ -> }
                    .stage(dir,name,null,null,0,info.path.toString())
                val prepared = MediaEngine.prepare(context,source,options,true,Long.MAX_VALUE,false) { _,_,_,_ -> }
                if (prepared.file == source) return@withContext
                val parent = checkNotNull(context.getBasePath().first?.gotoDirectory(folder,false))
                val filename = name.take(90)+" · MP4 "+token.take(12)+".mp4"
                check(parent.findFile(filename) == null)
                val result = parent.createFileOrThrow(filename)
                try {
                    result.openOutputStreamOrThrow(false).use { output ->
                        prepared.file.inputStream().use { input ->
                            val buf = ByteArray(128*1024)
                            while (true) {
                                ensureActive()
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf,0,n)
                            }
                        }
                    }
                } catch (e: Exception) {
                    runCatching { result.deleteOrThrow() }
                    throw e
                }
            } catch (e: Exception) {
                ensureActive()
                withContext(Dispatchers.Main) {
                    Toast.makeText(context,R.string.media_original_safe,Toast.LENGTH_LONG).show()
                }
            } finally { dir.deleteRecursively() }
        }
}
