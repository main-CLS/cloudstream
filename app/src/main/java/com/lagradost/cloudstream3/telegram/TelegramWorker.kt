package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
import android.os.Build
import android.os.SystemClock
import android.util.AtomicFile
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.work.*
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.result.ResultEpisode
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.downloader.TransferPolicy
import kotlinx.coroutines.*
import androidx.preference.PreferenceManager
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

@Serializable
internal data class Transfer(
    val account: Long,
    val episodes: List<ResultEpisode>,
    val selected: ExtractorLink?,
    val title: String,
    val localUri: String?,
    val video: Boolean,
    val next: Int = 0,
    val sent: Int = 0,
    val awaitingReceipt: Boolean = false,
    val provider: String? = null,
    val requestedQuality: Int = selected?.quality ?: 0
) {
    /** Only the first episode owns the link selected in the picker. */
    fun split(): List<Transfer> {
        if (episodes.size <= 1) return listOf(this)
        return episodes.mapIndexed { index, episode ->
            copy(episodes = listOf(episode), selected = selected.takeIf { index == 0 })
        }
    }

    fun save(path: File) {
        val atomic = AtomicFile(path)
        val data = Json.encodeToString(serializer(), this).toByteArray()
        val stream = atomic.startWrite()
        try {
            stream.write(data)
            atomic.finishWrite(stream)
        } catch (e: Exception) {
            atomic.failWrite(stream)
            throw e
        }
    }
}

class TelegramWorker(private val context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {
    companion object {
        internal const val TAG = "cloudstream.telegram"
        private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private fun root(context: Context) = File(context.noBackupFilesDir, "telegram-jobs").apply { mkdirs() }

        internal fun cancel(context: Context, id: java.util.UUID) {
            val app = context.applicationContext
            val manager = WorkManager.getInstance(app)
            queueScope.launch(Dispatchers.IO) {
                runCatching {
                    manager.cancelWorkById(id).result.get()
                    if (manager.getWorkInfoById(id).get()?.state == WorkInfo.State.CANCELLED) {
                        AtomicFile(File(root(app), id.toString())).delete()
                    }
                }
            }
        }

        internal fun enqueue(activity: Activity, episodes: List<ResultEpisode>, link: ExtractorLink?,
                             title: String, uri: String?, video: Boolean, provider: String?) {
            val app = activity.applicationContext
            Toast.makeText(app, R.string.tg_preparing, Toast.LENGTH_SHORT).show()
            val screen = java.lang.ref.WeakReference(activity)
            queueScope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val owner = withTimeout(20000) {
                            checkNotNull(TelegramSession.loggedIn(app)).getMe().checked().id
                        }
                        val jobs = Transfer(owner, episodes, link, title, uri, video, provider = provider).split()
                        val root = root(app)
                        val batchTime = System.currentTimeMillis()
                        val requests = jobs.mapIndexed { index, job ->
                            val label = TelegramCaption.withQuality(
                                TelegramCaption.title(title, job.episodes.firstOrNull()), job.requestedQuality, 120
                            )
                            OneTimeWorkRequestBuilder<TelegramWorker>()
                                .addTag(TAG)
                                .addTag("title:$label")
                                .addTag("queued:" + (batchTime - index))
                                .apply {
                                    if (index == 0) setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                                }
                                .setConstraints(Constraints.Builder()
                                    .setRequiredNetworkType(NetworkType.CONNECTED).build())
                                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                                .build()
                        }
                        // Persist independently so a retry, cancellation or slow mirror can't block the series.
                        try {
                            requests.forEachIndexed { index, request ->
                                jobs[index].save(File(root, request.id.toString()))
                            }
                            WorkManager.getInstance(app).enqueue(requests).result.get()
                        } catch (e: Exception) {
                            requests.forEach { AtomicFile(File(root, it.id.toString())).delete() }
                            throw e
                        }
                    }
                    Toast.makeText(app, R.string.tg_queued, Toast.LENGTH_SHORT).show()
                    screen.get()?.let { TelegramTransfers.show(it) }
                } catch (_: LinkageError) {
                    Toast.makeText(app, R.string.tg_unavailable, Toast.LENGTH_LONG).show()
                } catch (e: Exception) {
                    ensureActive()
                    Toast.makeText(app, R.string.tg_connection_error, Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private val notificationId = (id.hashCode() and 0x3fffffff) or 1
    private val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val lastProgress = AtomicLong(0)
    private var lastBytes = 0L
    private var lastPhase = 0
    private var displayTitle: String? = null
    private val requestFile get() = File(root(context), id.toString())

    private fun notification(title: String, message: String, active: Boolean) =
        NotificationCompat.Builder(context, TAG).setSmallIcon(R.drawable.ic_telegram_upload)
            .setContentTitle(title).setContentText(message).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(active)
            .setAutoCancel(!active).apply {
                if (active) addAction(0, context.getString(R.string.cancel),
                    WorkManager.getInstance(context).createCancelPendingIntent(id))
            }

    @Synchronized
    private fun progress(title: String, phase: Int, done: Long, total: Long, bytes: Long = done) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastProgress.get()
        val changed = lastPhase != phase || displayTitle != title
        val finished = total > 0 && done >= total
        val elapsed = now - previous
        if (!changed && !finished && elapsed < 1000L) return
        val rate = if (changed || elapsed < 250 || bytes <= lastBytes) 0L else (bytes - lastBytes) * 1000 / elapsed
        lastProgress.set(now)
        lastBytes = bytes
        lastPhase = phase
        displayTitle = title
        val percent = TransferPolicy.percent(done, total)
        fun size(value: Long) = android.text.format.Formatter.formatShortFileSize(context, value)
        val message = context.getString(phase) + when {
            total > 0 -> " · $percent%"
            bytes > 0 -> " · " + size(bytes)
            else -> ""
        } + if (rate > 0 && !finished) " · " + size(rate) + "/s" else ""
        setProgressAsync(workDataOf("title" to title.take(180), "message" to message,
            "percent" to if (total > 0) percent else -1))
        val note = notification(title, message, true).setProgress(100, percent, total <= 0)
        runCatching { if (manager.areNotificationsAllowed()) manager.notify(notificationId, note.build()) }
    }

    private fun NotificationManager.areNotificationsAllowed() =
        Build.VERSION.SDK_INT < 24 || areNotificationsEnabled()

    private fun finish(message: String, success: Boolean): Result {
        requestFile.delete()
        runCatching {
            if (manager.areNotificationsAllowed()) manager.notify(notificationId + 1,
                notification(context.getString(R.string.tg_title), message, false).build())
        }
        val output = workDataOf("message" to message, "title" to displayTitle?.take(180))
        return if (success) Result.success(output) else Result.failure(output)
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= 26) manager.createNotificationChannel(NotificationChannel(
            TAG, context.getString(R.string.tg_title), NotificationManager.IMPORTANCE_LOW))
        val initial = notification(context.getString(R.string.tg_title),
            context.getString(R.string.tg_preparing), true).build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(notificationId, initial, FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(notificationId, initial)
    }

    override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
        val dir = File(context.cacheDir, "tg-$id")
        try {
            val prefs = PreferenceManager.getDefaultSharedPreferences(context)
            val key = context.getString(R.string.tg_parallel_key)
            setProgress(workDataOf("message" to context.getString(R.string.tg_wait_slot)))
            TransferPolicy.uploadSlots.run({ prefs.getInt(key, 6) }) {
                ensureActive()
                try {
                    setForeground(getForegroundInfo())
                } catch (e: Exception) {
                    ensureActive()
                    return@run if (runAttemptCount < 2) Result.retry()
                        else finish(context.getString(R.string.tg_start_failed), false)
                }
                transfer(dir)
            }
        } catch (e: Exception) {
            ensureActive()
            if (runAttemptCount < 2 && (e is IOException || e is TimeoutCancellationException)) Result.retry()
            else finish(context.getString(R.string.tg_failure), false)
        } catch (_: LinkageError) {
            finish(context.getString(R.string.tg_unavailable), false)
        } finally {
            dir.deleteRecursively()
            if (isStopped) withContext(NonCancellable) {
                // Keep checkpoints for constraint changes, discard cancelled jobs only.
                val info = runCatching { WorkManager.getInstance(context).getWorkInfoById(id).get() }.getOrNull()
                if (info?.state == WorkInfo.State.CANCELLED) requestFile.delete()
            }
        }
    }

    private suspend fun transfer(dir: File): Result {
        var job = Json.decodeFromString(Transfer.serializer(), AtomicFile(requestFile).readFully().decodeToString())
        // A process death between sending and receiving acknowledgement must not send twice.
        if (job.awaitingReceipt) return finish(context.getString(R.string.tg_uncertain), false)
        val td = withTimeout(30000) { TelegramSession.loggedIn(context) }
            ?: return finish(context.getString(R.string.tg_login_required), false)
        val me = withTimeout(30000) { td.getMe().checked() }
        if (me.id != job.account) return finish(context.getString(R.string.tg_login_required), false)
        val limit = (if (me.isPremium) 4000L else 2000L) * 1024 * 1024
        val count = job.episodes.size.coerceAtLeast(1)
        var reason = context.getString(R.string.tg_failure)
        for (index in job.next until count) {
            currentCoroutineContext().ensureActive()
            dir.deleteRecursively()
            check(dir.mkdirs())
            val episode = job.episodes.getOrNull(index)
            val base = TelegramCaption.title(job.title, episode)
            val height = job.requestedQuality
            val prefix = if (count > 1) "(" + (index + 1) + "/$count) " else ""
            var label = prefix + TelegramCaption.withQuality(base, height)
            var sent = false
            var sending = false
            try {
                val first = job.selected.takeIf { index == 0 }
                progress(label, if (first == null && job.localUri == null) R.string.tg_resolving
                    else R.string.tg_downloading, 0, 0)
                val staged = TelegramDownload(context, limit, segmentProgress = { done, total, bytes ->
                    progress(label, R.string.tg_downloading, done, total, bytes)
                }) { done, total ->
                    progress(label, R.string.tg_downloading, done, total)
                }.stage(dir, base, first, episode, height, job.localUri)
                if (staged.length() == 0L) throw IOException()
                if (staged.length() > limit) throw FileTooLarge()
                val actual = if (TelegramCaption.knownHeight(height)) height else TelegramUpload.height(staged)
                val title = TelegramCaption.withQuality(base, actual)
                label = prefix + title
                val caption = TelegramSettings.caption(context, title, episode?.apiName ?: job.provider)
                val name = TelegramCaption.withQuality(TransferPolicy.fileName(base), actual, 54)
                val named = File(dir, name + "." + staged.extension)
                val source = if (named == staged || staged.renameTo(named)) named else staged
                if (job.video) progress(label, R.string.tg_processing, 0, 0)
                val file = if (job.video) TelegramUpload.prepareVideo(source) else source
                if (file.length() > limit) throw FileTooLarge()
                progress(label, R.string.tg_uploading, 0, file.length())
                job.copy(awaitingReceipt = true).save(requestFile)
                sending = true
                withTimeout(TimeUnit.HOURS.toMillis(5)) {
                    TelegramUpload.send(td, job.account, file, caption, job.video) { done, total ->
                        progress(label, if (done >= total && total > 0) R.string.tg_confirming
                            else R.string.tg_uploading, done, total)
                    }
                }
                sent = true
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                reason = when (e) {
                    is FileTooLarge -> context.getString(R.string.tg_too_large)
                    is UnsupportedVideo -> context.getString(R.string.tg_format_error)
                    is MissingQuality -> context.getString(R.string.tg_quality_missing)
                    is TelegramError -> context.getString(R.string.tg_error_code, e.code)
                    is TimeoutCancellationException -> context.getString(R.string.tg_uncertain)
                    else -> context.getString(if (sending) R.string.tg_uncertain else R.string.tg_source_failed)
                }
                if (!sending && e is IOException && count == 1 && runAttemptCount < 2) return Result.retry()
                if (e is TelegramError && (e.code == 429 || e.code == 401)) break
            }
            job = job.copy(next = index + 1, sent = job.sent + if (sent) 1 else 0)
            job.save(requestFile)
        }
        val success = job.sent == count
        return finish(when {
            success -> context.getString(R.string.tg_done)
            count == 1 -> reason
            else -> context.getString(R.string.tg_result, job.sent, count, reason)
        }, success)
    }
}
