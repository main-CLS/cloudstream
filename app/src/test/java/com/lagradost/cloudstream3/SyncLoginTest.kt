package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.syncproviders.*
import com.lagradost.cloudstream3.ui.SyncWatchType
import com.lagradost.cloudstream3.ui.result.advancePlayback
import com.lagradost.cloudstream3.syncproviders.providers.*
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi.Companion.DeviceToken
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SyncLoginTest {
    @Test fun clientIdsRejectPlaceholdersAndUrlParameters() {
        for (client in SyncClient.entries) {
            for (invalid in listOf("", "null", "NULL", "id&redirect_uri=other", "bad id")) {
                assertFalse(client.valid(invalid))
            }
        }
        assertTrue(SyncClient.ANI.valid("1234"))
        assertEquals("a".repeat(32), SyncClient.MAL.resolve("  " + "a".repeat(32)))
        assertTrue(SyncClient.SIMKL.valid("test_client_id_1234"))
    }

    @Test fun callbacksMatchOnlyTheIntendedProvider() {
        assertTrue(MALApi().isValidRedirectUrl("maincls://mallogin?code=example"))
        assertTrue(MALApi().isValidRedirectUrl("cloudstreamapp://mallogin/?code=example"))
        assertFalse(MALApi().isValidRedirectUrl("maincls://mallogin.example/"))
        assertFalse(MALApi().isValidRedirectUrl("https://example.org/mallogin?next=cloudstreamapp"))
        assertFalse(MALApi().isValidRedirectUrl("maincls://anilistlogin/"))
        assertEquals("a+b=c", AuthAPI.splitRedirectUrl("maincls://mallogin?code=a%2Bb%3Dc")["code"])
    }

    @Test fun aniListAcceptsBothFragmentFormsWithMatchingStateOnly() = runBlocking {
        val api = AniListApi()
        for (root in listOf("maincls://anilistlogin", "cloudstreamapp://anilistlogin/")) {
            val callback = root + "#access_token=test-123&expires_in=3600&state=nonce"
            assertNull(api.login(callback, null))
            assertNull(api.login(callback, "wrong"))
            assertNull(api.login(callback.replace("3600", "-5"), "nonce"))
            assertEquals("test-123", api.login(callback, "nonce")?.accessToken)
        }
    }

    @Test fun simklPhoneRequestsBothScopesAndVerifiesTheCallback() {
        val page = SimklBrowser.request("example-mobile")
        val auth = page.url.toHttpUrl()
        assertEquals("simkl.com", auth.host)
        assertEquals("/oauth2/authorize", auth.encodedPath)
        assertEquals("maincls://simkl", auth.queryParameter("redirect_uri"))
        assertEquals("media:read media:write", auth.queryParameter("scope"))
        assertEquals("S256", auth.queryParameter("code_challenge_method"))
        val state = requireNotNull(auth.queryParameter("state"))
        val callback = "maincls://simkl?state=$state&code=approved&iss=https%3A%2F%2Fsimkl.com"
        val data = requireNotNull(SimklBrowser.grant(callback, page.payload))
        assertEquals("authorization_code", data["grant_type"])
        assertEquals("approved", data["code"])
        assertEquals("maincls://simkl", data["redirect_uri"])
        val verifier = requireNotNull(data["code_verifier"])
        assertFalse(page.url.contains(verifier))
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray())
        assertEquals(java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(digest),
            auth.queryParameter("code_challenge"))
        assertNull(SimklBrowser.grant(callback, null))
        assertNull(SimklBrowser.grant(callback, SimklBrowser.request("example-mobile").payload))
        for (url in listOf(
            callback.replace("simkl.com", "simkl.com.example"),
            callback.replace("simkl?", "mallogin?"),
            callback.replace("maincls:", "cloudstreamapp:"),
            callback.substringBefore("&iss="),
            callback + "&error=access_denied", callback + "#fragment"
        )) assertNull(SimklBrowser.grant(url, page.payload))
    }

    @Test fun bundledMobileClientsOpenProviderLoginPages() {
        val clients = listOf(AniListApi(), MALApi(), SimklApi())
        val expected = listOf("anilist.co", "myanimelist.net", "simkl.com")
        clients.forEachIndexed { index, api ->
            val client = requireNotNull(SyncClient.forApi(api.idPrefix))
            if (client.usesBundledClient) {
                val url = requireNotNull(api.loginRequest()).url.toHttpUrl()
                assertTrue(api.hasOAuth2 && url.isHttps)
                assertEquals(expected[index], url.host)
                assertEquals(client.id, url.queryParameter("client_id"))
            } else {
                assertNull(api.loginRequest())
            }
        }
        assertEquals(SyncClient.entries.any { !it.usesBundledClient }, SyncClient.needsSetup)
    }

    @Test fun simklDeviceApprovalRejectsErrorsAndSavesExpiry() {
        assertNull(DeviceToken(error = "authorization_pending").asAuth(10))
        assertThrows(SimklSlowDown::class.java) { DeviceToken(error = "slow_down").asAuth(10) }
        assertThrows(IllegalStateException::class.java) { DeviceToken(error = "access_denied").asAuth(10) }
        val token = DeviceToken("test", "refresh", 60).asAuth(10)!!
        assertEquals(70L, token.accessTokenLifetime)
        assertEquals("refresh", token.refreshToken)
    }

    // Intercept at OkHttp: exercise production URL construction, parsing and sync without
    // a network call, a real account or any changes to a user's watch history.
    private fun withServer(handler: (Request) -> String, test: suspend () -> Unit) {
        val previous = app.baseClient
        app.baseClient = previous.newBuilder().addInterceptor { chain ->
            val req = chain.request()
            val json = try { handler(req) } catch (e: Throwable) { throw java.io.IOException(e) }
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(json.toResponseBody("application/json".toMediaType())).build()
        }.build()
        try { runBlocking { test() } } finally { app.baseClient = previous }
    }

    private val token = AuthToken(accessToken = "test")
    private suspend fun readAccount(api: SyncAPI) {
        val user = checkNotNull(api.user(token))
        assertEquals(42, user.id)
        assertNotNull(api.library(AuthData(user, token)))
    }

    @Test fun autoSyncSkipsReplaysAndNeverDeletesAnEntry() {
        val item = SyncAPI.SyncStatus(SyncWatchType.WATCHING, null, 4, maxEpisodes = 12)
        assertNull(item.advancePlayback(3))
        assertNull(item.advancePlayback(4))
        assertNull(item.advancePlayback(13))
        assertEquals(4, item.watchedEpisodes)
        assertEquals(5, item.advancePlayback(5)?.watchedEpisodes)
        assertNull(item.copy(status = SyncWatchType.NONE).advancePlayback(6))
        assertNull(item.copy(watchedEpisodes = null).advancePlayback(6))
    }

    @Test fun savesEpisodeProgressWithAuthenticatedProviderRequests() {
        val auth = AuthData(AuthUser("Tester", 42), token)
        val calls = mutableListOf<String>()
        withServer({ req ->
            assertEquals("Bearer test", req.header("Authorization"))
            val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            val path = req.url.encodedPath
            calls.add(path)
            when (req.url.host) {
                "graphql.anilist.co" -> {
                    assertTrue("SaveMediaListEntry" in body && "progress: Int = 5" in body)
                    assertFalse("DeleteMediaListEntry" in body)
                    """{"data":{"SaveMediaListEntry":{"id":10,"status":"CURRENT","progress":5}}}"""
                }
                "api.myanimelist.net" -> {
                    assertEquals("PUT", req.method)
                    assertTrue("num_watched_episodes=5" in body)
                    """{"status":"watching","score":0,"num_episodes_watched":5,"is_rewatching":false,"updated_at":"2026-01-01T00:00:00Z"}"""
                }
                "api.simkl.com" -> when (path) {
                    "/tv/episodes/91" -> """[{"title":"Start","description":null,"season":1,"episode":1,"img":null}]"""
                    "/sync/add-to-list" -> {
                        assertTrue("watching" in body)
                        "{}"
                    }
                    "/sync/history" -> {
                        assertTrue("episodes" in body)
                        "{}"
                    }
                    else -> error("Unexpected request $path")
                }
                else -> error("Unexpected service")
            }
        }) {
            val item = SyncAPI.SyncStatus(SyncWatchType.WATCHING, null, 4)
            val updated = requireNotNull(item.advancePlayback(5))
            assertTrue(AniListApi().updateStatus(auth, "10", updated))
            assertTrue(MALApi().updateStatus(auth, "10", updated))
            val simkl = SimklApi.SimklSyncStatus(
                SyncWatchType.NONE, null, null, 0, SimklApi.SimklEpisodeConstructor(91, "tv", 8, false),
                maxEpisodes = 8, oldEpisodes = 0, oldStatus = null
            )
            val first = requireNotNull(simkl.advancePlayback(1))
            assertEquals(SyncWatchType.WATCHING, first.status)
            assertTrue(SimklApi().updateStatus(auth, """{"Simkl":"91"}""", first))
        }
        assertEquals(listOf("/", "/v2/anime/10/my_list_status", "/tv/episodes/91",
            "/sync/add-to-list", "/sync/history"), calls)
    }

    @Test fun simklBrowserCodeExchangeAndRotation() {
        if (!SyncClient.SIMKL.usesBundledClient || SyncClient.SIMKL.legacySimkl) return
        val api = SimklApi()
        val login = requireNotNull(api.loginRequest())
        val state = login.url.toHttpUrl().queryParameter("state")
        val callback = "maincls://simkl?state=$state&code=example&iss=https%3A%2F%2Fsimkl.com"
        val calls = mutableListOf<String>()
        withServer({ req ->
            assertEquals("https://api.simkl.com/oauth2/token", req.url.toString())
            val body = Buffer().also { req.body?.writeTo(it) }.readUtf8()
            assertFalse("client_secret" in body)
            calls.add(body)
            """{"access_token":"example","refresh_token":"renew","expires_in":3600,"token_type":"Bearer"}"""
        }) {
            assertNull(api.login(callback.replace("simkl.com", "other.example"), login.payload))
            val result = requireNotNull(api.login(callback, login.payload))
            assertEquals("example", api.refreshToken(result)?.accessToken)
        }
        assertEquals(2, calls.size)
        assertTrue("code_verifier=" in calls[0] && "grant_type=authorization_code" in calls[0])
        assertTrue("refresh_token=renew" in calls[1])
    }

    @Test fun aniListProfileAndList() {
        val fields = mutableListOf<String>()
        withServer({ req ->
            assertEquals("Bearer test", req.header("Authorization"))
            val body = Buffer().also { req.body!!.writeTo(it) }.readUtf8()
            assertTrue(body.contains("query"))
            if ("Viewer" in body) {
                fields.add("user")
                """{"data":{"Viewer":{"id":42,"name":"Tester","avatar":null,"favourites":null}}}"""
            } else {
                assertTrue("MediaListCollection" in body)
                fields.add("list")
                """{"data":{"MediaListCollection":{"lists":[]}}}"""
            }
        }) { readAccount(AniListApi()) }
        assertEquals(listOf("user", "list"), fields)
    }

    @Test fun malProfileWithoutLocationAndPaginatedList() {
        val offsets = mutableListOf<String>()
        withServer({ req ->
            assertEquals("Bearer test", req.header("Authorization"))
            if (req.url.encodedPath.endsWith("animelist")) {
                val offset = req.url.queryParameter("offset")!!
                offsets.add(offset)
                if (offset == "0") """{"data":[],"paging":{"next":"https://example.org/?offset=100"}}"""
                else """{"data":[],"paging":{}}"""
            } else """{"id":42,"name":"Tester"}"""
        }) { readAccount(MALApi()) }
        assertEquals(listOf("0", "100"), offsets)
    }

    @Test fun simklProfileActivitiesAndList() {
        val paths = mutableListOf<String>()
        withServer({ req ->
            assertEquals("Bearer test", req.header("Authorization"))
            assertEquals("GET", req.method)
            assertEquals("cloudstream-maincls", req.url.queryParameter("app-name"))
            val path = req.url.encodedPath.trimEnd('/')
            paths.add(path)
            when (path) {
                "/users/settings" -> """{"user":{"name":"Tester"},"account":{"id":42}}"""
                "/sync/activities" -> """{"tv_shows":{},"anime":{},"movies":{}}"""
                "/sync/all-items" -> """{"shows":[],"anime":[],"movies":[]}"""
                else -> error(path)
            }
        }) { readAccount(SimklApi()) }
        assertEquals(listOf("/users/settings", "/sync/activities", "/sync/all-items"), paths)
    }
}
