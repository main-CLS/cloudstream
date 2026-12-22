package com.lagradost.cloudstream3

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.*
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.lagradost.cloudstream3.syncproviders.*
import com.lagradost.cloudstream3.syncproviders.providers.*
import com.lagradost.cloudstream3.ui.settings.SettingsAccount
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SyncSetupTest {
    @Test fun unconfiguredProvidersShowRegistration() {
        val apis = listOf(AniListApi(), MALApi(), SimklApi())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            apis.forEach { api ->
                val client = SyncClient.forApi(api.idPrefix)!!
                if (client.id.isNotEmpty()) return@forEach
                assertNull(api.loginRequest())
                scenario.onActivity { SettingsAccount.addAccount(it, SyncRepo(api)) }
                onView(withHint(R.string.sync_client_id)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.sync_client_setup)).inRoot(isDialog()).check(matches(isDisplayed()))
                pressBack()
            }
        }
    }

    @Test fun configuredLoginAndRenewalWithLocalResponses() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val ids = SyncClient.entries.associateWith { it.id }
        val old = app.baseClient
        val calls = mutableListOf<String>()
        try {
            SyncClient.ANI.save(ctx, "12345")
            SyncClient.MAL.save(ctx, "b".repeat(32))
            SyncClient.SIMKL.save(ctx, "test-device-client")
            app.baseClient = old.newBuilder().addInterceptor { chain ->
                val req = chain.request()
                val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
                val data = when (req.url.encodedPath) {
                    "/v1/oauth2/token" -> {
                        calls.add(body)
                        """{"access_token":"mock","refresh_token":"mal-renew","expires_in":3600,"token_type":"Bearer"}"""
                    }
                    "/oauth2/device" -> {
                        calls.add(body)
                        """{"user_code":"ABCD-EFGH","device_code":"device-sample","verification_uri":"https://simkl.com/pin","expires_in":900,"interval":5}"""
                    }
                    "/oauth2/token" -> {
                        calls.add(body)
                        """{"access_token":"mock","refresh_token":"simkl-renew","expires_in":3600,"token_type":"Bearer"}"""
                    }
                    else -> throw java.io.IOException("Unexpected network request")
                }
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(data.toResponseBody("application/json".toMediaType())).build()
            }.build()
            runBlocking {
                val ani = AniListApi()
                val auth = ani.loginRequest()!!
                assertTrue(auth.url.contains("client_id=12345"))
                val fragment = "access_token=mock&expires_in=3600&state=" + auth.payload
                assertEquals("mock", ani.login("maincls://anilistlogin#" + fragment, auth.payload)?.accessToken)
                val mal = MALApi()
                val page = mal.loginRequest()!!
                val state = android.net.Uri.parse(page.url).getQueryParameter("state")
                assertNull(mal.login("maincls://mallogin?code=abc&state=mismatch", page.payload))
                val mt = mal.login("maincls://mallogin?code=abc&state=" + state, page.payload)!!
                assertEquals("mock", mal.refreshToken(mt)?.accessToken)
                val simkl = SimklApi()
                val device = simkl.pinRequest()!!
                val st = simkl.login(device)!!
                assertEquals("mock", simkl.refreshToken(st)?.accessToken)
                assertEquals(5, calls.size)
                assertTrue(calls[0].contains("code_verifier="))
                assertTrue(calls[1].contains("refresh_token=mal-renew"))
                assertTrue(calls[2].contains("test-device-client") && calls[2].contains("write"))
                assertTrue(calls[3].contains("device_code=device-sample"))
                assertTrue(calls[4].contains("refresh_token=simkl-renew"))
                assertTrue(calls.none { it.contains("client_secret") })
            }
        } finally {
            app.baseClient = old
            ids.forEach { (client, id) -> client.save(ctx, id) }
        }
    }
}
