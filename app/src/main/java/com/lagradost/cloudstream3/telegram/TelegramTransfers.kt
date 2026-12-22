package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lagradost.cloudstream3.R

/** Observe persisted work even after the picker is dismissed or the app is restarted. */
internal object TelegramTransfers {
    fun show(activity: Activity) {
        if (activity.isDestroyed || activity.isFinishing) return
        val owner = activity as? LifecycleOwner ?: return
        val manager = WorkManager.getInstance(activity)
        val space = (16 * activity.resources.displayMetrics.density).toInt()
        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(space, space, space, space)
        }
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.tg_transfers)
            .setView(ScrollView(activity).apply { addView(list) })
            .setPositiveButton(android.R.string.ok, null).create()
        val work = manager.getWorkInfosByTagLiveData(TelegramWorker.TAG)
        fun WorkInfo.tag(key: String) = tags.firstOrNull { it.startsWith(key) }?.removePrefix(key)
        val rows = mutableMapOf<java.util.UUID, LinearLayout>()
        val observer = Observer<List<WorkInfo>> { jobs ->
            val ordered = jobs.sortedByDescending { it.tag("queued:")?.toLongOrNull() ?: 0L }
            val visible = ordered.filterNot { it.state.isFinished } +
                ordered.filter { it.state.isFinished }.take(15)
            if (visible.isEmpty()) {
                list.removeAllViews()
                list.addView(TextView(activity).apply { setText(R.string.tg_empty) })
            } else if (rows.isEmpty()) list.removeAllViews()
            rows.keys.retainAll(visible.map { it.id }.toSet())
            for ((index, job) in visible.withIndex()) {
                val row = rows.getOrPut(job.id) {
                    LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, 0, 0, space)
                        addView(TextView(activity).apply { textSize = 16f })
                        addView(TextView(activity))
                        addView(ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal))
                        addView(Button(activity).apply {
                            setText(R.string.cancel)
                            setOnClickListener { manager.cancelWorkById(job.id) }
                        })
                    }
                }
                if (list.indexOfChild(row) != index) {
                    list.removeView(row)
                    list.addView(row, index)
                }
                val active = !job.state.isFinished
                val data = job.progress
                (row.getChildAt(0) as TextView).text = data.getString("title") ?: job.tag("title:")
                    ?: activity.getString(R.string.tg_title)
                (row.getChildAt(1) as TextView).text = when (job.state) {
                    WorkInfo.State.RUNNING -> data.getString("message") ?: activity.getString(R.string.tg_preparing)
                    WorkInfo.State.SUCCEEDED -> activity.getString(R.string.tg_done)
                    WorkInfo.State.FAILED -> job.outputData.getString("message") ?: activity.getString(R.string.tg_start_failed)
                    WorkInfo.State.CANCELLED -> activity.getString(R.string.tg_cancelled)
                    else -> activity.getString(if (job.runAttemptCount > 0) R.string.tg_retrying else R.string.tg_waiting)
                }
                val percent = if (job.state == WorkInfo.State.RUNNING) data.getInt("percent", -1) else -1
                (row.getChildAt(2) as ProgressBar).apply {
                    visibility = if (active) android.view.View.VISIBLE else android.view.View.GONE
                    isIndeterminate = percent < 0
                    if (percent >= 0) progress = percent
                }
                row.getChildAt(3).visibility = row.getChildAt(2).visibility
            }
            while (list.childCount > visible.size && visible.isNotEmpty()) list.removeViewAt(visible.size)
        }
        dialog.setOnDismissListener { work.removeObserver(observer) }
        dialog.show()
        work.observe(owner, observer)
    }
}
