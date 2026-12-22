package com.lagradost.cloudstream3.telegram

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import com.lagradost.cloudstream3.BuildConfig
import dev.g000sha256.tdl.TdlClient
import dev.g000sha256.tdl.TdlResult
import dev.g000sha256.tdl.dto.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class TelegramError(val code: Int, val reason: String) : Exception()

internal fun <T> TdlResult<T>.checked(): T = when (this) {
    is TdlResult.Success -> result
    is TdlResult.Failure -> throw TelegramError(code, message)
}

/** Never use the regular settings store for credentials. It can be exported by the user. */
private object SessionStorage {
    private const val alias = "cloudstream.telegram.v1"
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "telegram.key"))

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build())
        }.generateKey()
    }

    class Credentials(val apiId: Int, val hash: String, val databaseKey: ByteArray)

    fun load(context: Context): Credentials? {
        val stored = file(context)
        if (!stored.baseFile.exists()) return null
        val data = stored.readFully()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data, 0, 12))
        val plain = cipher.doFinal(data, 12, data.size - 12)
        return Credentials(String(plain, 64, plain.size - 64, Charsets.UTF_8).toInt(),
            String(plain, 32, 32, Charsets.UTF_8), plain.copyOf(32))
    }

    fun save(context: Context, credentials: Credentials) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val bytes = cipher.iv + cipher.doFinal(credentials.databaseKey +
            (credentials.hash + credentials.apiId).toByteArray())
        val stored = file(context)
        val out = stored.startWrite()
        try {
            out.write(bytes)
            stored.finishWrite(out)
        } catch (e: Exception) {
            stored.failWrite(out)
            throw e
        }
    }

    fun clear(context: Context) = file(context).delete()
}

/** One client owns the encrypted TDLib database. It is started only on explicit use. */
internal object TelegramSession {
    private val lock = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var client: TdlClient? = null
    val state = MutableStateFlow<AuthorizationState?>(null)

    suspend fun connect(context: Context, id: Int? = null, hash: String? = null): TdlClient? =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val app = context.applicationContext
                val credentials = if (id != null && hash != null) {
                    require(id > 0 && hash.matches(Regex("[a-fA-F0-9]{32}")))
                    SessionStorage.Credentials(id, hash, ByteArray(32).also { SecureRandom().nextBytes(it) })
                } else SessionStorage.load(app) ?: return@withLock null

                val td = client ?: TdlClient.create().also { newClient ->
                    client = newClient
                    scope.launch(start = CoroutineStart.UNDISPATCHED) {
                        newClient.authorizationStateUpdates.first { update ->
                            val next = update.authorizationState
                            if (next is AuthorizationStateClosed) {
                                lock.withLock {
                                    if (client === newClient) {
                                        client = null
                                        state.value = null
                                    }
                                }
                                true
                            } else {
                                state.value = next
                                false
                            }
                        }
                    }
                }
                val initial = td.getAuthorizationState().checked()
                if (initial is AuthorizationStateWaitTdlibParameters) {
                    val dir = File(app.noBackupFilesDir, "telegram")
                    td.setTdlibParameters(
                        useTestDc = false,
                        databaseDirectory = dir.absolutePath,
                        filesDirectory = File(dir, "files").absolutePath,
                        databaseEncryptionKey = credentials.databaseKey,
                        useFileDatabase = false, useChatInfoDatabase = false,
                        useMessageDatabase = false, useSecretChats = false,
                        apiId = credentials.apiId, apiHash = credentials.hash,
                        systemLanguageCode = Locale.getDefault().language.ifBlank { "en" },
                        deviceModel = Build.MODEL, systemVersion = Build.VERSION.RELEASE,
                        applicationVersion = BuildConfig.VERSION_NAME
                    ).checked()
                    if (id != null) SessionStorage.save(app, credentials)
                }
                state.value = td.getAuthorizationState().checked()
                td
            }
        }

    suspend fun loggedIn(context: Context): TdlClient? {
        val td = connect(context) ?: return null
        return td.takeIf { state.value is AuthorizationStateReady }
    }

    suspend fun resetLogin(context: Context) {
        withContext(Dispatchers.IO) {
            lock.withLock {
                val td = client
                if (td != null) {
                    check(td.getAuthorizationState().checked() !is AuthorizationStateReady)
                    td.destroy().checked()
                }
                SessionStorage.clear(context)
            }
            state.first { it == null }
        }
    }

    suspend fun logout(context: Context) = withContext(Dispatchers.IO) {
        androidx.work.WorkManager.getInstance(context).cancelAllWorkByTag(TelegramWorker.TAG)
        lock.withLock {
            val td = client
            if (td != null && state.value !is AuthorizationStateClosed) td.logOut().checked()
            SessionStorage.clear(context)
            File(context.noBackupFilesDir, "telegram-jobs").deleteRecursively()
        }
    }
}
