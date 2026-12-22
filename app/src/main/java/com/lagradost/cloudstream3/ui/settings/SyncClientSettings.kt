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
                options(activity, clients[index])
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    fun options(activity: Activity, client: SyncClient, onReady: (() -> Unit)? = null) {
        val items = mutableListOf<Pair<Int, () -> Unit>>()
        fun website(label: Int, url: String) {
            items.add(label to { openBrowser(url) })
        }
        fun transfer(label: Int, action: String) {
            items.add(label to { WatchlistTransfer.start(activity, client, action) })
        }
        website(R.string.list_browser, when (client) {
            SyncClient.ANI -> "https://anilist.co/login"
            SyncClient.MAL -> "https://myanimelist.net/login.php"
            SyncClient.SIMKL -> "https://simkl.com/"
        })
        if (client == SyncClient.SIMKL) transfer(R.string.list_export_csv, WatchlistTransfer.CSV)
        transfer(R.string.list_export_xml, WatchlistTransfer.XML)
        transfer(R.string.list_import_xml, WatchlistTransfer.IMPORT)
        website(R.string.list_get_xml, "https://myanimelist.net/panel.php?go=export")
        if (client != SyncClient.ANI) {
            website(R.string.list_link_accounts, "https://simkl.com/apps/import/mal/")
        }
        transfer(R.string.list_clear, WatchlistTransfer.CLEAR)
        items.add(R.string.list_client to { configure(activity, client, onReady) })
        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(activity.getString(R.string.list_manual, client.label))
            .setItems(items.map { activity.getString(it.first) }.toTypedArray()) { _, i ->
                items[i].second()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun configure(activity: Activity, client: SyncClient, onReady: (() -> Unit)? = null) {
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
