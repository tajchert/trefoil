package com.tajchert.trefoil.voice

import android.content.Context
import android.util.AtomicFile
import androidx.core.content.edit
import com.tajchert.trefoil.core.model.DictationLanguage
import com.tajchert.trefoil.security.ProcessKeyCache
import com.tajchert.trefoil.security.SecretEnvelope
import com.tajchert.trefoil.security.keystoreKey
import java.io.File
import java.io.FileNotFoundException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Voice input settings: the Cloudflare API token is a secret, everything else is a plain preference. */
interface VoiceSettingsStore {
    val settings: StateFlow<VoiceSettings>

    /** The stored API token, or null when none is saved or it cannot be decrypted. Never log it. */
    suspend fun token(): String?

    /** A null [token] keeps the stored token, a blank one deletes it. */
    suspend fun save(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean)
}

/**
 * Account id, language and the hints toggle live in `SharedPreferences("trefoil.ui")`; the token is encrypted with its own
 * Android Keystore AES-GCM key (`trefoil.voice.v1`) into `voice-token.v1` in `noBackupFilesDir`, the same envelope as
 * [com.tajchert.trefoil.security.EnvironmentVault] (adapted from Flocket's KeystoreSecretCipher, Apache-2.0).
 * Construction touches only preferences and the token file's existence, never the Keystore.
 */
class EncryptedVoiceSettingsStore(context: Context) : VoiceSettingsStore {
    private val prefs = context.applicationContext.getSharedPreferences("trefoil.ui", Context.MODE_PRIVATE)
    private val tokenFile = AtomicFile(File(context.applicationContext.noBackupFilesDir, "voice-token.v1"))
    private val state = MutableStateFlow(readSettings())
    override val settings: StateFlow<VoiceSettings> = state.asStateFlow()

    private fun readSettings() = VoiceSettings(
        accountId = prefs.getString(ACCOUNT_ID, null).orEmpty(),
        hasToken = tokenFile.baseFile.exists(),
        language = prefs.getString(LANGUAGE, null)?.let { name -> DictationLanguage.entries.firstOrNull { it.name == name } }
            ?: DictationLanguage.Auto,
        useThreadHints = prefs.getBoolean(THREAD_HINTS, true),
    )

    override suspend fun token(): String? = withContext(Dispatchers.IO) {
        synchronized(LOCK) {
            val bytes = try { tokenFile.readFully() } catch (_: FileNotFoundException) { return@synchronized null }
            try {
                val (nonce, encrypted) = SecretEnvelope.decode(bytes)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                KEY.use { cipher.init(Cipher.DECRYPT_MODE, it, GCMParameterSpec(128, nonce)) }
                cipher.doFinal(encrypted).decodeToString().takeIf { it.isNotBlank() }
            } catch (_: Exception) { null }
        }
    }

    override suspend fun save(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) {
        withContext(Dispatchers.IO) {
            synchronized(LOCK) {
                when {
                    token == null -> Unit
                    token.isBlank() -> tokenFile.delete()
                    else -> writeToken(token.trim())
                }
                prefs.edit(commit = true) {
                    putString(ACCOUNT_ID, accountId.trim()); putString(LANGUAGE, language.name); putBoolean(THREAD_HINTS, useThreadHints)
                }
            }
        }
        state.value = readSettings()
    }

    private fun writeToken(token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        KEY.use { cipher.init(Cipher.ENCRYPT_MODE, it) }
        val bytes = SecretEnvelope.encode(cipher.iv, cipher.doFinal(token.encodeToByteArray()))
        val stream = tokenFile.startWrite()
        try { stream.write(bytes); tokenFile.finishWrite(stream) } catch (e: Exception) { tokenFile.failWrite(stream); throw e }
    }

    private companion object {
        const val ACCOUNT_ID = "voiceAccountId"
        const val LANGUAGE = "voiceLanguage"
        const val THREAD_HINTS = "voiceThreadHints"
        /** One lock per process: instances share the same file. */
        val LOCK = Any()
        val KEY = ProcessKeyCache { keystoreKey("trefoil.voice.v1") }
    }
}
