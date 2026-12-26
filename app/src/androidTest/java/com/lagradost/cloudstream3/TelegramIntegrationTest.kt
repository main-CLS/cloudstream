package com.lagradost.cloudstream3

import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.Espresso.pressBack
import androidx.test.espresso.matcher.RootMatchers.isDialog
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkInfo
import com.lagradost.cloudstream3.telegram.MediaEngine
import com.lagradost.cloudstream3.telegram.MediaSettings
import com.lagradost.cloudstream3.telegram.MediaOptions
import com.lagradost.cloudstream3.telegram.TelegramUpload
import com.lagradost.cloudstream3.telegram.TelegramDownload
import com.lagradost.cloudstream3.telegram.TelegramWorker
import com.lagradost.cloudstream3.telegram.TelegramTransfers
import com.lagradost.cloudstream3.telegram.Transfer
import com.lagradost.cloudstream3.telegram.TransferPicker
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.withHint
import com.lagradost.cloudstream3.databinding.FragmentResultBinding
import com.lagradost.cloudstream3.databinding.PlayerCustomLayoutBinding
import com.lagradost.cloudstream3.databinding.ResultEpisodeBinding
import com.lagradost.cloudstream3.databinding.ResultEpisodeLargeBinding
import com.lagradost.cloudstream3.telegram.TelegramSettings
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.AuthorizationStateWaitTdlibParameters
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TelegramIntegrationTest {
    // Espresso does not track provider probes, TDLib session lookup or WorkManager LiveData.
    // Wait on the test thread for the actual view, keeping the original visibility assertion.
    private fun awaitView(matcher: org.hamcrest.Matcher<android.view.View>) {
        val deadline = android.os.SystemClock.elapsedRealtime() + 30_000L
        while (true) {
            try {
                onView(matcher).check(matches(isDisplayed()))
                return
            } catch (missing: androidx.test.espresso.NoMatchingViewException) {
                if (android.os.SystemClock.elapsedRealtime() >= deadline) throw missing
                android.os.SystemClock.sleep(250)
            }
        }
    }

    @Test fun nativeMediaAndDocumentPassThrough() = runBlocking {
        val instrumentation = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        val app = instrumentation.targetContext
        val dir = java.io.File(app.cacheDir, "media-fixture").apply { mkdirs() }
        val src = java.io.File(dir,"wrong.mp4")
        val previous = MediaSettings.read(app)
        try {
            instrumentation.context.assets.open("synthetic.mkv").use { input ->
                src.outputStream().use { input.copyTo(it) }
            }
            val saved = previous.copy(primary = "ja",secondary = "en",strict = true)
            MediaSettings.save(app,saved)
            assertEquals(saved,MediaSettings.read(app))
            val options = MediaOptions()
            val before = src.readBytes()
            val raw = MediaEngine.prepare(app,src,options,false,src.length()) { _,_,_,_ -> }
            assertEquals(src,raw.file)
            val video = MediaEngine.prepare(app,src,options,true,1000000L) { _,_,_,_ -> }
            assertEquals(listOf("hin","eng"),video.info!!.audio.map { it.language })
            assertArrayEquals(before,src.readBytes())
            val message = TelegramUpload.videoContent(video,dev.g000sha256.tdl.dto.FormattedText("Test",emptyArray()))
            assertTrue(message.video.supportsStreaming)
            assertEquals(128,message.video.width)
            assertEquals(72,message.video.height)
            assertNotNull(message.video.thumbnail)
            Unit
        } finally {
            MediaSettings.save(app,previous)
            dir.deleteRecursively()
        }
    }

    @Test fun nativeClientLoadsWithoutCredentials() = runBlocking {
        withTimeout(30000) {
            val client = TdlClient.create()
            try {
                val state = client.getAuthorizationState()
                assertTrue(state is TdlResult.Success && state.result is AuthorizationStateWaitTdlibParameters)
            } finally {
                client.close()
            }
        }
    }

    @Test fun stagesVideoOnAndroidWhenServerDeniesRanges() = runBlocking {
        val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
        val dir = java.io.File(context.cacheDir, "staging-test").apply { mkdirs() }
        val payload = ByteArray(200000) { (it % 127).toByte() }
        val server = java.net.ServerSocket(0, 2, java.net.InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 20000
        val responder = async(kotlinx.coroutines.Dispatchers.IO) {
            repeat(2) {
                server.accept().use { socket ->
                    socket.soTimeout = 10000
                    val reader = socket.getInputStream().bufferedReader()
                    val headers = generateSequence { reader.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                    val out = socket.getOutputStream()
                    if (headers.any { it.startsWith("Range:", ignoreCase = true) }) {
                        out.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                    } else {
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\nConnection: close\r\n" +
                            "Content-Length: " + payload.size + "\r\n\r\n").toByteArray())
                        out.write(payload)
                    }
                }
            }
        }
        try {
            val link = newExtractorLink("Test", "Mirror", "http://127.0.0.1:" + server.localPort + "/video",
                ExtractorLinkType.VIDEO) { quality = 720 }
            var reported = 0L
            val output = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                TelegramDownload(context, 500000) { done, _ -> reported = done }
                    .stage(dir, "Sample", link, null, 720, null)
            }
            responder.await()
            assertEquals(payload.size.toLong(), reported)
            assertArrayEquals(payload, output.readBytes())
        } finally {
            server.close()
            responder.cancel()
            dir.deleteRecursively()
        }
    }

    @Test fun foregroundWorkerReportsMissingLoginInHistory() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val context = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation().targetContext
            val manager = WorkManager.getInstance(context)
            val request = OneTimeWorkRequestBuilder<TelegramWorker>()
                .addTag(TelegramWorker.TAG).addTag("title:Test transfer")
                .setExpedited(androidx.work.OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .build()
            val root = java.io.File(context.noBackupFilesDir, "telegram-jobs").apply { mkdirs() }
            val file = java.io.File(root, request.id.toString())
            Transfer(-1L, emptyList(), null, "Test transfer", null, false).save(file)
            manager.enqueue(request).result.get()
            val result = runBlocking {
                withTimeout(60000) {
                    var info = manager.getWorkInfoById(request.id).get()!!
                    while (!info.state.isFinished) {
                        kotlinx.coroutines.delay(250)
                        info = manager.getWorkInfoById(request.id).get()!!
                    }
                    info
                }
            }
            assertEquals(WorkInfo.State.FAILED, result.state)
            assertEquals(context.getString(R.string.tg_login_required), result.outputData.getString("message"))
            assertFalse(file.exists())
            scenario.onActivity { TelegramTransfers.show(it) }
            onView(withText(R.string.tg_transfers)).inRoot(isDialog()).check(matches(isDisplayed()))
            awaitView(withText("Test transfer"))
            onView(withText("Test transfer")).check(matches(isDisplayed()))
            pressBack()
        }
    }

    @Test fun transferControlsAndFirstRunSetup() {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        server.soTimeout = 60000
        kotlin.concurrent.thread(isDaemon = true) {
            server.use {
                it.accept().use { socket ->
                    val reader = socket.getInputStream().bufferedReader()
                    while (!reader.readLine().isNullOrEmpty()) Unit
                    socket.getOutputStream().write(("HTTP/1.1 200 OK\r\nContent-Type: video/mp4\r\n" +
                        "Content-Length: 5\r\nConnection: close\r\n\r\nvideo").toByteArray())
                }
            }
        }
        val sample = runBlocking {
            newExtractorLink("test", "Test mirror", "http://127.0.0.1:" + server.localPort + "/sample.mp4",
                ExtractorLinkType.VIDEO) { quality = 720 }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val inflater = activity.layoutInflater
                val movie = FragmentResultBinding.inflate(inflater)
                assertNotNull(movie.telegramMovie)
                assertNotNull(movie.telegramBatch)
                assertNotNull(ResultEpisodeBinding.inflate(inflater).telegramButton)
                assertNotNull(ResultEpisodeLargeBinding.inflate(inflater).telegramButton)
                for (layout in listOf(R.layout.player_custom_layout, R.layout.player_custom_layout_tv,
                    R.layout.trailer_custom_layout)) {
                    val binding = PlayerCustomLayoutBinding.bind(inflater.inflate(layout, null, false))
                    assertNotNull(binding.playerTelegram)
                }
                TransferPicker.show(activity, emptyList(), listOf(sample), "Sample",
                    download = { fail("Cancelling must not start a download") })
            }
            awaitView(withText("720p · Test mirror"))
            onView(withText("720p · Test mirror")).check(matches(isDisplayed()))
            pressBack()
            scenario.onActivity { activity ->
                val prefs = activity.getSharedPreferences("telegram_display", 0)
                prefs.edit().remove("format").apply()
                var defaultVideo = false
                TelegramSettings.chooseMode(activity) { defaultVideo = it }
                assertTrue(defaultVideo)
                prefs.edit().putInt("format", 0).apply()
                TelegramSettings.chooseMode(activity) { fail("Cancelling must not start an upload") }
            }
            onView(withText("File")).check(matches(isDisplayed()))
            onView(withText("Video")).check(matches(isDisplayed()))
            pressBack()
            scenario.onActivity { activity ->
                TelegramSettings.open(activity) { fail("Fresh install must require setup") }
            }
            // Session lookup runs on IO. Wait for the setup window before matching its fields.
            awaitView(withHint(R.string.tg_id))
            onView(withHint(R.string.tg_id)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withHint(R.string.tg_hash)).inRoot(isDialog()).check(matches(isDisplayed()))
        }
    }
}
