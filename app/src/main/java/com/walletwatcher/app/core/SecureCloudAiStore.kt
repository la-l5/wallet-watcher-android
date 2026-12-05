package com.walletwatcher.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CloudAiSettings(
    val enabled: Boolean = false,
    val model: String = DeepSeekClassifierClient.DEFAULT_MODEL,
    val hasApiKey: Boolean = false,
    val endpointId: String = DeepSeekClassifierClient.ENDPOINT_ID
) {
    override fun toString(): String =
        "CloudAiSettings(enabled=$enabled, model=$model, hasApiKey=$hasApiKey, endpointId=$endpointId)"
}

/**
 * Abstraction for AES-GCM key wrapping so Android uses AndroidKeyStore while pure-JVM unit tests
 * can exercise the exact serialization, AAD endpoint binding, and fail-closed corruption paths.
 */
interface SecureKeyCipher {
    fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray
    fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray
}

/**
 * Stores the optional DeepSeek API key encrypted with AndroidKeyStore AES-256-GCM inside
 * [Context.getNoBackupFilesDir], strictly isolated from SQLite, WAL, and encrypted ledger backups.
 * - API key is bound to [DeepSeekClassifierClient.ENDPOINT_ID] via GCM AAD.
 * - Tracks a monotonic [currentGeneration] and invalidation listeners so disabling cloud AI,
 *   clearing key, changing endpoint, or starting a ledger restore immediately aborts in-flight jobs.
 */
class SecureCloudAiStore internal constructor(
    private val storageDir: File,
    private val cipher: SecureKeyCipher,
    private val secretFileDeleter: (File) -> Boolean = { file ->
        if (file.isFile) {
            val len = file.length().coerceIn(0L, 4096L).toInt()
            if (len > 0) {
                runCatching { file.writeBytes(ByteArray(len)) }
            }
        }
        file.delete()
    }
) {
    private val lock = Any()
    private val generation = AtomicLong(1L)
    private var runtimeForceDisabled: Boolean = false
    private val invalidationListeners = CopyOnWriteArrayList<() -> Unit>()
    private val secretFile: File get() = File(storageDir, SECRET_FILE_NAME)
    private val metaFile: File get() = File(storageDir, META_FILE_NAME)

    fun currentGeneration(): Long = generation.get()

    fun addInvalidationListener(listener: () -> Unit) {
        invalidationListeners.add(listener)
    }

    fun removeInvalidationListener(listener: () -> Unit) {
        invalidationListeners.remove(listener)
    }

    private fun notifyListenersOnly() {
        for (l in invalidationListeners) {
            runCatching { l() }
        }
    }

    fun loadSettings(): CloudAiSettings = synchronized(lock) {
        val meta = readMetaLocked()
        val hasSecret = secretFile.exists() && secretFile.length() > IV_LENGTH_BYTES + 16
        val endpointBound = meta.endpointId == DeepSeekClassifierClient.ENDPOINT_ID
        CloudAiSettings(
            enabled = !runtimeForceDisabled && meta.enabled && hasSecret && endpointBound,
            model = meta.model,
            hasApiKey = hasSecret && endpointBound,
            endpointId = DeepSeekClassifierClient.ENDPOINT_ID
        )
    }

    fun saveSettings(
        enabled: Boolean,
        model: String,
        newApiKey: String?,
        endpointId: String = DeepSeekClassifierClient.ENDPOINT_ID
    ): CloudAiSettings {
        var shouldInvalidate = false
        try {
            return synchronized(lock) {
                val cleanModel = model.trim().ifBlank { DeepSeekClassifierClient.DEFAULT_MODEL }
                require(DeepSeekClassifierClient.isValidModelName(cleanModel)) { "INVALID_MODEL" }
                val prevMeta = readMetaLocked()
                val endpointChanged = prevMeta.endpointId != endpointId
                val clearingKey = newApiKey != null && newApiKey.isBlank()
                if (!enabled || endpointChanged || clearingKey) {
                    runtimeForceDisabled = true
                    generation.incrementAndGet()
                    shouldInvalidate = true
                }

                ensureStorageDirLocked()
                if (endpointChanged) {
                    deleteSecretFileLocked()
                }

                when {
                    newApiKey == null -> Unit
                    newApiKey.isBlank() -> deleteSecretFileLocked()
                    else -> {
                        val trimmedKey = newApiKey.trim()
                        val aad = endpointId.toByteArray(Charsets.UTF_8)
                        val encrypted = cipher.encrypt(trimmedKey.toByteArray(Charsets.UTF_8), aad)
                        writeBytesAtomicallyLocked(secretFile, encrypted)
                    }
                }

                val hasSecret = secretFile.exists() && secretFile.length() > IV_LENGTH_BYTES + 16
                val effectiveEnabled = enabled && hasSecret && endpointId == DeepSeekClassifierClient.ENDPOINT_ID
                val metaJson = JSONObject().apply {
                    put("enabled", effectiveEnabled)
                    put("model", cleanModel)
                    put("endpointId", endpointId)
                }
                writeBytesAtomicallyLocked(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))

                if (effectiveEnabled) {
                    runtimeForceDisabled = false
                } else {
                    runtimeForceDisabled = true
                    if (!shouldInvalidate) {
                        generation.incrementAndGet()
                        shouldInvalidate = true
                    }
                }

                CloudAiSettings(
                    enabled = effectiveEnabled,
                    model = cleanModel,
                    hasApiKey = hasSecret && endpointId == DeepSeekClassifierClient.ENDPOINT_ID,
                    endpointId = endpointId
                )
            }
        } finally {
            if (shouldInvalidate) {
                notifyListenersOnly()
            }
        }
    }

    @Throws(IOException::class)
    fun clearApiKeyAndDisable(): CloudAiSettings {
        try {
            return synchronized(lock) {
                runtimeForceDisabled = true
                generation.incrementAndGet()
                val secretDeleteError = runCatching { deleteSecretFileLocked() }.exceptionOrNull()
                val prev = readMetaLocked()
                ensureStorageDirLocked()
                val metaJson = JSONObject().apply {
                    put("enabled", false)
                    put("model", prev.model)
                    put("endpointId", DeepSeekClassifierClient.ENDPOINT_ID)
                }
                writeBytesAtomicallyLocked(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))
                if (secretDeleteError != null) {
                    throw (secretDeleteError as? IOException
                        ?: IOException("Failed to delete cloud AI secret file", secretDeleteError))
                }
                CloudAiSettings(
                    enabled = false,
                    model = prev.model,
                    hasApiKey = false,
                    endpointId = DeepSeekClassifierClient.ENDPOINT_ID
                )
            }
        } finally {
            notifyListenersOnly()
        }
    }

    /**
     * MUST be called BEFORE starting a ledger backup restore.
     * - Atomically sets the in-process fail-closed gate ([runtimeForceDisabled]), bumps generation,
     *   and attempts to persist `enabled=false` under the SAME [lock].
     * - Even if persisting throws [IOException], listeners are still notified after releasing [lock]
     *   to abort any in-flight HTTP call, the in-process fail-closed gate blocks subsequent requests
     *   under the new generation, and [IOException] propagates so the caller MUST abort restore.
     */
    @Throws(IOException::class)
    fun disableBeforeRestoreOrThrow() {
        try {
            synchronized(lock) {
                runtimeForceDisabled = true
                generation.incrementAndGet()
                val prev = readMetaLocked()
                ensureStorageDirLocked()
                val metaJson = JSONObject().apply {
                    put("enabled", false)
                    put("model", prev.model)
                    put("endpointId", prev.endpointId)
                }
                writeBytesAtomicallyLocked(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))
            }
        } finally {
            notifyListenersOnly()
        }
    }

    fun loadApiKeyForEndpoint(expectedEndpointId: String = DeepSeekClassifierClient.ENDPOINT_ID): String? =
        synchronized(lock) {
            if (runtimeForceDisabled) return@synchronized null
            val meta = readMetaLocked()
            if (!meta.enabled || meta.endpointId != expectedEndpointId) return@synchronized null
            if (!secretFile.exists()) return@synchronized null
            val raw = runCatching { secretFile.readBytes() }.getOrNull() ?: return@synchronized null
            val plain = runCatching {
                cipher.decrypt(raw, expectedEndpointId.toByteArray(Charsets.UTF_8))
            }.getOrNull() ?: return@synchronized null
            val key = String(plain, Charsets.UTF_8).trim()
            plain.fill(0)
            key.ifBlank { null }
        }

    private data class StoredMeta(
        val enabled: Boolean,
        val model: String,
        val endpointId: String
    )

    private fun readMetaLocked(): StoredMeta {
        if (!metaFile.exists()) {
            return StoredMeta(
                enabled = false,
                model = DeepSeekClassifierClient.DEFAULT_MODEL,
                endpointId = DeepSeekClassifierClient.ENDPOINT_ID
            )
        }
        return runCatching {
            val obj = JSONObject(metaFile.readText(Charsets.UTF_8))
            val rawModel = obj.optString("model", DeepSeekClassifierClient.DEFAULT_MODEL).trim()
            val safeModel = if (DeepSeekClassifierClient.isValidModelName(rawModel)) {
                rawModel
            } else {
                DeepSeekClassifierClient.DEFAULT_MODEL
            }
            val ep = obj.optString("endpointId", DeepSeekClassifierClient.ENDPOINT_ID).trim()
                .ifBlank { DeepSeekClassifierClient.ENDPOINT_ID }
            StoredMeta(
                enabled = obj.optBoolean("enabled", false),
                model = safeModel,
                endpointId = ep
            )
        }.getOrElse {
            StoredMeta(
                enabled = false,
                model = DeepSeekClassifierClient.DEFAULT_MODEL,
                endpointId = DeepSeekClassifierClient.ENDPOINT_ID
            )
        }
    }

    private fun ensureStorageDirLocked() {
        if (storageDir.exists()) {
            if (!storageDir.isDirectory) {
                throw IOException("Cloud AI storage path is not a directory")
            }
        } else if (!storageDir.mkdirs()) {
            throw IOException("Failed to create cloud AI storage directory")
        }
    }

    @Throws(IOException::class)
    private fun deleteSecretFileLocked() {
        if (!secretFile.exists()) return
        val deleted = secretFileDeleter(secretFile)
        if (!deleted || secretFile.exists()) {
            throw IOException("Failed to delete cloud AI secret file")
        }
    }

    private fun writeBytesAtomicallyLocked(target: File, bytes: ByteArray) {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(target)) {
            target.writeBytes(bytes)
            runCatching { tmp.delete() }
        }
        if (!target.exists() || target.length() != bytes.size.toLong()) {
            throw IOException("Failed to verify persisted cloud AI state")
        }
    }

    companion object {
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val KEY_ALIAS = "ww_deepseek_api_key_v1"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val IV_LENGTH_BYTES = 12
        private const val SECRET_FILE_NAME = "ww_cloud_ai_secret.bin"
        private const val META_FILE_NAME = "ww_cloud_ai_meta.json"

        fun createAndroid(context: Context): SecureCloudAiStore {
            val dir = File(context.noBackupFilesDir, "cloud_ai")
            return SecureCloudAiStore(dir, AndroidKeystoreAesGcmCipher())
        }

        private class AndroidKeystoreAesGcmCipher : SecureKeyCipher {
            private fun getOrCreateKey(): SecretKey {
                val ks = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
                (ks.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
                kg.init(spec)
                return kg.generateKey()
            }

            override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
                cipher.updateAAD(aad)
                val iv = cipher.iv
                val ct = cipher.doFinal(plaintext)
                val out = ByteArray(1 + iv.size + ct.size)
                out[0] = iv.size.toByte()
                System.arraycopy(iv, 0, out, 1, iv.size)
                System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
                return out
            }

            override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
                if (ciphertextWithIv.size < 2) throw IllegalArgumentException("Corrupted ciphertext")
                val ivLen = ciphertextWithIv[0].toInt() and 0xFF
                if (ivLen != IV_LENGTH_BYTES || ciphertextWithIv.size <= 1 + ivLen + 16) {
                    throw IllegalArgumentException("Invalid IV or tag length")
                }
                val iv = ciphertextWithIv.copyOfRange(1, 1 + ivLen)
                val ct = ciphertextWithIv.copyOfRange(1 + ivLen, ciphertextWithIv.size)
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(aad)
                return cipher.doFinal(ct)
            }
        }
    }
}
