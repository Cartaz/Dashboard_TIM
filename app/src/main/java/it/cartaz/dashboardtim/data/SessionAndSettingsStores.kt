package it.cartaz.dashboardtim.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.webkit.CookieManager
import android.webkit.WebStorage
import it.cartaz.dashboardtim.core.AppSettings
import it.cartaz.dashboardtim.core.DashboardError
import it.cartaz.dashboardtim.core.SavedSession
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Hardware-backed Android Keystore (AES-256-GCM) storage for the MyTIM session token.
 * No credentials or passwords are ever stored.
 */
class AndroidSessionStore(context: Context) : SessionRepository {

    private val sessionFile = File(context.applicationContext.filesDir, "session.enc")

    override fun loadSession(): SavedSession {
        if (!sessionFile.isFile) return SavedSession()
        return runCatching {
            val raw = sessionFile.readBytes()
            if (raw.size <= IV_LEN) return SavedSession()
            val iv = raw.copyOfRange(0, IV_LEN)
            val cipherText = raw.copyOfRange(IV_LEN, raw.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
            val plain = String(cipher.doFinal(cipherText), StandardCharsets.UTF_8)
            SavedSession.fromJsonStr(plain)
        }.getOrDefault(SavedSession())
    }

    override fun saveSession(session: SavedSession) {
        try {
            val plainBytes = session.toJsonStr().toByteArray(StandardCharsets.UTF_8)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainBytes)
            val payload = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, payload, 0, iv.size)
            System.arraycopy(encrypted, 0, payload, iv.size, encrypted.size)
            atomicWriteBytes(sessionFile, payload)
        } catch (e: Exception) {
            throw DashboardError.Io("Impossibile salvare la sessione: ${e.message}")
        }
    }

    override fun clearSession() {
        runCatching { sessionFile.delete() }
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        generator.init(spec)
        return generator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dashboard_tim_session_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val GCM_TAG_BITS = 128
    }
}

class SettingsStore(context: Context) {
    private val settingsFile = File(context.applicationContext.filesDir, "settings.json")

    fun load(): AppSettings {
        if (!settingsFile.isFile) return AppSettings()
        return runCatching {
            AppSettings.fromJsonStr(settingsFile.readText(StandardCharsets.UTF_8))
        }.getOrDefault(AppSettings())
    }

    fun save(settings: AppSettings) {
        try {
            atomicWriteBytes(
                settingsFile,
                settings.normalized().toJsonStr().toByteArray(StandardCharsets.UTF_8),
            )
        } catch (e: Exception) {
            throw DashboardError.Io("Impossibile salvare le impostazioni: ${e.message}")
        }
    }
}

/**
 * Lightweight ephemeral state shared between WorkManager, MainActivity and the Home Screen Widget.
 */
class WidgetStatusStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    var isSyncing: Boolean
        get() = prefs.getBoolean(KEY_SYNCING, false)
        set(value) { prefs.edit().putBoolean(KEY_SYNCING, value).apply() }

    var needsLogin: Boolean
        get() = prefs.getBoolean(KEY_NEEDS_LOGIN, false)
        set(value) { prefs.edit().putBoolean(KEY_NEEDS_LOGIN, value).apply() }

    var lastError: String
        get() = prefs.getString(KEY_LAST_ERROR, "") ?: ""
        set(value) { prefs.edit().putString(KEY_LAST_ERROR, value).apply() }

    fun markSyncSuccess() {
        prefs.edit()
            .putBoolean(KEY_SYNCING, false)
            .putBoolean(KEY_NEEDS_LOGIN, false)
            .putString(KEY_LAST_ERROR, "")
            .apply()
    }

    fun markNeedsLogin() {
        prefs.edit()
            .putBoolean(KEY_SYNCING, false)
            .putBoolean(KEY_NEEDS_LOGIN, true)
            .putString(KEY_LAST_ERROR, "")
            .apply()
    }

    fun markSyncError(message: String) {
        prefs.edit()
            .putBoolean(KEY_SYNCING, false)
            .putString(KEY_LAST_ERROR, message)
            .apply()
    }

    companion object {
        private const val PREFS_NAME = "dashboard_tim_widget_status"
        private const val KEY_SYNCING = "syncing"
        private const val KEY_NEEDS_LOGIN = "needs_login"
        private const val KEY_LAST_ERROR = "last_error"
    }
}

internal fun atomicWriteBytes(target: File, bytes: ByteArray) {
    target.parentFile?.mkdirs()
    val tmp = File(target.parentFile, "${target.name}.tmp")
    tmp.writeBytes(bytes)
    if (!tmp.renameTo(target)) {
        tmp.copyTo(target, overwrite = true)
        tmp.delete()
    }
}
