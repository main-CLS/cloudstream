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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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
    val provider: String? = null
) {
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
        private val transfers = Semaphore(2)
        private val queueScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

        private fun root(context: Context) = File(context.noBackupFilesDir, "telegram-jobs").apply { mkdirs() }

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
                        val request = OneTimeWorkRequestBuilder<TelegramWorker>()
                            .addTag(TAG)
                            .addTag("title:" + TelegramCaption.title(title, episodes.firstOrNull()).take(120))
                            .addTag("queued:" + System.currentTimeMillis())
                            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                            .setConstraints(Constraints.Builder()
                                .setRequiredNetworkType(NetworkType.CONNECTED).build())
                            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                            .build()
                        // Provider headers and episode data do not belong in WorkManager's Data.
                        val path = File(root(app), request.id.toString())
                        Transfer(owner, episodes, link, title, uri, video, provider = provider).save(path)
                        try {
                            WorkManager.getInstance(app).enqueue(request).result.get()
                        } catch (e: Exception) {
                            path.delete()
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
    private val requestFile get() = File(root(context), id.toString())

    private fun notification(title: String, message: String, active: Boolean) =
        NotificationCompat.Builder(context, TAG).setSmallIcon(R.drawable.ic_telegram_upload)
            .setContentTitle(title).setContentText(message).setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE).setOngoing(active)
            .setAutoCancel(!active).apply {
                if (active) addAction(0, context.getString(R.string.cancel),
                    WorkManager.getInstance(context).createCancelPendingIntent(id))
            }

    private fun progress(title: String, phase: Int, done: Long, total: Long) {
        val now = SystemClock.elapsedRealtime()
        val previous = lastProgress.get()
        if (done > 0 && (now - previous < 800 || !lastProgress.compareAndSet(previous, now))) return
        val percent = TransferPolicy.percent(done, total)
        val message = context.getString(phase) + when {
            total > 0 -> " · $percent%"
            done > 0 -> " · " + android.text.format.Formatter.formatShortFileSize(context, done)
            else -> ""
        }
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
        val output = workDataOf("message" to message)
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
            try {
                setForeground(getForegroundInfo())
            } catch (e: Exception) {
                ensureActive()
                return@withContext if (runAttemptCount < 2) Result.retry()
                    else finish(context.getString(R.string.tg_start_failed), false)
            }
            transfers.withPermit { transfer(dir) }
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
            val title = TelegramCaption.title(job.title, episode)
            val caption = TelegramSettings.caption(context, title, episode?.apiName ?: job.provider)
            val label = if (count > 1) "(${index + 1}/$count) $title" else title
            var sent = false
            var sending = false
            try {
                progress(label, R.string.tg_downloading, 0, 0)
                val source = TelegramDownload(context, limit) { done, total ->
                    progress(label, R.string.tg_downloading, done, total)
                }.stage(dir, title, job.selected.takeIf { index == 0 }, episode,
                    job.selected?.quality ?: 0, job.localUri)
                if (source.length() == 0L) throw IOException()
                if (source.length() > limit) throw FileTooLarge()
                sending = true
                progress(label, R.string.tg_uploading, 0, source.length())
                job.copy(awaitingReceipt = true).save(requestFile)
                withTimeout(TimeUnit.HOURS.toMillis(5)) {
                    TelegramUpload.send(td, job.account, source, caption, job.video) { done, total ->
                        progress(label, R.string.tg_uploading, done, total)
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
