package com.lagradost.cloudstream3.syncproviders

import android.content.Context
import com.lagradost.cloudstream3.BuildConfig
import com.lagradost.cloudstream3.CloudStreamApp
import java.net.URI

/** Public client identifiers only. Keep credentials, login tokens and PKCE verifiers out of here. */
internal enum class SyncClient(
    val prefix: String,
    val label: String,
    val registration: String,
    val callback: String?,
    private val bundled: String
) {
    ANI("anilist", "AniList", "https://anilist.co/settings/developer",
        "anilistlogin", BuildConfig.ANILIST_KEY),
    MAL("mal", "MyAnimeList", "https://myanimelist.net/apiconfig",
        "mallogin", BuildConfig.MAL_KEY),
    SIMKL("simkl", "Simkl", "https://simkl.com/settings/developer/",
        null, BuildConfig.SIMKL_CLIENT_ID);

    private fun prefs(context: Context) =
        context.getSharedPreferences("sync_public_clients", Context.MODE_PRIVATE)

    fun valid(value: String): Boolean = !value.equals("null", true) && when (this) {
        ANI -> value.matches(Regex("[1-9][0-9]{0,15}"))
        MAL -> value.matches(Regex("[a-zA-Z0-9]{32}"))
        SIMKL -> value.matches(Regex("[A-Za-z0-9_-]{8,128}"))
    }

    fun resolve(override: String?): String = override?.trim()?.takeIf(::valid)
        ?: bundled.trim().takeIf(::valid).orEmpty()

    val id: String get() = resolve(CloudStreamApp.context?.let { prefs(it).getString(prefix, null) })

    fun save(context: Context, value: String) {
        require(value.isEmpty() || valid(value))
        prefs(context).edit().putString(prefix, value.ifEmpty { null }).apply()
    }

    // Manual overrides from earlier releases may be PIN-only Simkl registrations.
    val usesBundledClient: Boolean get() = valid(bundled.trim()) && id == bundled.trim()

    // Preserve the existing V1 browser/TV flow for builds that supply the original credentials.
    val legacySimkl: Boolean get() = this == SIMKL && usesBundledClient &&
        BuildConfig.SIMKL_CLIENT_SECRET.isNotBlank() &&
        !BuildConfig.SIMKL_CLIENT_SECRET.equals("null", true)

    companion object {
        val needsSetup: Boolean get() = entries.any { !it.usesBundledClient }

        const val SCHEME = "cloudstreamapp"
        const val FORK_SCHEME = "maincls"
        fun forApi(prefix: String) = entries.firstOrNull { it.prefix == prefix }

        fun matches(url: String, host: String): Boolean = runCatching {
            val uri = URI(url)
            (uri.scheme == SCHEME || uri.scheme == FORK_SCHEME) &&
                uri.rawAuthority == host && (uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
        }.getOrDefault(false)
    }
}
