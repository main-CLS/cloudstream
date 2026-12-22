package com.lagradost.cloudstream3.syncproviders.providers

import com.lagradost.cloudstream3.syncproviders.AuthAPI
import com.lagradost.cloudstream3.syncproviders.AuthLoginPage
import com.lagradost.cloudstream3.syncproviders.SyncClient
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.ByteString.Companion.encodeUtf8
import java.net.URI

/** Simkl AUTH V2 public mobile client. The verifier stays in AuthRepo's pending login. */
internal object SimklBrowser {
    private const val issuer = "https://simkl.com"
    const val redirect = SyncClient.FORK_SCHEME + "://simkl"

    fun request(client: String): AuthLoginPage {
        val verifier = AuthAPI.generateCodeVerifier()
        val state = AuthAPI.generateCodeVerifier().take(32)
        val challenge = verifier.encodeUtf8().sha256().base64Url().trimEnd('=')
        val url = "$issuer/oauth2/authorize".toHttpUrl().newBuilder()
            .addQueryParameter("client_id", client)
            .addQueryParameter("redirect_uri", redirect)
            .addQueryParameter("response_type", "code")
            .addQueryParameter("scope", "media:read media:write")
            .addQueryParameter("state", state)
            .addQueryParameter("code_challenge", challenge)
            .addQueryParameter("code_challenge_method", "S256")
            .build()
        return AuthLoginPage(url.toString(), "$state.$verifier")
    }

    fun grant(callback: String, pending: String?): Map<String, String>? {
        if (pending.isNullOrBlank() || !SyncClient.matches(callback, "simkl")) return null
        val uri = URI(callback)
        if (uri.scheme != SyncClient.FORK_SCHEME || uri.rawFragment != null) return null
        val (state, verifier) = pending.split('.', limit = 2).takeIf { it.size == 2 } ?: return null
        if (state.isEmpty() || verifier.length !in 43..128) return null
        val params = AuthAPI.splitRedirectUrl(callback)
        if (params["state"] != state || params["iss"] != issuer || "error" in params) return null
        val code = params["code"]?.takeIf { it.isNotBlank() } ?: return null
        return mapOf(
            "grant_type" to "authorization_code",
            "redirect_uri" to redirect,
            "code" to code,
            "code_verifier" to verifier
        )
    }
}
