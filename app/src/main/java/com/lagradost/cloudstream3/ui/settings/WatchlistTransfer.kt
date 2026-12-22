package com.lagradost.cloudstream3.ui.settings

import android.app.Activity
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.CloudStreamApp.Companion.openBrowser
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.syncproviders.AccountManager
import com.lagradost.cloudstream3.syncproviders.OfflineWatchlist
import com.lagradost.cloudstream3.syncproviders.SyncClient
import com.lagradost.cloudstream3.syncproviders.WatchlistFiles
import com.lagradost.cloudstream3.utils.DataStoreHelper.currentAccount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A headless fragment keeps the Android document picker registered across recreation. */
class WatchlistTransfer : Fragment() {
    companion object {
        const val XML = "xml"
        const val CSV = "csv"
        const val IMPORT = "import"
        const val CLEAR = "clear"

        internal fun start(activity: Activity, client: SyncClient, action: String) {
            val manager = (activity as? FragmentActivity)?.supportFragmentManager ?: return
            if (manager.isStateSaved) return
            val fragment = WatchlistTransfer().apply {
                arguments = Bundle().apply {
                    putString("client", client.prefix)
                    putString("action", action)
                    putString("profile", currentAccount)
                }
            }
            manager.beginTransaction().add(fragment, "watchlistTransfer").commit()
        }
    }

    private val profile get() = requireNotNull(requireArguments().getString("profile"))
    private val action get() = requireArguments().getString("action")
    private val client get() = requireNotNull(SyncClient.forApi(requireArguments().getString("client").orEmpty()))
    private var dialog: AlertDialog? = null
    private var waiting = false
    private val openFile = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        waiting = false
        if (uri == null) finish() else preview(uri)
    }
    private val xmlFile = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/xml"), ::saveFile
    )
    private val csvFile = registerForActivityResult(
        ActivityResultContracts.CreateDocument("text/csv"), ::saveFile
    )

    private fun saveFile(uri: Uri?) {
        waiting = false
        if (uri == null) finish() else export(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        waiting = savedInstanceState?.getBoolean("waiting") == true
        if (waiting) return
        if (savedInstanceState != null) return finish()
        when (action) {
            IMPORT -> work(R.string.list_invalid) {
                waiting = true
                openFile.launch(arrayOf("*/*"))
            }
            CLEAR -> confirm(emptyList())
            else -> export(null)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("waiting", waiting)
        super.onSaveInstanceState(outState)
    }

    private fun work(error: Int, block: suspend () -> Unit) {
        lifecycleScope.launch {
            try {
                if (profile != currentAccount) return@launch fail(R.string.list_profile_changed)
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail(error)
            }
        }
    }

    private fun fail(message: Int) {
        context?.let { Toast.makeText(it, message, Toast.LENGTH_LONG).show() }
        finish()
    }

    private fun finish() {
        if (isAdded) parentFragmentManager.beginTransaction().remove(this).commitAllowingStateLoss()
    }

    override fun onDestroy() {
        dialog?.dismiss()
        super.onDestroy()
    }

    private fun preview(uri: Uri) = work(R.string.list_invalid) {
        val resolver = requireContext().contentResolver
        val rows = withContext(Dispatchers.IO) {
            requireNotNull(resolver.openInputStream(uri)).use { WatchlistFiles.read(it) }
        }
        confirm(rows)
    }

    private fun confirm(rows: List<WatchlistFiles.Entry>) {
        val message = if (rows.isEmpty()) getString(R.string.list_clear_ask)
            else getString(R.string.list_import_preview, rows.size)
        dialog = AlertDialog.Builder(requireContext(), R.style.AlertDialogCustom)
            .setMessage(message)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                work(R.string.list_save_failed) {
                    val account = profile
                    withContext(Dispatchers.IO) { OfflineWatchlist.save(account, rows) }
                    AccountManager.localListApi.requireLibraryRefresh = true
                    MainActivity.reloadLibraryEvent(true)
                    Toast.makeText(requireContext(), getString(R.string.list_imported, rows.size),
                        Toast.LENGTH_LONG).show()
                    finish()
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> finish() }
            .setOnCancelListener { finish() }
            .show()
    }

    private fun export(uri: Uri?) = work(R.string.list_save_failed) {
        val csv = action == CSV
        val account = profile
        val resolver = requireContext().contentResolver
        val (count, total) = withContext(Dispatchers.IO) {
            val bookmarks = OfflineWatchlist.bookmarks()
            val rows = WatchlistFiles.eligible(bookmarks, csv)
            if (uri != null && rows.isNotEmpty()) {
                val text = if (csv) WatchlistFiles.csv(rows) else WatchlistFiles.xml(rows)
                check(account == currentAccount)
                requireNotNull(resolver.openOutputStream(uri, "wt")).bufferedWriter().use { it.write(text) }
            }
            rows.size to bookmarks.size
        }
        if (count == 0) return@work fail(R.string.list_no_titles)
        if (uri == null) {
            waiting = true
            val picker = if (csv) csvFile else xmlFile
            picker.launch("CloudStream-" + client.label + "." + action)
        } else {
            val destination = when (client) {
                SyncClient.ANI -> "https://anilist.co/settings/import"
                SyncClient.MAL -> "https://myanimelist.net/import.php"
                SyncClient.SIMKL -> if (csv) "https://simkl.com/apps/import/csv/"
                    else "https://simkl.com/apps/import/malxml/"
            }
            dialog = AlertDialog.Builder(requireContext(), R.style.AlertDialogCustom)
                .setMessage(getString(R.string.list_saved, count, total, client.label))
                .setPositiveButton(R.string.list_open_import) { _, _ -> openBrowser(destination) }
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener { finish() }
                .show()
        }
    }
}
