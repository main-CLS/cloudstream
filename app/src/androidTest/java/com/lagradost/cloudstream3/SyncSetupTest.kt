package com.lagradost.cloudstream3

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.action.ViewActions.click
import com.lagradost.cloudstream3.ui.WatchType
import com.lagradost.cloudstream3.utils.DataStoreHelper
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
    @Test fun exportedWatchProgressDoesNotRegressOnReplay() {
        val id = -71325049
        val account = DataStoreHelper.currentAccount
        val progressKey = "$account/watchlistProgress/$id"
        assertNull(DataStoreHelper.getBookmarkedData(id))
        assertEquals(WatchType.NONE, DataStoreHelper.getResultWatchState(id))
        assertNull(CloudStreamApp.getKey<List<Int>>(progressKey))
        try {
            DataStoreHelper.setBookmarkedData(id, DataStoreHelper.BookmarkedData(
                1L, id, 1L, "Watchlist test", "https://example.invalid", "example", TvType.Anime,
                null, 2026, mapOf("mal" to "423456")
            ))
            DataStoreHelper.setResultWatchState(id, WatchType.WATCHING.internalId)
            OfflineWatchlist.record(id, 17, 2, 5)
            OfflineWatchlist.record(id, 2, 1, 2)
            val row = OfflineWatchlist.bookmarks().single { it.mal == 423456 }
            assertEquals(17, row.episodes)
            assertEquals(2, row.season)
            assertEquals(5, row.episode)
            assertTrue(WatchlistFiles.csv(listOf(row)).trim().endsWith(",watching,S02E05"))
        } finally {
            CloudStreamApp.removeKey(progressKey)
            DataStoreHelper.deleteBookmarkedData(id)
        }
    }

    @Test fun importedLibraryIsIndependentOfBookmarks() {
        val account = DataStoreHelper.currentAccount
        val before = OfflineWatchlist.imported(account)
        val ids = DataStoreHelper.getAllWatchStateIds()
        try {
            val sample = WatchlistFiles.Entry("Sora & Yuki", WatchType.WATCHING, 45, 7)
            val rows = WatchlistFiles.read(WatchlistFiles.xml(listOf(sample)).byteInputStream())
            assertEquals(listOf(sample), rows)
            OfflineWatchlist.save(account, rows)
            val imported = OfflineWatchlist.library().single().items.single()
            assertEquals("Sora & Yuki", imported.name)
            assertEquals(7, imported.episodesCompleted)
            assertEquals(ids, DataStoreHelper.getAllWatchStateIds())
            OfflineWatchlist.save(account, emptyList())
            assertTrue(OfflineWatchlist.library().isEmpty())
        } finally {
            OfflineWatchlist.save(account, before)
        }
    }

    @Test fun unconfiguredProvidersOfferFileTransferAndOptionalRegistration() {
        val apis = listOf(AniListApi(), MALApi(), SimklApi())
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            apis.forEach { api ->
                val client = SyncClient.forApi(api.idPrefix)!!
                if (client.id.isNotEmpty()) return@forEach
                assertNull(api.loginRequest())
                scenario.onActivity { SettingsAccount.addAccount(it, SyncRepo(api)) }
                onView(withText(R.string.list_browser)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.list_export_xml)).inRoot(isDialog()).check(matches(isDisplayed()))
                onView(withText(R.string.list_import_xml)).inRoot(isDialog()).check(matches(isDisplayed()))
                if (client == SyncClient.SIMKL) {
                    onView(withText(R.string.list_export_csv)).inRoot(isDialog()).check(matches(isDisplayed()))
                }
                androidx.test.espresso.Espresso.onData(org.hamcrest.Matchers.equalTo(
                    ApplicationProvider.getApplicationContext<Context>().getString(R.string.list_client)
                )).inRoot(isDialog()).perform(click())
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
