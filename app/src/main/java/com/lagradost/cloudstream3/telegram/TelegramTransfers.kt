package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.view.ViewGroup
import android.view.View
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.Observer
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.lagradost.cloudstream3.R
import java.util.UUID

/** The same persisted queue powers the Downloads tab, settings dialog and upload picker. */
internal object TelegramTransfers {
    private data class Row(val id: UUID?, val title: String, val status: String,
                           val active: Boolean, val percent: Int = -1, val recoverable: Boolean = false)

    private class Holder(val box: LinearLayout) : RecyclerView.ViewHolder(box) {
        val title = TextView(box.context).apply { textSize = 16f }
        val status = TextView(box.context).apply { textSize = 14f }
        val bar = ProgressBar(box.context, null, android.R.attr.progressBarStyleHorizontal)
        val cancel = Button(box.context).apply { setText(R.string.cancel) }

        init {
            val space = (16 * box.resources.displayMetrics.density).toInt()
            box.layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            box.orientation = LinearLayout.VERTICAL
            box.setPadding(space, space, space, space / 2)
            box.addView(title)
            box.addView(status)
            box.addView(bar)
            box.addView(cancel, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = android.view.Gravity.END })
        }
    }

    private class Rows : ListAdapter<Row, Holder>(object : DiffUtil.ItemCallback<Row>() {
        override fun areItemsTheSame(old: Row, new: Row) = old.id == new.id
        override fun areContentsTheSame(old: Row, new: Row) = old == new
    }) {
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(LinearLayout(parent.context))

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = getItem(position)
            holder.title.text = row.title
            holder.status.text = row.status
            holder.status.visibility = if (row.status.isEmpty()) View.GONE else View.VISIBLE
            holder.bar.visibility = if (row.active) View.VISIBLE else View.GONE
            holder.cancel.visibility = if (row.active || row.recoverable) View.VISIBLE else View.GONE
            holder.cancel.setText(if (row.active) R.string.cancel else R.string.media_recover)
            holder.bar.isIndeterminate = row.percent < 0
            if (row.percent >= 0) holder.bar.progress = row.percent
            holder.cancel.setOnClickListener {
                row.id?.let { id ->
                    if (row.active) TelegramWorker.cancel(it.context,id)
                    else {
                        var context = it.context
                        while (context is android.content.ContextWrapper && context !is Activity) context = context.baseContext
                        (context as? Activity)?.let { activity -> TelegramWorker.recover(activity,id) }
                    }
                }
            }
        }
    }

    private fun WorkInfo.tag(key: String) = tags.firstOrNull { it.startsWith(key) }?.removePrefix(key)

    fun bind(owner: LifecycleOwner, list: RecyclerView, clear: Button): () -> Unit {
        val context = list.context
        val work = WorkManager.getInstance(context).getWorkInfosByTagLiveData(TelegramWorker.TAG)
        val adapter = Rows()
        list.layoutManager = LinearLayoutManager(context)
        list.itemAnimator = null
        list.adapter = adapter
        val history = context.getSharedPreferences("telegram_display", android.content.Context.MODE_PRIVATE)
        val key = "cleared_upload_ids"
        fun render(jobs: List<WorkInfo>) {
            val hidden = history.getStringSet(key, emptySet()).orEmpty()
            val ordered = jobs.sortedByDescending { it.tag("queued:")?.toLongOrNull() ?: 0L }
            val (paused,historyRows) = ordered.filter { it.state.isFinished && it.id.toString() !in hidden }
                .partition { it.outputData.getBoolean("recoverable",false) }
            val visible = ordered.filterNot { it.state.isFinished } + paused + historyRows.take(50)
            clear.visibility = if (visible.any { it.state.isFinished }) View.VISIBLE else View.GONE
            val rows = visible.map { job ->
                val data = job.progress
                val title = data.getString("title") ?: job.outputData.getString("title")
                    ?: job.tag("title:") ?: context.getString(R.string.tg_title)
                val message = when (job.state) {
                    WorkInfo.State.RUNNING -> data.getString("message") ?: context.getString(R.string.tg_preparing)
                    WorkInfo.State.SUCCEEDED -> context.getString(R.string.tg_done)
                    WorkInfo.State.FAILED -> job.outputData.getString("message") ?: context.getString(R.string.tg_start_failed)
                    WorkInfo.State.CANCELLED -> context.getString(R.string.tg_cancelled)
                    else -> context.getString(if (job.runAttemptCount > 0) R.string.tg_retrying else R.string.tg_waiting)
                }
                Row(job.id, title, message, !job.state.isFinished,
                    if (job.state == WorkInfo.State.RUNNING) data.getInt("percent", -1) else -1, job.outputData.getBoolean("recoverable",false))
            }
            adapter.submitList(rows.ifEmpty { listOf(Row(null, context.getString(R.string.tg_empty), "", false)) })
        }
        val observer = Observer<List<WorkInfo>> { render(it) }
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == key) work.value?.let { render(it) }
        }
        clear.setOnClickListener {
            // Only hide terminal jobs. A queued or running episode will still appear after delivery.
            val finished = work.value.orEmpty().filter { it.state.isFinished }
            finished.filter { it.outputData.getBoolean("recoverable",false) }.forEach { TelegramWorker.discard(context,it.id) }
            history.edit().putStringSet(key, finished.map { it.id.toString() }.toSet()).apply()
        }
        val cleanup = object : androidx.lifecycle.DefaultLifecycleObserver {
            override fun onDestroy(owner: LifecycleOwner) {
                history.unregisterOnSharedPreferenceChangeListener(listener)
            }
        }
        owner.lifecycle.addObserver(cleanup)
        history.registerOnSharedPreferenceChangeListener(listener)
        work.observe(owner, observer)
        return {
            owner.lifecycle.removeObserver(cleanup)
            history.unregisterOnSharedPreferenceChangeListener(listener)
            clear.setOnClickListener(null)
            work.removeObserver(observer)
        }
    }

    fun show(activity: Activity) {
        if (activity.isDestroyed || activity.isFinishing) return
        val owner = activity as? LifecycleOwner ?: return
        val list = RecyclerView(activity)
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.tg_transfers).setView(list)
            .setNeutralButton(R.string.tg_clear_history, null)
            .setPositiveButton(android.R.string.ok, null).show()
        val unbind = bind(owner, list, dialog.getButton(AlertDialog.BUTTON_NEUTRAL))
        dialog.setOnDismissListener { unbind() }
    }
}
