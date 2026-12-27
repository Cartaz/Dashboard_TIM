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
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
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
    private val lock = Any()
    private var cachedSession: SavedSession? = null
    private var cachedKey: SecretKey? = null

    /** Fast existence check (`stat` only, zero KeyStore IPC) to skip background work when logged out. */
    fun hasSavedSessionFile(): Boolean = synchronized(lock) {
        cachedSession?.let { it.hasToken() || it.refreshToken.isNotBlank() }
            ?: (sessionFile.isFile && sessionFile.length() > IV_LEN)
    }

    override fun loadSession(): SavedSession = synchronized(lock) {
        cachedSession?.let { return it }
        if (!sessionFile.isFile) {
            return SavedSession().also { cachedSession = it }
        }
        return try {
            val raw = sessionFile.readBytes()
            if (raw.size <= IV_LEN) {
                return SavedSession().also { cachedSession = it }
            }
            val iv = raw.copyOfRange(0, IV_LEN)
            val cipherText = raw.copyOfRange(IV_LEN, raw.size)
            val plainBytes = decryptWithKeyRetry(iv, cipherText)
            val loaded = SavedSession.fromJsonStr(String(plainBytes, StandardCharsets.UTF_8))
            cachedSession = loaded
            loaded
        } catch (_: GeneralSecurityException) {
            SavedSession().also { cachedSession = it }
        } catch (_: ProviderException) {
            SavedSession().also { cachedSession = it }
        } catch (_: Exception) {
            SavedSession()
        }
    }

    override fun saveSession(session: SavedSession) {
        synchronized(lock) {
            try {
                val normalized = session.copy(
                    authToken = session.authToken.trim(),
                    msisdn = session.msisdn.trim(),
                    updatedAt = session.updatedAt.trim(),
                    refreshToken = session.refreshToken.trim(),
                )
                val plainBytes = normalized.toJsonStr().toByteArray(StandardCharsets.UTF_8)
                val payload = encryptWithKeyRetry(plainBytes)
                atomicWriteBytes(sessionFile, payload)
                cachedSession = normalized
            } catch (e: Exception) {
                throw DashboardError.Io("Impossibile salvare la sessione: ${e.message}")
            }
        }
    }

    /** Deletes `session.enc` and resets the in-memory cache (safe on background IO threads). */
    fun clearSessionFileOnly() {
        synchronized(lock) {
            runCatching { sessionFile.delete() }
            cachedSession = SavedSession()
        }
    }

    /** Removes WebView cookies (safe on background IO threads). */
    fun clearWebCookiesOnly() {
        runCatching {
            val cm = CookieManager.getInstance()
            cm.removeAllCookies(null)
            cm.flush()
        }
    }

    /** Clears WebStorage (must be invoked on the Main Thread per Android WebView contract). */
    fun clearWebStorageOnly() {
        runCatching {
            WebStorage.getInstance().deleteAllData()
        }
    }

    fun clearSession() {
        clearSessionFileOnly()
        clearWebCookiesOnly()
        clearWebStorageOnly()
    }

    private fun decryptWithKeyRetry(iv: ByteArray, cipherText: ByteArray): ByteArray {
        fun decrypt(key: SecretKey): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
            return cipher.doFinal(cipherText)
        }
        return try {
            decrypt(getOrCreateKeyLocked())
        } catch (e: GeneralSecurityException) {
            if (cachedKey == null) throw e
            cachedKey = null
            decrypt(getOrCreateKeyLocked())
        } catch (e: ProviderException) {
            if (cachedKey == null) throw e
            cachedKey = null
            decrypt(getOrCreateKeyLocked())
        }
    }

    private fun encryptWithKeyRetry(plainBytes: ByteArray): ByteArray {
        fun encrypt(key: SecretKey): ByteArray {
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, key)
            val iv = cipher.iv
            val encrypted = cipher.doFinal(plainBytes)
            val payload = ByteArray(iv.size + encrypted.size)
            System.arraycopy(iv, 0, payload, 0, iv.size)
            System.arraycopy(encrypted, 0, payload, iv.size, encrypted.size)
            return payload
        }
        return try {
            encrypt(getOrCreateKeyLocked())
        } catch (e: GeneralSecurityException) {
            if (cachedKey == null) throw e
            cachedKey = null
            encrypt(getOrCreateKeyLocked())
        } catch (e: ProviderException) {
            if (cachedKey == null) throw e
            cachedKey = null
            encrypt(getOrCreateKeyLocked())
        }
    }

    private fun getOrCreateKeyLocked(): SecretKey {
        cachedKey?.let { return it }
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) {
            cachedKey = existing
            return existing
        }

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
        return generator.generateKey().also { cachedKey = it }
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "dashboard_tim_session_aes_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val IV_LEN = 12
        private const val GCM_TAG_BITS = 128
    }
}

class SettingsStore internal constructor(private val settingsFile: File) {

    constructor(context: Context) : this(File(context.applicationContext.filesDir, "settings.json"))

    private val lock = Any()
    private var cachedSettings: AppSettings? = null
    private var persistedOnDisk: Boolean = false

    fun load(): AppSettings = synchronized(lock) {
        cachedSettings?.let { return it }
        if (!settingsFile.isFile) {
            persistedOnDisk = false
            return AppSettings().also { cachedSettings = it }
        }
        val raw = runCatching { settingsFile.readText(StandardCharsets.UTF_8) }.getOrNull()
            ?: return AppSettings()
        val maybeParsed = AppSettings.parseJsonObjectOrNull(raw)
        val parsed = maybeParsed ?: AppSettings()
        persistedOnDisk = maybeParsed != null
        cachedSettings = parsed
        parsed
    }

    fun save(settings: AppSettings) {
        synchronized(lock) {
            val normalized = settings.normalized()
            if (persistedOnDisk && cachedSettings == normalized) return
            try {
                atomicWriteBytes(
                    settingsFile,
                    normalized.toJsonStr().toByteArray(StandardCharsets.UTF_8),
                )
                cachedSettings = normalized
                persistedOnDisk = true
            } catch (e: Exception) {
                throw DashboardError.Io("Impossibile salvare le impostazioni: ${e.message}")
            }
        }
    }
}

/**
 * Pure JVM state gate coordinating the persisted `isSyncing` flag across cold-start stale-flag
 * cleanup and concurrent widget refresh taps.
 */
internal class SyncingFlagGate(
    private val readPersisted: () -> Boolean,
    private val writePersisted: (Boolean) -> Unit,
) {
    private val lock = Any()
    private var touchedInProcess = false

    fun clearStaleFromPreviousProcess(): Boolean = synchronized(lock) {
        if (touchedInProcess) return false
        touchedInProcess = true
        if (!readPersisted()) return false
        writePersisted(false)
        true
    }

    fun tryBegin(isSyncInProgress: () -> Boolean): Boolean = synchronized(lock) {
        // Ignore a persisted `true` from a previous dead process if this process has not touched it yet.
        if (isSyncInProgress() || (touchedInProcess && readPersisted())) return false
        touchedInProcess = true
        writePersisted(true)
        true
    }

    fun isSyncingInCurrentProcess(): Boolean = synchronized(lock) {
        touchedInProcess && readPersisted()
    }

    fun markTouched() = synchronized(lock) {
        touchedInProcess = true
    }
}

/**
 * Lightweight ephemeral state shared between WorkManager, MainActivity and the Home Screen Widget.
 */
class WidgetStatusStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val lock = Any()
    private val syncingGate = SyncingFlagGate(
        readPersisted = { prefs.getBoolean(KEY_SYNCING, false) },
        writePersisted = { value -> prefs.edit().putBoolean(KEY_SYNCING, value).apply() },
    )

    /**
     * Clears a stale `isSyncing` flag left over from a previous killed process, without racing
     * against a widget refresh that already started in this process.
     */
    fun clearStaleSyncingFlagFromPreviousProcess(): Boolean = synchronized(lock) {
        syncingGate.clearStaleFromPreviousProcess()
    }

    /** Atomically checks and sets `isSyncing = true` to serialize concurrent widget refresh taps. */
    fun tryBeginWidgetSync(isSyncInProgress: () -> Boolean): Boolean = synchronized(lock) {
        syncingGate.tryBegin(isSyncInProgress)
    }

    /** True only when a sync was actively started in the current process (ignores crashed-process leftovers). */
    val isSyncingInCurrentProcess: Boolean
        get() = synchronized(lock) { syncingGate.isSyncingInCurrentProcess() }

    var isSyncing: Boolean
        get() = prefs.getBoolean(KEY_SYNCING, false)
        set(value) = synchronized(lock) {
            syncingGate.markTouched()
            if (prefs.getBoolean(KEY_SYNCING, false) == value) return
            prefs.edit().putBoolean(KEY_SYNCING, value).apply()
        }

    var needsLogin: Boolean
        get() = prefs.getBoolean(KEY_NEEDS_LOGIN, false)
        set(value) = synchronized(lock) {
            if (prefs.getBoolean(KEY_NEEDS_LOGIN, false) == value) return
            prefs.edit().putBoolean(KEY_NEEDS_LOGIN, value).apply()
        }

    var lastError: String
        get() = prefs.getString(KEY_LAST_ERROR, "") ?: ""
        set(value) = synchronized(lock) {
            if ((prefs.getString(KEY_LAST_ERROR, "") ?: "") == value) return
            prefs.edit().putString(KEY_LAST_ERROR, value).apply()
        }

    /** Last periodic sync interval persisted in WorkManager (`-1` = unknown/not yet synced). */
    var scheduledSyncInterval: Int
        get() = prefs.getInt(KEY_SCHEDULED_SYNC_INTERVAL, -1)
        set(value) = synchronized(lock) {
            if (prefs.getInt(KEY_SCHEDULED_SYNC_INTERVAL, -1) == value) return
            prefs.edit().putInt(KEY_SCHEDULED_SYNC_INTERVAL, value).apply()
        }

    fun markSyncSuccess() = synchronized(lock) {
        syncingGate.markTouched()
        if (!prefs.getBoolean(KEY_SYNCING, false) &&
            !prefs.getBoolean(KEY_NEEDS_LOGIN, false) &&
            (prefs.getString(KEY_LAST_ERROR, "") ?: "").isEmpty()
        ) {
            return
        }
        prefs.edit()
            .putBoolean(KEY_SYNCING, false)
            .putBoolean(KEY_NEEDS_LOGIN, false)
            .putString(KEY_LAST_ERROR, "")
            .apply()
    }

    fun markNeedsLogin() = synchronized(lock) {
        syncingGate.markTouched()
        if (!prefs.getBoolean(KEY_SYNCING, false) &&
            prefs.getBoolean(KEY_NEEDS_LOGIN, false) &&
            (prefs.getString(KEY_LAST_ERROR, "") ?: "").isEmpty()
        ) {
            return
        }
        prefs.edit()
            .putBoolean(KEY_SYNCING, false)
            .putBoolean(KEY_NEEDS_LOGIN, true)
            .putString(KEY_LAST_ERROR, "")
            .apply()
    }

    fun markSyncError(message: String) = synchronized(lock) {
        syncingGate.markTouched()
        if (!prefs.getBoolean(KEY_SYNCING, false) &&
            (prefs.getString(KEY_LAST_ERROR, "") ?: "") == message
        ) {
            return
        }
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
        private const val KEY_SCHEDULED_SYNC_INTERVAL = "scheduled_sync_interval"
    }
}

internal fun atomicWriteBytes(target: File, bytes: ByteArray) {
    val parent = target.parentFile
    parent?.mkdirs()
    val tmp = File.createTempFile("${target.name}.", ".tmp", parent)
    try {
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            tmp.copyTo(target, overwrite = true)
        }
    } finally {
        if (tmp.exists()) tmp.delete()
    }
}
