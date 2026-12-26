package com.lagradost.cloudstream3.telegram

import android.app.Activity
import android.content.Context
import android.text.InputType
import android.view.WindowManager
import android.widget.*
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.R
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

internal object TelegramSettings {
    private const val FORMAT = "format"
    private const val ALIAS = "caption_source_alias"
    private const val SHOW_SOURCE = "caption_show_source"

    fun caption(context: Context, title: String, provider: String?): String {
        val options = prefs(context)
        return TelegramCaption.format(title, provider, options.getString(ALIAS, null).orEmpty(),
            options.getBoolean(SHOW_SOURCE, true))
    }
    private fun prefs(context: Context) = context.getSharedPreferences("telegram_display", Context.MODE_PRIVATE)

    fun chooseMode(activity: Activity, ask: Boolean = false, send: (Boolean) -> Unit) {
        when (if (ask) 0 else prefs(activity).getInt(FORMAT, 2)) {
            1 -> send(false)
            2 -> send(true)
            else -> AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                .setTitle(R.string.tg_send_as)
                .setItems(R.array.tg_modes) { _, which -> send(which == 1) }
                .setNegativeButton(R.string.cancel, null).show()
        }
    }

    /** Calling from an upload action without a session opens the same setup as Settings. */
    fun open(activity: Activity, ifReady: (() -> Unit)? = null) {
        val lifecycle = (activity as? LifecycleOwner)?.lifecycleScope ?: return
        lifecycle.launch {
            try {
                val ready = withTimeout(20000) { TelegramSession.loggedIn(activity) } != null
                if (activity.isFinishing || activity.isDestroyed) return@launch
                if (ready && ifReady != null) ifReady() else showStep(activity)
            } catch (e: Exception) {
                ensureActive()
                Toast.makeText(activity, R.string.tg_connection_error, Toast.LENGTH_LONG).show()
            } catch (_: LinkageError) {
                Toast.makeText(activity, R.string.tg_unavailable, Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun showStep(activity: Activity) {
        val state = TelegramSession.state.value
        val builder = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle(R.string.tg_title)
            .setNegativeButton(R.string.cancel, null)
        val panel = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val spacing = (20 * resources.displayMetrics.density).toInt()
            setPadding(spacing, spacing / 2, spacing, 0)
        }
        fun field(label: Int, type: Int) = EditText(activity).apply {
            hint = activity.getString(label)
            inputType = type
            isSingleLine = true
            isSaveEnabled = false
            panel.addView(this)
        }
        panel.addView(Button(activity).apply {
            setText(R.string.media_title)
            setOnClickListener { MediaSettings.show(activity) }
        })
        val secret = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        val number = InputType.TYPE_CLASS_NUMBER
        val submit: suspend () -> Unit
        var action = R.string.tg_continue
        when (state) {
            null, is AuthorizationStateWaitTdlibParameters -> {
                builder.setMessage(R.string.tg_api_help)
                val api = field(R.string.tg_id, number)
                val hash = field(R.string.tg_hash, secret)
                submit = {
                    TelegramSession.connect(activity, api.text.toString().trim().toInt(),
                        hash.text.toString().trim())
                }
            }
            is AuthorizationStateReady -> {
                builder.setMessage(R.string.tg_connected)
                panel.addView(Button(activity).apply {
                    setText(R.string.tg_transfers)
                    setOnClickListener { TelegramTransfers.show(activity) }
                })
                val group = RadioGroup(activity)
                val options = listOf(activity.getString(R.string.tg_ask)) +
                    activity.resources.getStringArray(R.array.tg_modes)
                val format = prefs(activity).getInt(FORMAT, 2)
                options.forEachIndexed { index, title ->
                    group.addView(RadioButton(activity).apply {
                        id = android.view.View.generateViewId()
                        text = title
                        isChecked = format == index
                    })
                }
                panel.addView(group)
                val showSource = CheckBox(activity).apply {
                    setText(R.string.tg_show_source)
                    isChecked = prefs(activity).getBoolean(SHOW_SOURCE, true)
                }
                panel.addView(showSource)
                val alias = field(R.string.tg_source_alias, InputType.TYPE_CLASS_TEXT).apply {
                    filters = arrayOf(android.text.InputFilter.LengthFilter(100))
                    setText(prefs(activity).getString(ALIAS, null))
                    isEnabled = showSource.isChecked
                }
                showSource.setOnCheckedChangeListener { _, checked -> alias.isEnabled = checked }
                panel.addView(TextView(activity).apply { setText(R.string.tg_caption_help) })
                builder.setPositiveButton(android.R.string.ok) { _, _ ->
                    val index = group.indexOfChild(group.findViewById(group.checkedRadioButtonId))
                    prefs(activity).edit().putInt(FORMAT, index.coerceAtLeast(0))
                        .putBoolean(SHOW_SOURCE, showSource.isChecked)
                        .putString(ALIAS, alias.text.toString().trim()).apply()
                }
                builder.setNeutralButton(R.string.tg_logout) { _, _ ->
                    AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                        .setMessage(R.string.tg_logout_question)
                        .setNegativeButton(R.string.cancel, null)
                        .setPositiveButton(R.string.tg_logout) { _, _ ->
                            (activity as LifecycleOwner).lifecycleScope.launch {
                                try {
                                    withTimeout(20000) { TelegramSession.logout(activity) }
                                } catch (e: Exception) {
                                    ensureActive()
                                    Toast.makeText(activity, R.string.tg_connection_error, Toast.LENGTH_LONG).show()
                                }
                            }
                        }.show()
                }
                builder.setView(ScrollView(activity).apply { addView(panel) }).show()
                return
            }
            else -> {
                builder.setNeutralButton(R.string.tg_restart) { _, _ ->
                    (activity as LifecycleOwner).lifecycleScope.launch {
                        try {
                            withTimeout(20000) { TelegramSession.resetLogin(activity) }
                            open(activity)
                        } catch (e: Exception) {
                            ensureActive()
                            Toast.makeText(activity, R.string.tg_connection_error, Toast.LENGTH_LONG).show()
                        }
                    }
                }
                val (hint, type) = when (state) {
                    is AuthorizationStateWaitPhoneNumber -> R.string.tg_phone to InputType.TYPE_CLASS_PHONE
                    is AuthorizationStateWaitCode -> R.string.tg_code to (number or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
                    is AuthorizationStateWaitPassword -> R.string.tg_2fa to secret
                    is AuthorizationStateWaitEmailAddress -> R.string.tg_email to (InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS)
                    is AuthorizationStateWaitEmailCode -> R.string.tg_email_code to secret
                    else -> {
                        builder.setMessage(R.string.tg_unsupported).show()
                        return
                    }
                }
                val entry = field(hint, type)
                if (state is AuthorizationStateWaitPhoneNumber) {
                    builder.setMessage(R.string.tg_phone_help)
                    action = R.string.tg_send_code
                }
                submit = {
                    val text = entry.text.toString()
                    require(text.isNotBlank())
                    val td = checkNotNull(TelegramSession.connect(activity))
                    when (state) {
                        is AuthorizationStateWaitPhoneNumber -> td.setAuthenticationPhoneNumber(text.trim())
                        is AuthorizationStateWaitCode -> td.checkAuthenticationCode(text.trim())
                        is AuthorizationStateWaitPassword -> td.checkAuthenticationPassword(text)
                        is AuthorizationStateWaitEmailAddress -> td.setAuthenticationEmailAddress(text.trim())
                        else -> td.checkAuthenticationEmailCode(EmailAddressAuthenticationCode(text.trim()))
                    }.checked()
                    TelegramSession.state.first { it != state }
                }
            }
        }
        val status = TextView(activity)
        panel.addView(status)
        val dialog = builder.setView(ScrollView(activity).apply { addView(panel) })
            .setPositiveButton(action, null).create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        var job: Job? = null
        dialog.setOnDismissListener { job?.cancel() }
        button.setOnClickListener {
            button.isEnabled = false
            status.setText(R.string.loading)
            job = (activity as LifecycleOwner).lifecycleScope.launch {
                try {
                    withTimeout(45000) { submit() }
                    if (dialog.isShowing) {
                        dialog.dismiss()
                        showStep(activity)
                    }
                } catch (e: Exception) {
                    ensureActive()
                    status.text = when (e) {
                        is TelegramError -> activity.getString(R.string.tg_auth_error,
                            e.reason.takeIf { it.matches(Regex("[A-Z0-9_]{1,80}")) } ?: e.code.toString())
                        is IllegalArgumentException -> activity.getString(R.string.tg_invalid)
                        else -> activity.getString(R.string.tg_connection_error)
                    }
                    button.isEnabled = true
                } catch (_: LinkageError) {
                    status.setText(R.string.tg_unavailable)
                }
            }
        }
    }
}
