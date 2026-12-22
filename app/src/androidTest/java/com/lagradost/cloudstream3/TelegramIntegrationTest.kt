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
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TelegramIntegrationTest {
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
            onView(withText("Test transfer")).check(matches(isDisplayed()))
            pressBack()
        }
    }

    @Test fun transferControlsAndFirstRunSetup() {
        val sample = runBlocking {
            newExtractorLink("test", "Test mirror", "https://example.org/sample.mp4",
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
            onView(withText("720p · Test mirror")).check(matches(isDisplayed()))
            pressBack()
            scenario.onActivity { activity ->
                TelegramSettings.chooseMode(activity) { fail("Cancelling must not start an upload") }
            }
            onView(withText("File")).check(matches(isDisplayed()))
            onView(withText("Video")).check(matches(isDisplayed()))
            pressBack()
            scenario.onActivity { activity ->
                TelegramSettings.open(activity) { fail("Fresh install must require setup") }
            }
            // Session lookup runs on IO. Wait for the setup window before matching its fields.
            onView(withHint(R.string.tg_id)).inRoot(isDialog()).check(matches(isDisplayed()))
            onView(withHint(R.string.tg_hash)).inRoot(isDialog()).check(matches(isDisplayed()))
        }
    }
}
