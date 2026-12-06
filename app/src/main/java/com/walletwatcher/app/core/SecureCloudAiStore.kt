package com.walletwatcher.app.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

data class CloudAiSettings(
    val enabled: Boolean = false,
    val autoGateEnabled: Boolean = false,
    val model: String = DeepSeekClassifierClient.DEFAULT_MODEL,
    val hasApiKey: Boolean = false,
    val endpointId: String = DeepSeekClassifierClient.ENDPOINT_ID,
    val creditRepaymentPolicy: CreditRepaymentPolicy = CreditRepaymentPolicy.RECORD_AS_EXPENSE,
    val autoMergeHighConfidence: Boolean = true
) {
    override fun toString(): String =
        "CloudAiSettings(enabled=$enabled, autoGateEnabled=$autoGateEnabled, model=$model, hasApiKey=$hasApiKey, endpointId=$endpointId, creditRepaymentPolicy=$creditRepaymentPolicy, autoMergeHighConfidence=$autoMergeHighConfidence)"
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
    private var runtimeAutoGateForceDisabled: Boolean = false
    private val invalidationListeners = CopyOnWriteArrayList<() -> Unit>()
    private val secretFile: File get() = File(storageDir, SECRET_FILE_NAME)
    private val metaFile: File get() = File(storageDir, META_FILE_NAME)
    private val autoGateTokenFile: File get() = File(storageDir, AUTOGATE_TOKEN_FILE_NAME)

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

    private fun currentSecretDigestLocked(): String? {
        if (!secretFile.exists() || secretFile.length() <= IV_LENGTH_BYTES + 16) return null
        val bytes = runCatching { secretFile.readBytes() }.getOrNull() ?: return null
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun readAutoGateTokenLocked(): Pair<String, String>? {
        if (!autoGateTokenFile.exists() || !autoGateTokenFile.isFile) return null
        val raw = runCatching { autoGateTokenFile.readText(Charsets.UTF_8).trim() }.getOrNull() ?: return null
        val parts = raw.split('|')
        if (parts.size != 2 || parts[0].isBlank() || parts[1].isBlank()) return null
        return parts[0] to parts[1]
    }

    private fun deleteAutoGateTokenFileLocked() {
        if (!autoGateTokenFile.exists()) return
        runCatching { autoGateTokenFile.delete() }
    }

    fun loadSettings(): CloudAiSettings = synchronized(lock) {
        val meta = readMetaLocked()
        val secretDigest = currentSecretDigestLocked()
        val hasSecret = secretDigest != null
        val endpointBound = meta.endpointId == DeepSeekClassifierClient.ENDPOINT_ID
        val effectiveEnabled = !runtimeForceDisabled && meta.enabled && hasSecret && endpointBound
        val tokenPair = readAutoGateTokenLocked()
        val autoGateTokenBound = tokenPair != null &&
            !meta.autoGateAuthId.isNullOrBlank() &&
            !meta.autoGateSecretDigest.isNullOrBlank() &&
            tokenPair.first == meta.autoGateAuthId &&
            tokenPair.second == secretDigest &&
            meta.autoGateSecretDigest == secretDigest
        val effectiveAutoGate = effectiveEnabled &&
            !runtimeAutoGateForceDisabled &&
            meta.autoGateEnabled &&
            autoGateTokenBound
        CloudAiSettings(
            enabled = effectiveEnabled,
            autoGateEnabled = effectiveAutoGate,
            model = meta.model,
            hasApiKey = hasSecret && endpointBound,
            endpointId = DeepSeekClassifierClient.ENDPOINT_ID,
            creditRepaymentPolicy = meta.creditRepaymentPolicy,
            autoMergeHighConfidence = meta.autoMergeHighConfidence
        )
    }

    /**
     * Returns the persisted, non-reusable authorization UUID ONLY when automatic pre-ledger AI
     * gatekeeping is actively authorized in-process, backed by the independent persisted token file
     * ([AUTOGATE_TOKEN_FILE_NAME]), AND cryptographically bound via SHA-256 to the exact current
     * ciphertext file on disk (surviving both partial key-rotation writes and meta .tmp write failures across restarts).
     */
    fun currentAutoGateAuthId(): String? = synchronized(lock) {
        if (runtimeForceDisabled || runtimeAutoGateForceDisabled) return@synchronized null
        val meta = readMetaLocked()
        val secretDigest = currentSecretDigestLocked() ?: return@synchronized null
        val endpointBound = meta.endpointId == DeepSeekClassifierClient.ENDPOINT_ID
        val authId = meta.autoGateAuthId?.takeIf { it.isNotBlank() }
        val tokenPair = readAutoGateTokenLocked()
        val tokenBound = tokenPair != null &&
            authId != null &&
            !meta.autoGateSecretDigest.isNullOrBlank() &&
            tokenPair.first == authId &&
            tokenPair.second == secretDigest &&
            meta.autoGateSecretDigest == secretDigest
        if (meta.enabled && meta.autoGateEnabled && endpointBound && tokenBound) {
            authId
        } else {
            null
        }
    }

    fun loadCreditRepaymentPolicy(): CreditRepaymentPolicy = synchronized(lock) {
        readMetaLocked().creditRepaymentPolicy
    }

    fun loadAutoMergeHighConfidence(): Boolean = synchronized(lock) {
        readMetaLocked().autoMergeHighConfidence
    }

    fun saveSettings(
        enabled: Boolean,
        model: String,
        newApiKey: String?,
        endpointId: String = DeepSeekClassifierClient.ENDPOINT_ID,
        autoGateEnabled: Boolean? = null,
        creditRepaymentPolicy: CreditRepaymentPolicy? = null,
        autoMergeHighConfidence: Boolean? = null
    ): CloudAiSettings {
        var shouldInvalidate = false
        try {
            return synchronized(lock) {
                val cleanModel = model.trim().ifBlank { DeepSeekClassifierClient.DEFAULT_MODEL }
                require(DeepSeekClassifierClient.isValidModelName(cleanModel)) { "INVALID_MODEL" }
                val prevMeta = readMetaLocked()
                val prevSecretDigest = currentSecretDigestLocked()
                val prevTokenPair = readAutoGateTokenLocked()
                val prevAutoGateValid = !runtimeForceDisabled &&
                    !runtimeAutoGateForceDisabled &&
                    prevMeta.enabled &&
                    prevMeta.autoGateEnabled &&
                    prevMeta.endpointId == DeepSeekClassifierClient.ENDPOINT_ID &&
                    prevSecretDigest != null &&
                    prevTokenPair != null &&
                    !prevMeta.autoGateAuthId.isNullOrBlank() &&
                    prevTokenPair.first == prevMeta.autoGateAuthId &&
                    prevTokenPair.second == prevSecretDigest &&
                    prevMeta.autoGateSecretDigest == prevSecretDigest

                // Never implicitly revive auto-gate from stale meta when the previous triple binding is invalid.
                val targetAutoGate = autoGateEnabled ?: prevAutoGateValid
                val targetRepaymentPolicy = creditRepaymentPolicy ?: prevMeta.creditRepaymentPolicy
                val targetAutoMerge = autoMergeHighConfidence ?: prevMeta.autoMergeHighConfidence
                val endpointChanged = prevMeta.endpointId != endpointId
                val clearingKey = newApiKey != null && newApiKey.isBlank()
                val keyReplaced = newApiKey != null && newApiKey.isNotBlank()
                val autoGateChanged = prevAutoGateValid != targetAutoGate
                if (!enabled || endpointChanged || clearingKey) {
                    runtimeForceDisabled = true
                    runtimeAutoGateForceDisabled = true
                    generation.incrementAndGet()
                    shouldInvalidate = true
                    deleteAutoGateTokenFileLocked()
                } else if ((prevAutoGateValid || prevMeta.autoGateEnabled) && (!targetAutoGate || keyReplaced)) {
                    // Mark invalidation BEFORE unlinking token so even an unexpected delete failure still notifies listeners.
                    runtimeAutoGateForceDisabled = true
                    generation.incrementAndGet()
                    shouldInvalidate = true
                    deleteAutoGateTokenFileLocked()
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

                val currentSecretDigest = currentSecretDigestLocked()
                val hasSecret = currentSecretDigest != null
                val effectiveEnabled = enabled && hasSecret && endpointId == DeepSeekClassifierClient.ENDPOINT_ID
                val effectiveAutoGate = effectiveEnabled && targetAutoGate
                // Reuse previous UUID ONLY when the previous triple binding (meta + token + secret digest) was valid
                // and neither endpoint nor key changed; otherwise ALWAYS mint a brand-new UUID on explicit re-enable.
                val canReusePrevAuthId = prevAutoGateValid &&
                    !endpointChanged &&
                    !keyReplaced &&
                    prevSecretDigest == currentSecretDigest
                val nextAutoGateAuthId = when {
                    !effectiveAutoGate -> null
                    canReusePrevAuthId -> prevMeta.autoGateAuthId
                    else -> UUID.randomUUID().toString()
                }
                val nextAutoGateSecretDigest = if (effectiveAutoGate) currentSecretDigest else null
                val metaJson = JSONObject().apply {
                    put("enabled", effectiveEnabled)
                    put("autoGateEnabled", effectiveAutoGate)
                    put("autoGateAuthId", nextAutoGateAuthId ?: JSONObject.NULL)
                    put("autoGateSecretDigest", nextAutoGateSecretDigest ?: JSONObject.NULL)
                    put("model", cleanModel)
                    put("endpointId", endpointId)
                    put("creditRepaymentPolicy", targetRepaymentPolicy.name)
                    put("autoMergeHighConfidence", targetAutoMerge)
                }
                writeBytesAtomicallyLocked(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))

                if (effectiveAutoGate && nextAutoGateAuthId != null && nextAutoGateSecretDigest != null) {
                    writeBytesAtomicallyLocked(
                        autoGateTokenFile,
                        "$nextAutoGateAuthId|$nextAutoGateSecretDigest".toByteArray(Charsets.UTF_8)
                    )
                } else {
                    deleteAutoGateTokenFileLocked()
                }

                if (effectiveEnabled) {
                    runtimeForceDisabled = false
                    runtimeAutoGateForceDisabled = !effectiveAutoGate
                    if (!shouldInvalidate && (autoGateChanged || prevMeta.autoGateAuthId != nextAutoGateAuthId)) {
                        generation.incrementAndGet()
                        shouldInvalidate = true
                    }
                } else {
                    runtimeForceDisabled = true
                    runtimeAutoGateForceDisabled = true
                    if (!shouldInvalidate) {
                        generation.incrementAndGet()
                        shouldInvalidate = true
                    }
                }

                CloudAiSettings(
                    enabled = effectiveEnabled,
                    autoGateEnabled = effectiveAutoGate,
                    model = cleanModel,
                    hasApiKey = hasSecret && endpointId == DeepSeekClassifierClient.ENDPOINT_ID,
                    endpointId = endpointId,
                    creditRepaymentPolicy = targetRepaymentPolicy,
                    autoMergeHighConfidence = targetAutoMerge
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
                runtimeAutoGateForceDisabled = true
                deleteAutoGateTokenFileLocked()
                generation.incrementAndGet()
                val secretDeleteError = runCatching { deleteSecretFileLocked() }.exceptionOrNull()
                val prev = readMetaLocked()
                ensureStorageDirLocked()
                val metaJson = JSONObject().apply {
                    put("enabled", false)
                    put("autoGateEnabled", false)
                    put("autoGateAuthId", JSONObject.NULL)
                    put("autoGateSecretDigest", JSONObject.NULL)
                    put("model", prev.model)
                    put("endpointId", DeepSeekClassifierClient.ENDPOINT_ID)
                    put("creditRepaymentPolicy", prev.creditRepaymentPolicy.name)
                    put("autoMergeHighConfidence", prev.autoMergeHighConfidence)
                }
                writeBytesAtomicallyLocked(metaFile, metaJson.toString().toByteArray(Charsets.UTF_8))
                if (secretDeleteError != null) {
                    throw (secretDeleteError as? IOException
                        ?: IOException("Failed to delete cloud AI secret file", secretDeleteError))
                }
                CloudAiSettings(
                    enabled = false,
                    autoGateEnabled = false,
                    model = prev.model,
                    hasApiKey = false,
                    endpointId = DeepSeekClassifierClient.ENDPOINT_ID,
                    creditRepaymentPolicy = prev.creditRepaymentPolicy,
                    autoMergeHighConfidence = prev.autoMergeHighConfidence
                )
            }
        } finally {
            notifyListenersOnly()
        }
    }

    /**
     * MUST be called BEFORE starting a ledger backup restore.
     * - Atomically sets the in-process fail-closed gate ([runtimeForceDisabled]), bumps generation,
     *   and attempts to persist `enabled=false` + `autoGateEnabled=false` under the SAME [lock].
     * - Even if persisting throws [IOException], listeners are still notified after releasing [lock]
     *   to abort any in-flight HTTP call, the in-process fail-closed gate blocks subsequent requests
     *   under the new generation, and [IOException] propagates so the caller MUST abort restore.
     */
    @Throws(IOException::class)
    fun disableBeforeRestoreOrThrow() {
        try {
            synchronized(lock) {
                runtimeForceDisabled = true
                runtimeAutoGateForceDisabled = true
                deleteAutoGateTokenFileLocked()
                generation.incrementAndGet()
                val prev = readMetaLocked()
                ensureStorageDirLocked()
                val metaJson = JSONObject().apply {
                    put("enabled", false)
                    put("autoGateEnabled", false)
                    put("autoGateAuthId", JSONObject.NULL)
                    put("autoGateSecretDigest", JSONObject.NULL)
                    put("model", prev.model)
                    put("endpointId", prev.endpointId)
                    put("creditRepaymentPolicy", prev.creditRepaymentPolicy.name)
                    put("autoMergeHighConfidence", prev.autoMergeHighConfidence)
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
        val autoGateEnabled: Boolean,
        val autoGateAuthId: String?,
        val autoGateSecretDigest: String?,
        val model: String,
        val endpointId: String,
        val creditRepaymentPolicy: CreditRepaymentPolicy,
        val autoMergeHighConfidence: Boolean
    )

    private fun readMetaLocked(): StoredMeta {
        if (!metaFile.exists()) {
            return StoredMeta(
                enabled = false,
                autoGateEnabled = false,
                autoGateAuthId = null,
                autoGateSecretDigest = null,
                model = DeepSeekClassifierClient.DEFAULT_MODEL,
                endpointId = DeepSeekClassifierClient.ENDPOINT_ID,
                creditRepaymentPolicy = CreditRepaymentPolicy.RECORD_AS_EXPENSE,
                autoMergeHighConfidence = true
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
            val policy = runCatching {
                CreditRepaymentPolicy.valueOf(
                    obj.optString("creditRepaymentPolicy", CreditRepaymentPolicy.RECORD_AS_EXPENSE.name)
                )
            }.getOrDefault(CreditRepaymentPolicy.RECORD_AS_EXPENSE)
            val authId = if (obj.isNull("autoGateAuthId") || !obj.has("autoGateAuthId")) {
                null
            } else {
                obj.optString("autoGateAuthId", "").trim().ifBlank { null }
            }
            val secretDigest = if (obj.isNull("autoGateSecretDigest") || !obj.has("autoGateSecretDigest")) {
                null
            } else {
                obj.optString("autoGateSecretDigest", "").trim().ifBlank { null }
            }
            StoredMeta(
                enabled = obj.optBoolean("enabled", false),
                autoGateEnabled = obj.optBoolean("autoGateEnabled", false),
                autoGateAuthId = authId,
                autoGateSecretDigest = secretDigest,
                model = safeModel,
                endpointId = ep,
                creditRepaymentPolicy = policy,
                autoMergeHighConfidence = obj.optBoolean("autoMergeHighConfidence", true)
            )
        }.getOrElse {
            StoredMeta(
                enabled = false,
                autoGateEnabled = false,
                autoGateAuthId = null,
                autoGateSecretDigest = null,
                model = DeepSeekClassifierClient.DEFAULT_MODEL,
                endpointId = DeepSeekClassifierClient.ENDPOINT_ID,
                creditRepaymentPolicy = CreditRepaymentPolicy.RECORD_AS_EXPENSE,
                autoMergeHighConfidence = true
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
        private const val AUTOGATE_TOKEN_FILE_NAME = "ww_cloud_ai_autogate.auth"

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
