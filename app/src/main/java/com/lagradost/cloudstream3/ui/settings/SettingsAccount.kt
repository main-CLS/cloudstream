package com.lagradost.cloudstream3.ui.settings

import com.lagradost.cloudstream3.telegram.TelegramTransfers
import com.lagradost.cloudstream3.telegram.TelegramSettings
import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.os.SystemClock
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.lagradost.cloudstream3.syncproviders.SyncClient
import com.lagradost.cloudstream3.syncproviders.providers.SimklSlowDown
import kotlinx.coroutines.*
import android.view.View
import android.view.View.FOCUS_DOWN
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import androidx.annotation.UiThread
import androidx.appcompat.app.AlertDialog
import androidx.core.content.edit
import androidx.core.view.isGone
import androidx.core.view.isVisible
import androidx.preference.PreferenceManager
import androidx.preference.SwitchPreference
import androidx.recyclerview.widget.RecyclerView
import com.lagradost.cloudstream3.CloudStreamApp.Companion.openBrowser
import com.lagradost.cloudstream3.CommonActivity.onDialogDismissedEvent
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.databinding.AccountManagmentBinding
import com.lagradost.cloudstream3.databinding.AccountSwitchBinding
import com.lagradost.cloudstream3.databinding.AddAccountInputBinding
import com.lagradost.cloudstream3.databinding.DeviceAuthBinding
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.aniListApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.animeSkipApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.kitsuApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.malApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.openSubtitlesApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.simklApi
import com.lagradost.cloudstream3.syncproviders.AccountManager.Companion.subDlApi
import com.lagradost.cloudstream3.syncproviders.AuthLoginResponse
import com.lagradost.cloudstream3.syncproviders.AuthRepo
import com.lagradost.cloudstream3.syncproviders.AuthUser
import com.lagradost.cloudstream3.syncproviders.PlainAuthRepo
import com.lagradost.cloudstream3.syncproviders.SubtitleRepo
import com.lagradost.cloudstream3.syncproviders.SyncRepo
import com.lagradost.cloudstream3.ui.BasePreferenceFragmentCompat
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.getPref
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.hideOn
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setPaddingBottom
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setToolBarScrollFlags
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.setUpToolbar
import com.lagradost.cloudstream3.utils.AppContextUtils.html
import com.lagradost.cloudstream3.utils.BackupUtils
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.BiometricCallback
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.authCallback
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.biometricPrompt
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.deviceHasPasswordPinLock
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.isAuthEnabled
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.promptInfo
import com.lagradost.cloudstream3.utils.BiometricAuthenticator.startBiometricAuthentication
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.ImageLoader.loadImage
import com.lagradost.cloudstream3.utils.SingleSelectionHelper.showBottomDialogText
import com.lagradost.cloudstream3.utils.UIHelper.colorFromAttribute
import com.lagradost.cloudstream3.utils.UIHelper.dismissSafe
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.hideProgress
import com.lagradost.cloudstream3.utils.UIHelper.showProgress
import com.lagradost.cloudstream3.utils.setText
import com.lagradost.cloudstream3.utils.txt
import qrcode.QRCode

class SettingsAccount : BasePreferenceFragmentCompat(), BiometricCallback {
    companion object {
        /** Used by nginx plugin too */
        @SuppressLint("StringFormatInvalid")
        fun showLoginInfo(
            activity: Activity?,
            api: AuthRepo,
            info: AuthUser?,
            index: Int,
        ) {
            if (activity == null) return
            val binding: AccountManagmentBinding =
                AccountManagmentBinding.inflate(activity.layoutInflater, null, false)
            val builder =
                AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setView(binding.root)
            val dialog = builder.show()

            binding.accountMainProfilePictureHolder.isVisible =
                !info?.profilePicture.isNullOrEmpty()
            binding.accountMainProfilePicture.loadImage(info?.profilePicture)

            binding.accountLogout.isVisible = info != null
            binding.accountLogout.setOnClickListener {
                if (info != null) {
                    ioSafe { api.logout(info) }
                }
                dialog.dismissSafe(activity)
            }

            dialog.findViewById<TextView>(R.id.account_name)?.text = if (info != null) {
                info.name ?: "%s %d".format(
                    activity.getString(R.string.account),
                    index + 1
                )
            } else {
                activity.getString(R.string.no_account)
            }

            binding.accountSite.text = api.name
            binding.accountSwitchAccount.setOnClickListener {
                dialog.dismissSafe(activity)
                showAccountSwitch(activity, api)
            }

            if (isLayout(TV or EMULATOR)) {
                binding.accountSwitchAccount.requestFocus()
            }
        }

        private fun showAccountSwitch(activity: Activity, api: AuthRepo) {
            val accounts = api.accounts
            val binding: AccountSwitchBinding =
                AccountSwitchBinding.inflate(activity.layoutInflater, null, false)

            val builder =
                AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setView(binding.root)
            val dialog = builder.show()

            binding.accountAdd.setOnClickListener {
                addAccount(activity, api)
                dialog?.dismissSafe(activity)
            }

            binding.accountNone.setOnClickListener {
                api.accountId = -1
                dialog?.dismissSafe(activity)
            }

            val adapter = AccountAdapter {
                dialog?.dismissSafe(activity)
                api.accountId = it.card.user.id
            }.apply {
                submitList(accounts.toList())
            }
            val list = dialog.findViewById<RecyclerView>(R.id.account_list)
            list?.adapter = adapter
        }


        @UiThread
        fun showPin(activity: Activity, api: AuthRepo) {
            val scope = (activity as? LifecycleOwner)?.lifecycleScope ?: return
            val binding = DeviceAuthBinding.inflate(activity.layoutInflater, null, false)
            val builder = AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                .setView(binding.root)
                .setNegativeButton(R.string.cancel, null)
            if (api.hasOAuth2) {
                builder.setPositiveButton(R.string.auth_locally) { _, _ -> api.openOAuth2PageWithToast() }
            } else {
                builder.setPositiveButton(R.string.sync_verify_device, null)
            }
            binding.deviceAuthMessage.setText(R.string.loading)
            val dialog = builder.show()
            val open = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            if (!api.hasOAuth2) open.isEnabled = false
            val job = scope.launch {
                try {
                    val pin = withContext(Dispatchers.IO) { api.pinRequest() }
                    if (pin == null) {
                        if (api.hasOAuth2) api.openOAuth2PageWithToast()
                        else showToast(R.string.sync_pin_failed)
                        return@launch
                    }
                    val deadline = SystemClock.elapsedRealtime() + pin.expiresIn * 1000L
                    val link = if (!api.hasOAuth2 && api.idPrefix == "simkl")
                        "https://simkl.com/pin?user_code=" + android.net.Uri.encode(pin.userCode)
                    else pin.verificationUrl
                    binding.devicePinCode.text = pin.userCode
                    binding.deviceAuthMessage.setText(txt(R.string.device_pin_url_message, pin.verificationUrl))
                    if (!api.hasOAuth2) {
                        open.isEnabled = true
                        open.setOnClickListener { openBrowser(link) }
                    }
                    val color = activity.colorFromAttribute(R.attr.textColor)
                    val background = activity.colorFromAttribute(R.attr.primaryBlackBackground)
                    val bitmap = withContext(Dispatchers.Default) {
                        QRCode.ofRoundedSquares().withColor(color).withBackgroundColor(background)
                            .build(link).render().nativeImage() as Bitmap
                    }
                    binding.deviceAuthQrcode.loadImage(bitmap)
                    // Never overlap polls. Respect the server's minimum interval and back off on demand.
                    var interval = pin.interval.coerceAtLeast(1) * 1000L
                    var next = SystemClock.elapsedRealtime() + interval
                    while (isActive) {
                        val now = SystemClock.elapsedRealtime()
                        if (now >= deadline) break
                        val seconds = ((deadline - now + 999) / 1000).toInt()
                        binding.deviceAuthValidationCounter.setText(txt(
                            R.string.device_pin_counter_text, seconds / 60, seconds % 60))
                        if (now >= next) {
                            try {
                                if (withContext(Dispatchers.IO) { api.login(pin) }) {
                                    showToast(txt(R.string.authenticated_user, api.name))
                                    return@launch
                                }
                            } catch (_: SimklSlowDown) {
                                interval += 5000
                            } catch (_: java.io.IOException) {
                                interval = maxOf(interval, 10000L)
                            }
                            next = SystemClock.elapsedRealtime() + interval
                        }
                        delay(1000)
                    }
                    showToast(R.string.device_pin_expired_message)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    showToast(R.string.sync_pin_failed)
                } finally {
                    dialog.dismissSafe(activity)
                }
            }
            dialog.setOnDismissListener { job.cancel() }
        }

        fun showAppLogin(activity: Activity, api: AuthRepo) {
            val binding: AddAccountInputBinding =
                AddAccountInputBinding.inflate(activity.layoutInflater, null, false)
            val builder =
                AlertDialog.Builder(activity, R.style.AlertDialogCustom)
                    .setView(binding.root)
            val dialog = builder.show()
            val req =
                api.inAppLoginRequirement ?: throw ErrorLoadingException("Missing LoginRequirement")
            val visibilityMap = listOf(
                binding.loginEmailInput to req.email,
                binding.loginPasswordInput to req.password,
                binding.loginServerInput to req.server,
                binding.loginUsernameInput to req.username
            )

            if (isLayout(TV or EMULATOR)) {
                visibilityMap.forEach { (input, isVisible) ->
                    input.isVisible = isVisible

                    // Band-aid for weird FireTV behavior causing crashes because keyboard covers the screen
                    input.setOnEditorActionListener { textView, actionId, _ ->
                        if (actionId == EditorInfo.IME_ACTION_NEXT) {
                            val view = textView.focusSearch(FOCUS_DOWN)
                            return@setOnEditorActionListener view?.requestFocus(
                                FOCUS_DOWN
                            ) == true
                        }
                        return@setOnEditorActionListener true
                    }
                }
            } else {
                visibilityMap.forEach { (input, isVisible) ->
                    input.isVisible = isVisible
                }
            }

            binding.createAccount.isGone = api.createAccountUrl.isNullOrBlank()
            binding.createAccount.setOnClickListener {
                openBrowser(
                    api.createAccountUrl ?: return@setOnClickListener,
                    activity,
                )
                dialog.dismissSafe()
            }

            val displayedItems = listOf(
                binding.loginUsernameInput,
                binding.loginEmailInput,
                binding.loginServerInput,
                binding.loginPasswordInput
            ).filter { it.isVisible }

            displayedItems.foldRight(displayedItems.firstOrNull()) { item, previous ->
                item.id.let { previous?.nextFocusDownId = it }
                previous?.id?.let { item.nextFocusUpId = it }
                item
            }

            displayedItems.firstOrNull()?.let {
                binding.createAccount.nextFocusDownId = it.id
                it.nextFocusUpId = binding.createAccount.id
            }
            binding.applyBtt.id.let {
                displayedItems.lastOrNull()?.nextFocusDownId = it
            }

            binding.text1.text = api.name

            binding.applyBtt.setOnClickListener {
                val loginData = AuthLoginResponse(
                    username = if (req.username) binding.loginUsernameInput.text?.toString() else null,
                    password = if (req.password) binding.loginPasswordInput.text?.toString() else null,
                    email = if (req.email) binding.loginEmailInput.text?.toString() else null,
                    server = if (req.server) binding.loginServerInput.text?.toString() else null,
                )
                binding.applyBtt.showProgress()
                ioSafe {
                    try {
                        if (api.login(loginData)) {
                            showToast(
                                txt(
                                    R.string.authenticated_user,
                                    api.name
                                )
                            )
                            dialog.dismissSafe(activity)
                        } else {
                            showToast(
                                txt(
                                    R.string.authenticated_user_fail,
                                    api.name
                                )
                            )
                        }
                    } catch (t: Throwable) {
                        if (t is ErrorLoadingException && t.message != null) {
                            showToast(t.message)
                            return@ioSafe
                        }
                        showToast(
                            txt(
                                R.string.authenticated_user_fail,
                                api.name
                            )
                        )
                    } finally {
                        binding.applyBtt.hideProgress()
                    }
                }
            }
            binding.cancelBtt.setOnClickListener {
                dialog.dismissSafe(activity)
            }
        }

        @UiThread
        fun addAccount(activity: Activity, api: AuthRepo) {
            try {
                val client = SyncClient.forApi(api.idPrefix)
                if (client != null && client.id.isEmpty()) {
                    SyncClientSettings.configure(activity, client) { addAccount(activity, api) }
                    return
                }
                if (api.hasPin && (!api.hasOAuth2 || !isLayout(PHONE))) {
                    showPin(activity, api)
                } else if (api.hasOAuth2) {
                    api.openOAuth2PageWithToast()
                } else if (api.hasInApp) {
                    showAppLogin(activity, api)
                } else {
                    throw NotImplementedError("The api ${api.name} has no login")
                }
            } catch (t: Throwable) {
                showToast(txt(R.string.authenticated_user_fail, api.name))
                logError(t)
            }
        }
    }

    private fun updateAuthPreference(enabled: Boolean) {
        val biometricKey = getString(R.string.biometric_key)

        PreferenceManager.getDefaultSharedPreferences(context ?: return).edit {
            putBoolean(biometricKey, enabled)
        }
        findPreference<SwitchPreference>(biometricKey)?.isChecked = enabled
    }

    override fun onAuthenticationError() {
        updateAuthPreference(!isAuthEnabled(context ?: return))
    }

    override fun onAuthenticationSuccess() {
        if (isAuthEnabled(context ?: return)) {
            updateAuthPreference(true)
            BackupUtils.backup(activity)
            activity?.showBottomDialogText(
                getString(R.string.biometric_setting),
                getString(R.string.biometric_warning).html()
            ) { onDialogDismissedEvent }
        } else {
            updateAuthPreference(false)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setUpToolbar(R.string.category_account)
        setPaddingBottom()
        setToolBarScrollFlags()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        hideKeyboard()
        setPreferencesFromResource(R.xml.settings_account, rootKey)

        getPref(R.string.sync_clients_key)?.apply {
            isVisible = SyncClient.needsSetup
        }?.setOnPreferenceClickListener {
            activity?.let { SyncClientSettings.show(it) }
            true
        }

        getPref(R.string.tg_transfers_key)?.setOnPreferenceClickListener {
            activity?.let { TelegramTransfers.show(it) }
            true
        }
        getPref(R.string.tg_key)?.setOnPreferenceClickListener {
            activity?.let { TelegramSettings.open(it) }
            true
        }

        //Hides the security  category on TV as it's only Biometric for now
        getPref(R.string.pref_category_security_key)?.hideOn(TV or EMULATOR)

        getPref(R.string.biometric_key)?.hideOn(TV or EMULATOR)?.setOnPreferenceClickListener {
            val ctx = context ?: return@setOnPreferenceClickListener false

            if (deviceHasPasswordPinLock(ctx)) {
                startBiometricAuthentication(
                    activity ?: return@setOnPreferenceClickListener false,
                    R.string.biometric_authentication_title,
                    false
                )
                promptInfo?.let {
                    authCallback = this
                    biometricPrompt?.authenticate(it)
                }
            }

            false
        }

        val syncApis =
            listOf(
                R.string.mal_key to SyncRepo(malApi),
                R.string.kitsu_key to SyncRepo(kitsuApi),
                R.string.anilist_key to SyncRepo(aniListApi),
                R.string.simkl_key to SyncRepo(simklApi),
                R.string.opensubtitles_key to SubtitleRepo(openSubtitlesApi),
                R.string.subdl_key to SubtitleRepo(subDlApi),
                R.string.animeskip_key to PlainAuthRepo(animeSkipApi),
            )

        for ((key, api) in syncApis) {
            getPref(key)?.apply {
                title = api.name
                setOnPreferenceClickListener {
                    val activity = activity ?: return@setOnPreferenceClickListener false
                    val info = api.authUser()
                    val index = api.accounts.indexOfFirst { account -> account.user.id == info?.id }
                    if (api.accounts.isNotEmpty()) {
                        showLoginInfo(activity, api, info, index)
                    } else {
                        addAccount(activity, api)
                    }
                    return@setOnPreferenceClickListener true
                }
            }
        }
    }
}
