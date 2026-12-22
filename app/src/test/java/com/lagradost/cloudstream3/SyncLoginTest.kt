package com.lagradost.cloudstream3

import com.lagradost.cloudstream3.syncproviders.*
import com.lagradost.cloudstream3.syncproviders.providers.*
import com.lagradost.cloudstream3.syncproviders.providers.SimklApi.Companion.DeviceToken
import kotlinx.coroutines.runBlocking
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
