package com.walletwatcher.app

import com.walletwatcher.app.core.AiClient
import com.walletwatcher.app.core.DeepSeekClassifierClient
import com.walletwatcher.app.core.DeepSeekClassifyResult
import com.walletwatcher.app.core.DeepSeekErrorCode
import com.walletwatcher.app.core.DeepSeekHttpCall
import com.walletwatcher.app.core.DeepSeekHttpResponse
import com.walletwatcher.app.core.DeepSeekHttpTransport
import com.walletwatcher.app.core.SecureCloudAiStore
import com.walletwatcher.app.core.SecureKeyCipher
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.UserProfile
import com.walletwatcher.app.core.WeChatLinkErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Pure-JVM regression tests for v0.2.0-beta.13 (100% synthetic data):
 * 1. SecureCloudAiStore AES-256-GCM no-backup encryption, endpoint AAD binding, fail-closed corruption,
 *    generation invalidation on disable/clear/restore, and throwing when pre-restore disable cannot persist.
 * 2. DeepSeekClassifierClient strict outbound boundary (rejecting notes, contact labels, amounts,
 *    fragmented phone/card digits, user real name, generic placeholders, and stale generation with 0 network calls),
 *    total wall-clock deadline abort on slow trickle responses, active cancellation abort, 3xx redirect block,
 *    32 KiB bounded response read, and direction-compatible closed-set output validation.
 * 3. AiClient.readBoundedUtf8 byte cap guard & updated WeChat link failure guidance copy.
 */
class Beta13RegressionTest {

    private class SoftwareAesGcmCipher(private val key: SecretKey) : SecureKeyCipher {
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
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
            if (ivLen != 12 || ciphertextWithIv.size <= 1 + ivLen + 16) {
                throw IllegalArgumentException("Invalid IV or tag length")
            }
            val iv = ciphertextWithIv.copyOfRange(1, 1 + ivLen)
            val ct = ciphertextWithIv.copyOfRange(1 + ivLen, ciphertextWithIv.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            cipher.updateAAD(aad)
            return cipher.doFinal(ct)
        }
    }

    private fun newSoftwareStore(dir: File): SecureCloudAiStore {
        val kg = KeyGenerator.getInstance("AES").apply { init(256) }
        val key = kg.generateKey()
        return SecureCloudAiStore(dir, SoftwareAesGcmCipher(key))
    }

    private fun simpleCall(
        statusCode: Int,
        body: ByteArray
    ): DeepSeekHttpCall = object : DeepSeekHttpCall {
        override fun execute(): DeepSeekHttpResponse = object : DeepSeekHttpResponse {
            override val statusCode: Int = statusCode
            override val bodyStream: InputStream = ByteArrayInputStream(body)
            override fun close() = Unit
        }
        override fun abort() = Unit
        override fun close() = Unit
    }

    @Test
    fun secureCloudAiStoreEncryptsKeyBindsEndpointInvalidatesAndThrowsOnPreRestoreFailure() {
        val tempDir = Files.createTempDirectory("ww_beta13_cloud_ai").toFile()
        try {
            val store = newSoftwareStore(tempDir)
            val syntheticKey = "sk-synth-test-key-0000111122223333"
            val invalidations = AtomicInteger(0)
            store.addInvalidationListener { invalidations.incrementAndGet() }

            // Default state is disabled with no key
            val init = store.loadSettings()
            assertFalse(init.enabled)
            assertFalse(init.hasApiKey)
            assertNull(store.loadApiKeyForEndpoint())

            // Save enabled with synthetic key
            val saved = store.saveSettings(
                enabled = true,
                model = "deepseek-chat",
                newApiKey = syntheticKey
            )
            assertTrue(saved.enabled)
            assertTrue(saved.hasApiKey)
            assertFalse("toString must never expose API key", saved.toString().contains(syntheticKey))

            // Disk files must never contain plaintext API key
            for (f in tempDir.listFiles().orEmpty()) {
                val content = f.readBytes().toString(Charsets.ISO_8859_1)
                assertFalse("Disk file ${f.name} must not contain plaintext key", content.contains(syntheticKey))
            }

            // Valid endpoint decrypts properly; mismatched endpoint fails closed
            assertEquals(syntheticKey, store.loadApiKeyForEndpoint(DeepSeekClassifierClient.ENDPOINT_ID))
            assertNull(store.loadApiKeyForEndpoint("other_untrusted_endpoint"))

            // Disabling before restore bumps generation, notifies listeners, and persists disabled state
            val genBeforeRestore = store.currentGeneration()
            store.disableBeforeRestoreOrThrow()
            assertTrue(store.currentGeneration() > genBeforeRestore)
            assertEquals(1, invalidations.get())
            assertFalse(store.loadSettings().enabled)
            assertNull(store.loadApiKeyForEndpoint())

            // Re-enabling without re-typing key keeps encrypted key
            val reEnabled = store.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = null)
            assertTrue(reEnabled.enabled)
            assertEquals(syntheticKey, store.loadApiKeyForEndpoint())

            // Corrupting ciphertext file fails closed cleanly
            val secretFile = File(tempDir, "ww_cloud_ai_secret.bin")
            assertTrue(secretFile.exists())
            val bytes = secretFile.readBytes()
            bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
            secretFile.writeBytes(bytes)
            assertNull("Corrupted GCM tag must fail closed", store.loadApiKeyForEndpoint())

            // Clear API key deletes secret, disables cloud mode, and triggers invalidation
            val cleared = store.clearApiKeyAndDisable()
            assertFalse(cleared.enabled)
            assertFalse(cleared.hasApiKey)
            assertFalse(secretFile.exists())
            assertEquals(2, invalidations.get())

            // Pre-restore disable MUST throw IOException when storage path cannot be persisted
            val blockingFile = File(tempDir, "not_a_directory").apply { writeText("blocker") }
            val brokenStore = newSoftwareStore(blockingFile)
            try {
                brokenStore.disableBeforeRestoreOrThrow()
                fail("Expected IOException when pre-restore disable cannot persist")
            } catch (_: IOException) {
                // expected: caller must abort restore
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun deepSeekClassifierRejectsUnsafeInputsWithZeroNetworkCallsAndValidatesOutput() {
        val profile = UserProfile(realName = "测试本人", aliases = listOf("小测"))
        val syntheticKey = "sk-synth-999988887777"
        val callCount = AtomicInteger(0)

        val failIfCalled = DeepSeekHttpTransport { _, _, _, _, _ ->
            callCount.incrementAndGet()
            throw AssertionError("Transport must not be invoked for local rejections")
        }

        // 1. Unsafe inputs (notes, contact labels, amounts, fragmented phone digits, user name, key:value) -> 0 network calls
        val unsafeInputs = listOf(
            "合成店 联系人合成甲 金额18.50",
            "合成店 138 0013 8000",
            "合成店 138-0013-8000",
            "合成咖啡 ¥18.50",
            "合成咖啡 12.00元",
            "合成店 备注午饭",
            "商户：合成店",
            "合成店，买咖啡",
            "测试本人小店",
            "小测商店",
            "合成店123456",
            "非常长的一段自由文本描述超过了二十四个字符的商户标签限制"
        )
        for (bad in unsafeInputs) {
            val res = DeepSeekClassifierClient.classifySingleInternal(
                syntheticKey, "deepseek-chat", bad, TxDirection.EXPENSE, profile, failIfCalled
            )
            assertEquals(
                "Expected UNSAFE_MERCHANT_INPUT for [$bad]",
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.UNSAFE_MERCHANT_INPUT),
                res
            )
        }

        // Generic placeholders, unsupported direction, invalid model -> 0 network calls
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.GENERIC_MERCHANT),
            DeepSeekClassifierClient.classifySingleInternal(syntheticKey, "deepseek-chat", "未知商户", TxDirection.EXPENSE, profile, failIfCalled)
        )
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.GENERIC_MERCHANT),
            DeepSeekClassifierClient.classifySingleInternal(syntheticKey, "deepseek-chat", "微信支付", TxDirection.EXPENSE, profile, failIfCalled)
        )
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.UNSUPPORTED_DIRECTION),
            DeepSeekClassifierClient.classifySingleInternal(syntheticKey, "deepseek-chat", "合成咖啡馆", TxDirection.INTERNAL_TRANSFER, profile, failIfCalled)
        )
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.INVALID_MODEL),
            DeepSeekClassifierClient.classifySingleInternal(syntheticKey, "bad model/../evil", "合成咖啡馆", TxDirection.EXPENSE, profile, failIfCalled)
        )

        // Stale generation / unconfirmed store state -> 0 network calls
        val tempDir = Files.createTempDirectory("ww_beta13_gen").toFile()
        try {
            val store = newSoftwareStore(tempDir)
            store.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = syntheticKey)
            val oldGen = store.currentGeneration()
            store.saveSettings(enabled = false, model = "deepseek-chat", newApiKey = null)
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED),
                DeepSeekClassifierClient.classifyConfirmedSingle(store, oldGen, "合成咖啡馆", TxDirection.EXPENSE, profile)
            )
        } finally {
            tempDir.deleteRecursively()
        }
        assertEquals("No local rejection may ever hit network transport", 0, callCount.get())

        // 2. Valid pure merchant label -> fixed official endpoint, minimal JSON without amount
        val capturedEndpoints = mutableListOf<String>()
        val capturedBodies = mutableListOf<String>()
        val okTransport = DeepSeekHttpTransport { endpointUrl, _, bodyJson, _, _ ->
            callCount.incrementAndGet()
            capturedEndpoints.add(endpointUrl)
            capturedBodies.add(bodyJson)
            val resp = """{"choices":[{"message":{"content":"{\"category\":\"娱乐订阅\"}"}}]}"""
            simpleCall(200, resp.toByteArray(Charsets.UTF_8))
        }
        val okRes = DeepSeekClassifierClient.classifySingleInternal(
            syntheticKey, "deepseek-chat", "合成游乐网络科技有限公司", TxDirection.EXPENSE, profile, okTransport
        )
        assertEquals(DeepSeekClassifyResult.Success("娱乐订阅"), okRes)
        assertEquals(1, callCount.get())
        assertEquals(DeepSeekClassifierClient.OFFICIAL_ENDPOINT_URL, capturedEndpoints.single())
        assertFalse(capturedBodies.single().contains("amount"))

        // 3. 3xx redirect blocked, >32 KiB rejected, direction-mismatched output rejected
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.REDIRECT_BLOCKED, 302),
            DeepSeekClassifierClient.classifySingleInternal(
                syntheticKey, "deepseek-chat", "合成游乐网络科技有限公司", TxDirection.EXPENSE, profile,
                DeepSeekHttpTransport { _, _, _, _, _ -> simpleCall(302, ByteArray(0)) }
            )
        )
        val huge = ByteArray(DeepSeekClassifierClient.MAX_RESPONSE_BYTES + 1024) { 'a'.code.toByte() }
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.RESPONSE_TOO_LARGE, 200),
            DeepSeekClassifierClient.classifySingleInternal(
                syntheticKey, "deepseek-chat", "合成游乐网络科技有限公司", TxDirection.EXPENSE, profile,
                DeepSeekHttpTransport { _, _, _, _, _ -> simpleCall(200, huge) }
            )
        )
        val wrongDir = """{"choices":[{"message":{"content":"{\"category\":\"工资收入\"}"}}]}"""
        assertEquals(
            DeepSeekClassifyResult.Failure(DeepSeekErrorCode.INVALID_OUTPUT, 200),
            DeepSeekClassifierClient.classifySingleInternal(
                syntheticKey, "deepseek-chat", "合成游乐网络科技有限公司", TxDirection.EXPENSE, profile,
                DeepSeekHttpTransport { _, _, _, _, _ -> simpleCall(200, wrongDir.toByteArray(Charsets.UTF_8)) }
            )
        )
    }

    @Test
    fun deepSeekClassifierEnforcesTotalDeadlineAndActiveCancellationAbort() {
        val profile = UserProfile()
        val syntheticKey = "sk-synth-deadline-test"

        // 1. Slow trickle response aborted by total wall-clock deadline watchdog
        val trickleAborted = AtomicBoolean(false)
        val trickleEvents = java.util.Collections.synchronizedList(mutableListOf<String>())
        val trickleTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
            object : DeepSeekHttpCall {
                override fun execute(): DeepSeekHttpResponse = object : DeepSeekHttpResponse {
                    override val statusCode: Int = 200
                    override val bodyStream: InputStream = object : InputStream() {
                        override fun read(): Int {
                            if (trickleAborted.get()) throw IOException("aborted")
                            Thread.sleep(40)
                            return 'a'.code
                        }
                    }
                    override fun close() {
                        trickleEvents.add("stream_close")
                    }
                }
                override fun abort() {
                    trickleAborted.set(true)
                    trickleEvents.add("disconnect")
                }
                override fun close() {
                    trickleEvents.add("call_close")
                }
            }
        }
        val timeoutRes = DeepSeekClassifierClient.classifySingleInternal(
            apiKey = syntheticKey,
            model = "deepseek-chat",
            merchant = "合成咖啡馆",
            direction = TxDirection.EXPENSE,
            profile = profile,
            transport = trickleTransport,
            totalTimeoutMs = 120L
        )
        assertEquals(DeepSeekClassifyResult.Failure(DeepSeekErrorCode.TIMEOUT, 200), timeoutRes)
        assertTrue("Watchdog must invoke call.abort()", trickleAborted.get())
        val firstDisconnect = trickleEvents.indexOf("disconnect")
        val firstClose = trickleEvents.indexOf("stream_close")
        assertTrue("Disconnect must occur before stream close on abort", firstDisconnect in 0 until firstClose)

        // 2. Active cancellation (e.g. user disables switch / activity destroy / restore) aborts blocked read promptly
        val enteredRead = CountDownLatch(1)
        val releaseRead = CountDownLatch(1)
        val cancelAborted = AtomicBoolean(false)
        val abortHandleRef = AtomicReference<(() -> Unit)?>(null)
        val blockedTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
            object : DeepSeekHttpCall {
                override fun execute(): DeepSeekHttpResponse = object : DeepSeekHttpResponse {
                    override val statusCode: Int = 200
                    override val bodyStream: InputStream = object : InputStream() {
                        override fun read(): Int {
                            enteredRead.countDown()
                            releaseRead.await(5, TimeUnit.SECONDS)
                            throw IOException("socket closed on abort")
                        }
                    }
                    override fun close() = Unit
                }
                override fun abort() {
                    cancelAborted.set(true)
                    releaseRead.countDown()
                }
                override fun close() = Unit
            }
        }

        val executor = Executors.newSingleThreadExecutor()
        try {
            val future = executor.submit<DeepSeekClassifyResult> {
                DeepSeekClassifierClient.classifySingleInternal(
                    apiKey = syntheticKey,
                    model = "deepseek-chat",
                    merchant = "合成咖啡馆",
                    direction = TxDirection.EXPENSE,
                    profile = profile,
                    transport = blockedTransport,
                    totalTimeoutMs = 5_000L,
                    onAbortHandle = { fn -> abortHandleRef.set(fn) }
                )
            }
            assertTrue("Worker must enter blocked read", enteredRead.await(3, TimeUnit.SECONDS))
            abortHandleRef.get()?.invoke()
            val cancelRes = future.get(3, TimeUnit.SECONDS)
            assertEquals(DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED, 200), cancelRes)
            assertTrue(cancelAborted.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun aiClientBoundedReadAndWeChatFailureGuidanceCopyAreEnforced() {
        val small = ByteArrayInputStream("hello".toByteArray(Charsets.UTF_8))
        assertEquals("hello", AiClient.readBoundedUtf8(small, 16))

        val oversized = ByteArrayInputStream(ByteArray(128) { 'x'.code.toByte() })
        try {
            AiClient.readBoundedUtf8(oversized, 64)
            fail("Expected IOException when exceeding byte limit")
        } catch (_: IOException) {
            // expected
        }

        val checkedCodes = listOf(
            WeChatLinkErrorCode.REDIRECT_BLOCKED,
            WeChatLinkErrorCode.HTTP_ERROR,
            WeChatLinkErrorCode.HTML_OR_JSON_REJECTED
        )
        for (code in checkedCodes) {
            assertFalse("Message must not tell user to re-open stale URL: ${code.userMessage}", code.userMessage.contains("打开原链接"))
            assertTrue("Message must guide back to WeChat first browser selection: ${code.userMessage}", code.userMessage.contains("返回微信"))
        }
    }

    @Test
    fun requestCoordinatorPreservesOwnershipAndCategoryEditPreservesNeedsReview() {
        // 1. Per-request Job + abort ownership & non-blocking UI detach with latch-pinned interleaving:
        //    - Thread 1 detaches A, pauses before cancelling A's job/abort
        //    - Main thread starts B and registers B's job + abort
        //    - Thread 1 finishes cancelling A's detached job + blocking abort -> B's job and abort MUST stay intact
        val coordinator = com.walletwatcher.app.core.AiClassifyRequestCoordinator()
        val abortedA = AtomicBoolean(false)
        val abortedB = AtomicBoolean(false)
        val blockAbortLatch = CountDownLatch(1)
        val aDetachedLatch = CountDownLatch(1)
        val bRegisteredLatch = CountDownLatch(1)

        val jobA = kotlinx.coroutines.Job()
        val jobB = kotlinx.coroutines.Job()

        val (tokenA, prev0) = coordinator.startNewRequest()
        assertNull(prev0)
        coordinator.registerJob(tokenA, jobA)
        coordinator.registerAbort(tokenA) {
            blockAbortLatch.await(5, TimeUnit.SECONDS)
            abortedA.set(true)
        }

        val bg = Executors.newSingleThreadExecutor()
        try {
            val cancelFuture = bg.submit {
                val detachedA = coordinator.detachActiveForCancel()
                aDetachedLatch.countDown()
                assertTrue(bRegisteredLatch.await(3, TimeUnit.SECONDS))
                detachedA?.job?.cancel()
                detachedA?.abortFn?.invoke()
            }

            assertTrue(aDetachedLatch.await(3, TimeUnit.SECONDS))

            // Start B after A was detached; verify startNewRequest is non-blocking
            val startNs = System.nanoTime()
            val (tokenB, prevForB) = coordinator.startNewRequest()
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
            assertTrue("startNewRequest must not block caller thread (elapsed=${elapsedMs}ms)", elapsedMs < 500L)
            assertNull(prevForB)
            coordinator.registerJob(tokenB, jobB)
            coordinator.registerAbort(tokenB) { abortedB.set(true) }

            // Release Thread 1 to finish cancelling A's detached job & blocking abort
            blockAbortLatch.countDown()
            bRegisteredLatch.countDown()
            cancelFuture.get(3, TimeUnit.SECONDS)

            assertTrue("A's job must be cancelled", jobA.isCancelled)
            assertTrue("A's abort must have fired", abortedA.get())
            assertTrue("B's job must remain active after A's delayed cancel", jobB.isActive && !jobB.isCancelled)
            assertFalse("B's token must not be cancelled", tokenB.isCancelled())
            assertFalse("B's abort must not have fired", abortedB.get())

            // A's finally runs AFTER B registered -> must NOT clear B's handle
            coordinator.finishToken(tokenA)

            // Now detaching active request for cancel MUST cancel B's job and fire B's abort
            val detachedB = coordinator.detachActiveForCancel()
            assertTrue(detachedB != null)
            detachedB!!.job?.cancel()
            detachedB.abortFn?.invoke()
            assertTrue("B's job must be cancelled when B is cancelled", jobB.isCancelled)
            assertTrue("B's abort must fire when B is cancelled", abortedB.get())
        } finally {
            bg.shutdownNow()
        }

        // 1b. Pre-restore disable window guarantees zero network transmission for both old and new generations
        val restoreDir = Files.createTempDirectory("ww_beta13_restore_win").toFile()
        try {
            val restoreStore = newSoftwareStore(restoreDir)
            restoreStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-restore-win")
            val oldGen = restoreStore.currentGeneration()
            restoreStore.disableBeforeRestoreOrThrow()
            val newGen = restoreStore.currentGeneration()
            assertTrue(newGen > oldGen)
            assertFalse(restoreStore.loadSettings().enabled)
            assertNull(restoreStore.loadApiKeyForEndpoint())
            val zeroTransportCalls = AtomicInteger(0)
            val failTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
                zeroTransportCalls.incrementAndGet()
                throw AssertionError("No network call allowed during/after pre-restore disable")
            }
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED),
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(restoreStore, oldGen, "合成咖啡馆", TxDirection.EXPENSE, UserProfile(), failTransport)
            )
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.DISABLED),
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(restoreStore, newGen, "合成咖啡馆", TxDirection.EXPENSE, UserProfile(), failTransport)
            )
            assertEquals(0, zeroTransportCalls.get())
        } finally {
            restoreDir.deleteRecursively()
        }

        // 1c. Pre-restore disable write failure (e.g. meta tmp file is a directory) MUST still:
        //     (a) throw IOException to abort restore,
        //     (b) notify listeners to actively abort an in-flight blocked HTTP request, and
        //     (c) fail-closed in-process so loadSettings/loadApiKey & new-generation requests make 0 network calls.
        val failWriteDir = Files.createTempDirectory("ww_beta13_restore_failwrite").toFile()
        val failExec = Executors.newSingleThreadExecutor()
        try {
            val failStore = newSoftwareStore(failWriteDir)
            failStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-fail-write-key")
            assertTrue(failStore.loadSettings().enabled)
            assertEquals("sk-synth-fail-write-key", failStore.loadApiKeyForEndpoint())

            val reqCoord = com.walletwatcher.app.core.AiClassifyRequestCoordinator()
            val invalidationCount = AtomicInteger(0)
            val inFlightBlocked = CountDownLatch(1)
            val inFlightAborted = CountDownLatch(1)
            val inFlightAbortCalled = AtomicBoolean(false)

            failStore.addInvalidationListener {
                invalidationCount.incrementAndGet()
                val detached = reqCoord.detachActiveForCancel()
                detached?.job?.cancel()
                detached?.abortFn?.invoke()
            }

            val oldGen = failStore.currentGeneration()
            val (oldToken, _) = reqCoord.startNewRequest()
            val blockingTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
                object : DeepSeekHttpCall {
                    override fun execute(): DeepSeekHttpResponse = object : DeepSeekHttpResponse {
                        override val statusCode: Int = 200
                        override val bodyStream: InputStream = object : InputStream() {
                            override fun read(): Int {
                                inFlightBlocked.countDown()
                                inFlightAborted.await(5, TimeUnit.SECONDS)
                                throw IOException("aborted by pre-restore invalidation")
                            }
                        }
                        override fun close() = Unit
                    }
                    override fun abort() {
                        inFlightAbortCalled.set(true)
                        inFlightAborted.countDown()
                    }
                    override fun close() = Unit
                }
            }

            val inFlightFuture = failExec.submit<DeepSeekClassifyResult> {
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(
                    store = failStore,
                    expectedGeneration = oldGen,
                    confirmedMerchantLabel = "合成咖啡馆",
                    direction = TxDirection.EXPENSE,
                    profile = UserProfile(),
                    transport = blockingTransport,
                    isCancelled = { oldToken.isCancelled() },
                    onAbortHandle = { abortFn -> reqCoord.registerAbort(oldToken, abortFn) }
                )
            }
            assertTrue("In-flight request should enter blocking read", inFlightBlocked.await(3, TimeUnit.SECONDS))

            // Inject metadata tmp-file write failure while on-disk meta still has enabled=true
            val tmpBlockerDir = File(failWriteDir, "ww_cloud_ai_meta.json.tmp")
            assertTrue(tmpBlockerDir.mkdirs())

            try {
                failStore.disableBeforeRestoreOrThrow()
                fail("Expected IOException when meta tmp file cannot be written")
            } catch (_: IOException) {
                // expected: caller must abort restore
            }

            assertTrue("Invalidation listener must still fire on write failure", invalidationCount.get() >= 1)
            assertTrue("In-flight blocked HTTP request must receive active abort", inFlightAborted.await(3, TimeUnit.SECONDS))
            assertTrue("In-flight abort handle must have been invoked", inFlightAbortCalled.get())
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.CANCELLED, 200),
                inFlightFuture.get(3, TimeUnit.SECONDS)
            )

            // In-process fail-closed gate must override stale on-disk enabled=true
            val newGen = failStore.currentGeneration()
            assertTrue("Generation must advance even when persistence fails", newGen > oldGen)
            assertFalse("loadSettings must fail closed after write failure", failStore.loadSettings().enabled)
            assertNull("loadApiKeyForEndpoint must fail closed after write failure", failStore.loadApiKeyForEndpoint())

            val postFailCalls = AtomicInteger(0)
            val mustNotCallTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
                postFailCalls.incrementAndGet()
                throw AssertionError("New generation must not transmit after failed pre-restore disable")
            }
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.DISABLED),
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(
                    store = failStore,
                    expectedGeneration = newGen,
                    confirmedMerchantLabel = "合成咖啡馆",
                    direction = TxDirection.EXPENSE,
                    profile = UserProfile(),
                    transport = mustNotCallTransport
                )
            )
            assertEquals("New generation must make 0 network calls", 0, postFailCalls.get())
        } finally {
            failExec.shutdownNow()
            failWriteDir.deleteRecursively()
        }

        // 1d. Clear API key entry under the same meta .tmp directory write fault MUST:
        //     (a) report failure (IOException caught via runCatching, never falsely claiming success),
        //     (b) still notify listeners to abort in-flight request & bump generation, and
        //     (c) fail-closed in-process with actual refreshed status enabled=false, hasApiKey=false, and 0 network calls.
        val clearFailDir = Files.createTempDirectory("ww_beta13_clear_failwrite").toFile()
        try {
            val clearStore = newSoftwareStore(clearFailDir)
            clearStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-clear-fail-key")
            assertTrue(clearStore.loadSettings().enabled)
            assertTrue(clearStore.loadSettings().hasApiKey)

            val clearInvalidations = AtomicInteger(0)
            clearStore.addInvalidationListener { clearInvalidations.incrementAndGet() }
            val genBeforeClear = clearStore.currentGeneration()

            val clearTmpBlocker = File(clearFailDir, "ww_cloud_ai_meta.json.tmp")
            assertTrue(clearTmpBlocker.mkdirs())

            val clearResult = runCatching { clearStore.clearApiKeyAndDisable() }
            assertTrue("clearApiKeyAndDisable must report failure when meta .tmp write fails", clearResult.isFailure)
            assertTrue("Expected IOException on meta .tmp write failure", clearResult.exceptionOrNull() is IOException)
            assertEquals("Invalidation listener must still fire on clear write failure", 1, clearInvalidations.get())

            val genAfterClear = clearStore.currentGeneration()
            assertTrue("Generation must advance on clear write failure", genAfterClear > genBeforeClear)

            val actualAfterFail = clearStore.loadSettings()
            assertFalse("Refreshed actual state must show enabled=false", actualAfterFail.enabled)
            assertFalse("Refreshed actual state must show hasApiKey=false after secret deletion", actualAfterFail.hasApiKey)
            assertNull("loadApiKeyForEndpoint must return null after clear write failure", clearStore.loadApiKeyForEndpoint())

            val clearFailCalls = AtomicInteger(0)
            val failTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
                clearFailCalls.incrementAndGet()
                throw AssertionError("Must not transmit after clear write failure")
            }
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.DISABLED),
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(
                    store = clearStore,
                    expectedGeneration = genAfterClear,
                    confirmedMerchantLabel = "合成咖啡馆",
                    direction = TxDirection.EXPENSE,
                    profile = UserProfile(),
                    transport = failTransport
                )
            )
            assertEquals(0, clearFailCalls.get())
        } finally {
            clearFailDir.deleteRecursively()
        }

        // 1e. Secret deletion failure while old valid ciphertext remains on disk and meta succeeds MUST:
        //     propagate IOException (never falsely report cleared), keep hasApiKey=true & enabled=false,
        //     notify listeners, and block transmission under the new generation.
        val stuckSecretDir = Files.createTempDirectory("ww_beta13_stuck_secret").toFile()
        try {
            val stuckKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
            val stuckStore = SecureCloudAiStore(
                storageDir = stuckSecretDir,
                cipher = SoftwareAesGcmCipher(stuckKey),
                secretFileDeleter = { false }
            )
            stuckStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-stuck-secret-key")
            assertTrue(stuckStore.loadSettings().enabled)
            assertTrue(stuckStore.loadSettings().hasApiKey)

            val stuckInvalidations = AtomicInteger(0)
            stuckStore.addInvalidationListener { stuckInvalidations.incrementAndGet() }
            val genBefore = stuckStore.currentGeneration()

            val clearRes = runCatching { stuckStore.clearApiKeyAndDisable() }
            assertTrue("clearApiKeyAndDisable must fail when secret file cannot be deleted", clearRes.isFailure)
            assertTrue("Expected IOException when secret file remains on disk", clearRes.exceptionOrNull() is IOException)
            assertEquals(1, stuckInvalidations.get())
            assertTrue(stuckStore.currentGeneration() > genBefore)

            val refreshed = stuckStore.loadSettings()
            assertFalse("Cloud AI must be disabled even if secret deletion failed", refreshed.enabled)
            assertTrue("Refreshed state must honestly report old secret still exists", refreshed.hasApiKey)
            assertNull("Runtime fail-closed gate must deny API key decryption", stuckStore.loadApiKeyForEndpoint())

            val stuckCalls = AtomicInteger(0)
            val failTransport = DeepSeekHttpTransport { _, _, _, _, _ ->
                stuckCalls.incrementAndGet()
                throw AssertionError("Must not transmit after failed secret deletion")
            }
            assertEquals(
                DeepSeekClassifyResult.Failure(DeepSeekErrorCode.DISABLED),
                DeepSeekClassifierClient.classifyConfirmedSingleInternal(
                    store = stuckStore,
                    expectedGeneration = stuckStore.currentGeneration(),
                    confirmedMerchantLabel = "合成咖啡馆",
                    direction = TxDirection.EXPENSE,
                    profile = UserProfile(),
                    transport = failTransport
                )
            )
            assertEquals(0, stuckCalls.get())
        } finally {
            stuckSecretDir.deleteRecursively()
        }

        // 2. Applying category with confirmReviewed=false must keep NEEDS_REVIEW status and relatedTxId intact
        val clock = java.util.concurrent.atomic.AtomicLong(1_700_000_000_000L)
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = com.walletwatcher.app.core.LedgerEngine(
            store = store,
            isNetworkAvailable = { false },
            dedupWindowMs = 10_000L,
            nowProvider = { clock.get() },
            forceLocalOnly = true
        )
        engine.ingestNotification(
            com.walletwatcher.app.core.RawNotification(
                appPackage = "com.chinamworld.main",
                appName = "建设银行",
                title = "动账提醒",
                content = "您尾号0060的储蓄账户12月3日20时16分支出人民币3.00元。",
                timestampMs = clock.get(),
                sourceType = "notification",
                notificationId = "n-ccb-app-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)
        clock.addAndGet(25_000L)
        engine.ingestNotification(
            com.walletwatcher.app.core.RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "建设银行",
                content = "【建设银行】您账户0060于12月3日20:16向支付宝-合成游乐网络科技有限公司支出3元,可用余额385.98元。",
                timestampMs = clock.get(),
                sourceType = "sms",
                notificationId = "n-ccb-sms-1"
            )
        )
        engine.flushExpired(forceAll = true, nowMs = clock.get() + 20_000L)

        val reviewTx = store.listTransactions(10).firstOrNull {
            it.status == com.walletwatcher.app.core.TxStatus.NEEDS_REVIEW && !it.relatedTxId.isNullOrBlank()
        }
        assertTrue("Expected a NEEDS_REVIEW tx with non-blank relatedTxId", reviewTx != null)
        val originalPartnerId = reviewTx!!.relatedTxId

        val res = engine.editTransaction(
            txId = reviewTx.id,
            expectedRevision = reviewTx.revision,
            newCategory = "娱乐订阅",
            confirmReviewed = false
        )
        assertTrue(res is com.walletwatcher.app.core.EditTransactionResult.Updated)
        val updated = store.getTransaction(reviewTx.id)!!
        assertEquals("娱乐订阅", updated.category)
        assertEquals("Applying category alone must preserve NEEDS_REVIEW", com.walletwatcher.app.core.TxStatus.NEEDS_REVIEW, updated.status)
        assertEquals("Applying category alone must preserve relatedTxId", originalPartnerId, updated.relatedTxId)
    }
}
