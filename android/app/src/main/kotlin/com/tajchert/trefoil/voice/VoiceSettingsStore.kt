package com.tajchert.trefoil.voice

import android.content.Context
import android.util.AtomicFile
import com.tajchert.trefoil.core.model.DictationLanguage
import com.tajchert.trefoil.security.ProcessKeyCache
import com.tajchert.trefoil.security.SecretEnvelope
import com.tajchert.trefoil.security.keystoreKey
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** The account id and API token read together, so a concurrent save never mixes an old one with a new one. */
data class VoiceCredentials(val accountId: String, val token: String) {
    override fun toString() = "VoiceCredentials(accountId=$accountId, token=<redacted>)"
}

/** Voice input settings: the Cloudflare API token is a secret, everything else is a plain preference. */
interface VoiceSettingsStore {
    val settings: StateFlow<VoiceSettings>

    /** One consistent snapshot of the account id and token; null when either is missing or the token cannot be read. */
    suspend fun credentials(): VoiceCredentials?

    /**
     * A null [token] keeps the stored token, a blank one deletes it. Whitespace (a pasted line break) is stripped;
     * a token with other characters outside printable ASCII is rejected with [IllegalArgumentException].
     */
    suspend fun save(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean)
}

/** A Cloudflare API token with pasted whitespace removed, or null when it could not be a valid HTTP header value. */
internal fun normalizeApiToken(raw: String): String? {
    val token = raw.filterNot { it.isWhitespace() }
    return token.takeIf { it.isNotEmpty() && it.all { c -> c in '!'..'~' } }
}

/**
 * Account id, language and the hints toggle live in `SharedPreferences("trefoil.ui")`; the token is encrypted with its own
 * Android Keystore AES-GCM key (`trefoil.voice.v1`) into `voice-token.v1` in `noBackupFilesDir`, the same envelope as
 * [com.tajchert.trefoil.security.EnvironmentVault] (adapted from Flocket's KeystoreSecretCipher, Apache-2.0).
 * Construction touches only preferences and the token file's existence, never the Keystore. Never logs the token.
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

    override suspend fun credentials(): VoiceCredentials? = withContext(Dispatchers.IO) {
        synchronized(LOCK) {
            val accountId = prefs.getString(ACCOUNT_ID, null)?.takeIf { it.isNotBlank() } ?: return@synchronized null
            val token = readToken()?.let(::normalizeApiToken) ?: return@synchronized null
            VoiceCredentials(accountId, token)
        }
    }

    /** Missing, unreadable (I/O, Keystore) or undecryptable tokens all read as null; the user re-enters it. */
    private fun readToken(): String? = try {
        val (nonce, encrypted) = SecretEnvelope.decode(tokenFile.readFully())
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        KEY.use { cipher.init(Cipher.DECRYPT_MODE, it, GCMParameterSpec(128, nonce)) }
        cipher.doFinal(encrypted).decodeToString()
    } catch (_: Exception) { null }

    /**
     * Writes and publishes [settings] as one step that a closed sheet (a cancelled caller) cannot interrupt, so the flow never
     * lags what is stored. A preference commit that fails is reported as an [java.io.IOException] after publishing.
     */
    override suspend fun save(accountId: String, token: String?, language: DictationLanguage, useThreadHints: Boolean) {
        val normalized = token?.takeIf { it.isNotBlank() }?.let { requireNotNull(normalizeApiToken(it)) { "Invalid API token format" } }
        withContext(Dispatchers.IO + NonCancellable) {
            synchronized(LOCK) {
                try {
                    when {
                        token == null -> Unit
                        normalized == null -> tokenFile.delete()
                        else -> writeToken(normalized)
                    }
                    val committed = prefs.edit()
                        .putString(ACCOUNT_ID, accountId.trim()).putString(LANGUAGE, language.name).putBoolean(THREAD_HINTS, useThreadHints)
                        .commit()
                    if (!committed) throw java.io.IOException("Voice settings were not written")
                } finally {
                    state.value = readSettings()
                }
            }
        }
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
        /** One lock per process: instances share the same file, and credentials are read and saved under it together. */
        val LOCK = Any()
        val KEY = ProcessKeyCache { keystoreKey("trefoil.voice.v1") }
    }
}
