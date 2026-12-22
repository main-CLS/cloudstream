package com.lagradost.cloudstream3.ui.settings

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.InputType
import android.widget.*
import androidx.appcompat.app.AlertDialog
import com.lagradost.cloudstream3.CloudStreamApp.Companion.openBrowser
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.syncproviders.SyncClient

internal object SyncClientSettings {
    fun show(activity: Activity) {
        val clients = SyncClient.entries
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.sync_clients_title)
            .setItems(clients.map { it.label }.toTypedArray()) { _, index ->
                configure(activity, clients[index])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun configure(activity: Activity, client: SyncClient, onReady: (() -> Unit)? = null) {
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
        }
        val hint = activity.getString(R.string.sync_client_id)
        fun addText(value: String) {
            panel.addView(TextView(activity).apply { text = value })
        }
        val host = client.callback
        if (host == null) {
            addText(activity.getString(R.string.sync_client_simkl))
        } else {
            addText(activity.getString(R.string.sync_client_help, client.label))
            if (client == SyncClient.MAL) addText(activity.getString(R.string.sync_client_mal))
            val callback = SyncClient.FORK_SCHEME + "://" + host
            addText(callback)
            panel.addView(Button(activity).apply {
                setText(R.string.sync_client_copy)
                setOnClickListener {
                    val manager = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    manager.setPrimaryClip(ClipData.newPlainText(client.label, callback))
                }
            })
        }
        panel.addView(Button(activity).apply {
            setText(R.string.sync_client_setup)
            setOnClickListener { openBrowser(client.registration) }
        })
        val entry = EditText(activity).apply {
            this.hint = hint
            inputType = if (client == SyncClient.ANI) InputType.TYPE_CLASS_NUMBER
                else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            isSingleLine = true
            setText(client.id)
        }
        panel.addView(entry)
        val dialog = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(client.label)
            .setView(ScrollView(activity).apply { addView(panel) })
            .setPositiveButton(if (onReady == null) R.string.sync_client_saved else R.string.login, null)
            .setNegativeButton(R.string.cancel, null)
            .show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val id = entry.text.toString().trim()
            if (!client.valid(id) && (onReady != null || id.isNotEmpty())) {
                entry.error = activity.getString(R.string.sync_client_invalid)
            } else {
                client.save(activity, id)
                dialog.dismiss()
                onReady?.invoke()
            }
        }
    }
}
