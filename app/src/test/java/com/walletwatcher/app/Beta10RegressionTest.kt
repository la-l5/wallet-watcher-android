package com.walletwatcher.app

import com.walletwatcher.app.core.AccessibleNode
import com.walletwatcher.app.core.AiConfig
import com.walletwatcher.app.core.AuditLogEntry
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.OfficialBillPlatform
import com.walletwatcher.app.core.ScreenBillCapture
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.WeChatBillHttpCall
import com.walletwatcher.app.core.WeChatBillHttpResponse
import com.walletwatcher.app.core.WeChatBillHttpTransport
import com.walletwatcher.app.core.WeChatBillLinkDownloader
import com.walletwatcher.app.core.WeChatLinkDownloadResult
import com.walletwatcher.app.core.WeChatLinkErrorCode
import com.walletwatcher.app.service.MismatchRebindSlot
import com.walletwatcher.app.service.TrailingScanToken
import com.walletwatcher.app.service.WalletAccessibilityService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class Beta10RegressionTest {

    private class CountingFakeNode(
        override val packageName: String?,
        override val windowId: Int,
        private val rawText: String? = null,
        private val rawDesc: String? = null,
        override val isPassword: Boolean = false,
        private val children: List<CountingFakeNode> = emptyList(),
        val readCounter: AtomicInteger = AtomicInteger(0)
    ) : AccessibleNode {
        override val text: String?
            get() {
                readCounter.incrementAndGet()
                return rawText
            }
        override val contentDescription: String?
            get() {
                readCounter.incrementAndGet()
                return rawDesc
            }
        override val childCount: Int get() = children.size
        override fun getChild(index: Int): AccessibleNode? = children.getOrNull(index)
        override fun recycleSafely() = Unit
    }

    private fun simpleTransport(
        statusCode: Int,
        body: ByteArray,
        contentLength: Long = body.size.toLong(),
        onCall: (() -> Unit)? = null
    ): WeChatBillHttpTransport = WeChatBillHttpTransport { _, _, _ ->
        object : WeChatBillHttpCall {
            override fun execute(): WeChatBillHttpResponse {
                onCall?.invoke()
                return object : WeChatBillHttpResponse {
                    override val statusCode: Int = statusCode
                    override val contentLength: Long = contentLength
                    override val bodyStream: InputStream = ByteArrayInputStream(body)
                    override fun close() = Unit
                }
            }
            override fun abort() = Unit
            override fun close() = Unit
        }
    }

    private class FakeHttpURLConnection(
        url: URL,
        private val statusProvider: (FakeHttpURLConnection) -> Int,
        private val streamProvider: (FakeHttpURLConnection) -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
        private val length: Long = -1L,
        private val failOnConnect: Boolean = false
    ) : HttpURLConnection(url) {
        val disconnected = AtomicBoolean(false)
        val disconnectLatch = CountDownLatch(1)

        override fun connect() {
            if (failOnConnect) throw IOException("simulated connect error")
        }
        override fun getResponseCode(): Int = statusProvider(this)
        override fun getContentLengthLong(): Long = length
        override fun getInputStream(): InputStream = streamProvider(this)
        override fun getErrorStream(): InputStream? = null
        override fun disconnect() {
            disconnected.set(true)
            disconnectLatch.countDown()
        }
        override fun usingProxy(): Boolean = false
    }

    @Test
    fun diagnosticBundleFoldsRepeatedEventsAuditsAndTxLines() {
        var now = 1_760_000_000_000L
        val buf = DiagnosticLogBuffer(capacity = 64, nowProvider = { now })
        repeat(12) {
            now += 1_000L
            buf.record(
                category = "A11Y",
                action = "SCAN",
                fields = mapOf(
                    "pkgBucket" to "WECHAT",
                    "stage" to "window_id_mismatch",
                    "windowBucket" to "None"
                )
            )
        }
        now += 1_000L
        buf.record(
            category = "INTENT",
            action = "WECHAT_LINK_DETECTED",
            fields = mapOf("intentAction" to "android.intent.action.SEND", "mime" to "text/plain")
        )

        val audits = (1..15).map { idx ->
            AuditLogEntry(idx.toLong(), now - idx * 1_000L, "SCREEN_DIAG", "synthetic", "synthetic")
        }
        val txSamples = buildString {
            repeat(6) { appendLine("EXPENSE RECORDED CNY 合并通知=1") }
            appendLine("EXPENSE NEEDS_REVIEW CNY 合并通知=2")
        }
        val env = DiagnosticEnvSnapshot(
            versionName = "0.2.0-beta.10",
            versionCode = 11,
            androidSdk = 34,
            manufacturer = "SyntheticOEM",
            model = "Model10",
            listenerConnected = true,
            accessibilityConnected = true,
            ignoringBatteryOpt = true,
            aiMode = AiConfig.MODE_LOCAL,
            totalActiveTx = 7,
            needsReviewTx = 1,
            ignoredTx = 0,
            lastExitReason = "无历史退出记录"
        )

        val bundle = buf.formatDiagnosticBundle(env, txSamples, audits)
        assertTrue(bundle.contains("a11yNoiseCounts:"))
        assertTrue(bundle.contains("WECHAT/window_id_mismatch/None=12"))
        assertTrue(bundle.contains("[INTENT] WECHAT_LINK_DETECTED"))
        assertTrue(bundle.contains("stageCounts: SCREEN_DIAG=15"))
        assertTrue(bundle.contains("[SCREEN_DIAG] screen_scan_diagnostic (x15)"))
        assertTrue(bundle.contains("EXPENSE RECORDED CNY 合并通知=1 (x6)"))
        assertTrue(bundle.contains("EXPENSE NEEDS_REVIEW CNY 合并通知=2"))
        assertFalse(bundle.contains("合并通知=2 (x1)"))
    }

    @Test
    fun wechatBillLinkValidatorEnforcesStrictHostPathAndQuery() {
        val validToken = "SynthTok_01-AB%2B%2F%3D"
        val validUrl = "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken"
        val parsed = WeChatBillLinkDownloader.parseAndValidateSharedText("  $validUrl  ")
        assertNotNull("Valid WeChat official bill link should pass", parsed)
        assertEquals(validUrl, parsed!!.canonicalUrl)
        assertFalse("toString must never leak token", parsed.toString().contains(validToken))

        val invalidSamples = listOf(
            "",
            "   ",
            "http://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://evil.tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn.evil.com/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://127.0.0.1/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn:443/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://user@tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken#frag",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile/?encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/DownloadFile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/%64ownloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/../userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken&extra=1",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken&encrypted=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?other=$validToken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=bad%ZZtoken",
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=${"A".repeat(513)}",
            "prefix https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$validToken",
            "https://tenpay.wechatpay.cn\\userroll\\userbilldownload\\downloadfile?encrypted=$validToken"
        )
        for (bad in invalidSamples) {
            assertNull("Must reject unsafe/malformed URL: $bad", WeChatBillLinkDownloader.parseAndValidateSharedText(bad))
        }
    }

    @Test
    fun wechatBillLinkDownloaderBlocksUnsafeResponsesAndImportsValidWeChatCsv() {
        val secretToken = "SyntheticSecretToken9988"
        val link = WeChatBillLinkDownloader.validateBillLink(
            "https://tenpay.wechatpay.cn/userroll/userbilldownload/downloadfile?encrypted=$secretToken"
        )!!

        // 1. Cancelled before request -> 0 network calls
        var calls = 0
        val cancelledRes = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            transport = simpleTransport(200, ByteArray(0)) { calls++ },
            isCancelled = { true }
        )
        assertEquals(0, calls)
        assertEquals(WeChatLinkErrorCode.CANCELLED, (cancelledRes as WeChatLinkDownloadResult.Failure).errorCode)

        // 2. Production HttpURLConnection seam: bodyless 302/403 (errorStream=null) -> API-26 safe, disconnected
        val conn302Ref = AtomicReference<FakeHttpURLConnection>()
        val seam302 = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(URL(urlStr), statusProvider = { 302 }).also { conn302Ref.set(it) }
        }
        val redirectRes = WeChatBillLinkDownloader.downloadAndParseInternal(link = link, transport = seam302)
        assertEquals(WeChatLinkErrorCode.REDIRECT_BLOCKED, (redirectRes as WeChatLinkDownloadResult.Failure).errorCode)
        assertTrue("Connection must be disconnected on 302", conn302Ref.get().disconnected.get())

        val conn403Ref = AtomicReference<FakeHttpURLConnection>()
        val seam403 = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(URL(urlStr), statusProvider = { 403 }).also { conn403Ref.set(it) }
        }
        val httpErrRes = WeChatBillLinkDownloader.downloadAndParseInternal(link = link, transport = seam403)
        assertEquals(WeChatLinkErrorCode.HTTP_ERROR, (httpErrRes as WeChatLinkDownloadResult.Failure).errorCode)
        assertTrue("Connection must be disconnected on 403", conn403Ref.get().disconnected.get())

        // 3. Connect error disconnects immediately
        val connFailRef = AtomicReference<FakeHttpURLConnection>()
        val seamFail = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(URL(urlStr), statusProvider = { 200 }, failOnConnect = true).also { connFailRef.set(it) }
        }
        val netErrRes = WeChatBillLinkDownloader.downloadAndParseInternal(link = link, transport = seamFail)
        assertEquals(WeChatLinkErrorCode.NETWORK_ERROR, (netErrRes as WeChatLinkDownloadResult.Failure).errorCode)
        assertTrue("Connection must be disconnected on connect failure", connFailRef.get().disconnected.get())

        // 4. 200 HTML login page with UTF-8 BOM & 200 JSON error payload
        val bomHtml = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            "  <!DOCTYPE html><html><body>login</body></html>".toByteArray(StandardCharsets.UTF_8)
        val htmlRes = WeChatBillLinkDownloader.downloadAndParseInternal(link = link, transport = simpleTransport(200, bomHtml))
        assertEquals(WeChatLinkErrorCode.HTML_OR_JSON_REJECTED, (htmlRes as WeChatLinkDownloadResult.Failure).errorCode)

        val jsonRes = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            transport = simpleTransport(200, """{"retcode":401,"msg":"expired"}""".toByteArray(StandardCharsets.UTF_8))
        )
        assertEquals(WeChatLinkErrorCode.HTML_OR_JSON_REJECTED, (jsonRes as WeChatLinkDownloadResult.Failure).errorCode)

        // 5. Header Content-Length early reject & unknown Content-Length streaming +1 byte reject
        val headerOverLimit = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            maxBytes = 64L,
            transport = simpleTransport(200, ByteArray(10), contentLength = 65L)
        )
        assertEquals(WeChatLinkErrorCode.SIZE_EXCEEDED, (headerOverLimit as WeChatLinkDownloadResult.Failure).errorCode)

        val streamOverLimit = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            maxBytes = 64L,
            transport = simpleTransport(200, ByteArray(65), contentLength = -1L)
        )
        assertEquals(WeChatLinkErrorCode.SIZE_EXCEEDED, (streamOverLimit as WeChatLinkDownloadResult.Failure).errorCode)

        // 6. Deadline exceeded right AFTER final EOF read must still return TIMEOUT (0 import)
        var eofClock = 1_000L
        val eofExceededRes = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            totalTimeoutMs = 500L,
            nowMonoMs = { eofClock },
            transport = WeChatBillHttpTransport { _, _, _ ->
                object : WeChatBillHttpCall {
                    override fun execute(): WeChatBillHttpResponse = object : WeChatBillHttpResponse {
                        override val statusCode: Int = 200
                        override val contentLength: Long = 3L
                        override val bodyStream: InputStream = object : InputStream() {
                            private var done = false
                            override fun read(): Int {
                                if (!done) {
                                    done = true
                                    return 'a'.code
                                }
                                // Final EOF read pushes clock past totalTimeoutMs
                                eofClock = 2_000L
                                return -1
                            }
                            override fun read(b: ByteArray, off: Int, len: Int): Int {
                                if (!done) {
                                    done = true
                                    b[off] = 'a'.code.toByte()
                                    return 1
                                }
                                eofClock = 2_000L
                                return -1
                            }
                        }
                        override fun close() = Unit
                    }
                    override fun abort() = Unit
                    override fun close() = Unit
                }
            }
        )
        assertEquals(WeChatLinkErrorCode.TIMEOUT, (eofExceededRes as WeChatLinkDownloadResult.Failure).errorCode)

        // 7. Production seam: stalled response header & stalled body read aborted immediately by caller cancel
        val headerStarted = CountDownLatch(1)
        val stalledHeaderConn = AtomicReference<FakeHttpURLConnection>()
        val stalledHeaderTransport = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(
                URL(urlStr),
                statusProvider = { c ->
                    headerStarted.countDown()
                    c.disconnectLatch.await(3, TimeUnit.SECONDS)
                    throw IOException("aborted_header")
                }
            ).also { stalledHeaderConn.set(it) }
        }
        val headerAbortRef = AtomicReference<(() -> Unit)?>(null)
        val headerResultRef = AtomicReference<WeChatLinkDownloadResult>()
        val headerThread = Thread {
            headerResultRef.set(
                WeChatBillLinkDownloader.downloadAndParseInternal(
                    link = link,
                    transport = stalledHeaderTransport,
                    totalTimeoutMs = 5_000L,
                    onAbortHandle = { headerAbortRef.set(it) }
                )
            )
        }
        headerThread.start()
        assertTrue(headerStarted.await(2, TimeUnit.SECONDS))
        headerAbortRef.get()?.invoke()
        headerThread.join(2_000L)
        assertTrue(stalledHeaderConn.get().disconnected.get())
        assertEquals(WeChatLinkErrorCode.CANCELLED, (headerResultRef.get() as WeChatLinkDownloadResult.Failure).errorCode)

        val bodyStarted = CountDownLatch(1)
        val stalledBodyConn = AtomicReference<FakeHttpURLConnection>()
        // Stream whose BOTH read() AND close() block until conn.disconnect() runs:
        // proves abort() disconnects BEFORE closing the stream (no deadlock).
        val stalledBodyTransport = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(
                URL(urlStr),
                statusProvider = { 200 },
                streamProvider = { c ->
                    object : InputStream() {
                        override fun read(): Int {
                            bodyStarted.countDown()
                            if (!c.disconnectLatch.await(3, TimeUnit.SECONDS)) {
                                throw AssertionError("read() timed out waiting for disconnect()")
                            }
                            throw IOException("aborted_body")
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
                        override fun close() {
                            if (!c.disconnectLatch.await(3, TimeUnit.SECONDS)) {
                                throw AssertionError("close() deadlocked because stream.close() ran before conn.disconnect()")
                            }
                        }
                    }
                }
            ).also { stalledBodyConn.set(it) }
        }
        val bodyAbortRef = AtomicReference<(() -> Unit)?>(null)
        val bodyResultRef = AtomicReference<WeChatLinkDownloadResult>()
        val bodyThread = Thread {
            bodyResultRef.set(
                WeChatBillLinkDownloader.downloadAndParseInternal(
                    link = link,
                    transport = stalledBodyTransport,
                    totalTimeoutMs = 5_000L,
                    onAbortHandle = { bodyAbortRef.set(it) }
                )
            )
        }
        bodyThread.start()
        assertTrue(bodyStarted.await(2, TimeUnit.SECONDS))
        bodyAbortRef.get()?.invoke()
        bodyThread.join(2_000L)
        assertFalse("Cancel thread must not hang", bodyThread.isAlive)
        assertTrue(stalledBodyConn.get().disconnected.get())
        assertEquals(WeChatLinkErrorCode.CANCELLED, (bodyResultRef.get() as WeChatLinkDownloadResult.Failure).errorCode)

        // Same close()-waits-for-disconnect stream under totalTimeoutMs watchdog (no manual cancel)
        val timeoutBodyConn = AtomicReference<FakeHttpURLConnection>()
        val timeoutBodyTransport = WeChatBillLinkDownloader.createUrlConnectionTransport { urlStr ->
            FakeHttpURLConnection(
                URL(urlStr),
                statusProvider = { 200 },
                streamProvider = { c ->
                    object : InputStream() {
                        override fun read(): Int {
                            if (!c.disconnectLatch.await(3, TimeUnit.SECONDS)) {
                                throw AssertionError("watchdog failed to disconnect blocked read()")
                            }
                            throw IOException("watchdog_aborted")
                        }
                        override fun read(b: ByteArray, off: Int, len: Int): Int = read()
                        override fun close() {
                            if (!c.disconnectLatch.await(3, TimeUnit.SECONDS)) {
                                throw AssertionError("watchdog close() deadlocked before disconnect()")
                            }
                        }
                    }
                }
            ).also { timeoutBodyConn.set(it) }
        }
        val watchdogRes = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            transport = timeoutBodyTransport,
            totalTimeoutMs = 150L
        )
        assertTrue(timeoutBodyConn.get().disconnected.get())
        assertEquals(WeChatLinkErrorCode.TIMEOUT, (watchdogRes as WeChatLinkDownloadResult.Failure).errorCode)

        // 8. Subsequent valid synthetic WeChat CSV still succeeds & imports idempotently once
        val syntheticWeChatCsv = """
            微信支付账单明细
            交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注
            2026-08-18 12:30:00,商户消费,合成便当店,午间套餐,支出,¥18.50,零钱,支付成功,420000999900001122334455,MCH99887766,/
        """.trimIndent().toByteArray(StandardCharsets.UTF_8)

        val okRes = WeChatBillLinkDownloader.downloadAndParseInternal(
            link = link,
            transport = simpleTransport(200, syntheticWeChatCsv)
        )
        assertTrue("Expected valid synthetic WeChat CSV to succeed", okRes is WeChatLinkDownloadResult.Success)
        val doc = (okRes as WeChatLinkDownloadResult.Success).document
        assertEquals(OfficialBillPlatform.WECHAT, doc.platform)

        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store, isNetworkAvailable = { false })
        val firstImport = engine.importOfficialBillDocument(doc)
        val secondImport = engine.importOfficialBillDocument(doc)
        assertEquals(1, firstImport.insertedCount)
        assertEquals(0, secondImport.insertedCount)
        assertEquals(1, secondImport.skippedDuplicateCount)

        // Verify diagnostic buffer never leaks secret token
        val diag = DiagnosticLogBuffer(capacity = 16)
        diag.record("INTENT", "WECHAT_LINK_DOWNLOAD", mapOf("outcome" to "OK", "errorCode" to "NONE"))
        val bundle = diag.formatDiagnosticBundle(
            DiagnosticEnvSnapshot("0.2.0-beta.10", 11, 34, "OEM", "M", true, true, true, AiConfig.MODE_LOCAL, 1, 0, 0, "无历史退出记录"),
            "",
            emptyList()
        )
        assertFalse(bundle.contains(secretToken))
    }

    @Test
    fun wechatMismatchRebindRequiresTrustedEvidenceDefersWhenBusyAndBlocksUnsafeWindows() {
        val service = WalletAccessibilityService()
        val bindGen = service.markBoundLifecycle()

        // 0. Unknown windowId (no class evidence) & generic OtherUI class & -1 fallback MUST reject BEFORE reading any node text
        val genericSession = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 99, "com.tencent.mm.ui.GenericUnknownScreen")
        val genericToken = TrailingScanToken(ScreenBillParser.PKG_WECHAT, 10, genericSession, 1L, bindGen, allowMismatchRebind = true)
        assertNull(service.tryScheduleWeChatMismatchRebind(genericToken, observedActiveWindowId = 99, nowMonoMs = 500L).first)
        assertNull(service.tryScheduleWeChatMismatchRebind(genericToken, observedActiveWindowId = 88, nowMonoMs = 500L).first)

        val unknownCounter = AtomicInteger(0)
        val unknownRoot = CountingFakeNode(
            packageName = ScreenBillParser.PKG_WECHAT,
            windowId = 88,
            rawText = "支付成功",
            readCounter = unknownCounter,
            children = listOf(CountingFakeNode(ScreenBillParser.PKG_WECHAT, 88, rawText = "￥15.00", readCounter = unknownCounter))
        )
        val forgedSlotForUnknown = MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 88, genericSession, bindGen, 620L)
        val unknownOutcome = service.executeWeChatRebind(forgedSlotForUnknown, unknownRoot, 1_760_000_050_000L)
        assertFalse(unknownOutcome.accepted)
        assertEquals("rebind_rejected", unknownOutcome.stage)
        assertEquals("Untrusted/unknown window must NEVER read any node text", 0, unknownCounter.get())

        // Even with -1 fallback class recorded, explicit window 88 must NEVER borrow -1 class
        val minusOneSession = service.recordWindowState(ScreenBillParser.PKG_WECHAT, -1, "com.tencent.mm.plugin.wallet_core.ui.WalletPaidOrderUI")
        val forgedMinusOneSlot = MismatchRebindSlot(ScreenBillParser.PKG_WECHAT, 88, minusOneSession, bindGen, 620L)
        val minusOneOutcome = service.executeWeChatRebind(forgedMinusOneSlot, unknownRoot, 1_760_000_055_000L)
        assertFalse(minusOneOutcome.accepted)
        assertEquals("rebind_rejected", minusOneOutcome.stage)
        assertEquals("Explicit window must NEVER borrow -1 fallback class", 0, unknownCounter.get())

        // 1. Trusted same-session evidence on window 20 -> schedules fixed deadline slot; rapid mismatches coalesce without postponing
        val sessionId = service.recordWindowState(
            ScreenBillParser.PKG_WECHAT,
            20,
            "com.tencent.mm.plugin.wallet_core.ui.WalletPaidOrderUI"
        )
        val staleToken = TrailingScanToken(
            pkg = ScreenBillParser.PKG_WECHAT,
            expectedWindowId = 10,
            expectedSessionId = sessionId,
            eventSeq = 2L,
            expectedBindGen = bindGen,
            allowMismatchRebind = true
        )
        val (slot1, stage1) = service.tryScheduleWeChatMismatchRebind(staleToken, observedActiveWindowId = 20, nowMonoMs = 1_000L)
        assertNotNull(slot1)
        assertEquals("rebind_pending", stage1)
        assertEquals(1_120L, slot1!!.deadlineMonoMs)

        val (slotDup, stageDup) = service.tryScheduleWeChatMismatchRebind(staleToken, observedActiveWindowId = 20, nowMonoMs = 1_050L)
        assertNull("Repeated mismatch for same active window must coalesce", slotDup)
        assertEquals("rebind_pending", stageDup)
        assertEquals(1_120L, service.currentPendingRebindSlotForTest()!!.deadlineMonoMs)

        // 2. Worker busy-before-deadline: atomic single-lock handoff (zero lost-handoff race, including busy rebind worker)
        assertTrue(service.tryAcquireRegularScanWorkerForTest())
        assertFalse(service.tryAcquireWorkerOrDeferRebindSlot(slot1, nowMonoMs = 1_120L))
        assertEquals(slot1, service.currentDeferredRebindSlotForTest())

        // Regular worker finishes -> atomically pops slot1 and keeps worker busy (ownership transferred to rebind worker)
        val relayedToRebind1 = service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 1_500L)
        assertEquals(slot1, relayedToRebind1)
        assertTrue("Ownership must stay busy when relayed to rebind worker", service.isScanWorkerBusyForTest())

        // While rebind worker is busy, another deferred slot arrives -> rebind worker's own exit also relays it
        assertFalse(service.tryAcquireWorkerOrDeferRebindSlot(slot1, nowMonoMs = 1_550L))
        val relayedFromRebind = service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 1_600L)
        assertEquals(slot1, relayedFromRebind)
        assertTrue(service.isScanWorkerBusyForTest())
        // Final exit with no deferred slot clears busy flag
        assertNull(service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 1_610L))
        assertFalse(service.isScanWorkerBusyForTest())

        // Concurrent race stress: worker release vs tryAcquireWorkerOrDeferRebindSlot -> NEVER lost across 200 rounds
        repeat(200) { round ->
            assertTrue(service.tryAcquireRegularScanWorkerForTest())
            val startGate = CountDownLatch(1)
            val acquiredDirectly = AtomicBoolean(false)
            val relayedSlot = AtomicReference<MismatchRebindSlot?>()
            val tDefer = Thread {
                startGate.await()
                acquiredDirectly.set(service.tryAcquireWorkerOrDeferRebindSlot(slot1, nowMonoMs = 1_700L + round))
            }
            val tRelease = Thread {
                startGate.await()
                relayedSlot.set(service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 1_700L + round))
            }
            tDefer.start()
            tRelease.start()
            startGate.countDown()
            tDefer.join(2_000L)
            tRelease.join(2_000L)
            val handoffs = (if (acquiredDirectly.get()) 1 else 0) + (if (relayedSlot.get() != null) 1 else 0)
            assertEquals("Round $round must hand off slot1 exactly once (zero lost/duplicate)", 1, handoffs)
            assertNull(service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 1_700L + round))
        }

        // Deferred slot expires after REBIND_BUSY_GRACE_MS
        assertTrue(service.tryAcquireRegularScanWorkerForTest())
        assertFalse(service.tryAcquireWorkerOrDeferRebindSlot(slot1, nowMonoMs = 2_000L))
        assertNull(service.releaseWorkerAndPopDeferredRebind(nowMonoMs = 2_000L + WalletAccessibilityService.REBIND_BUSY_GRACE_MS + 1L))
        assertFalse(service.isScanWorkerBusyForTest())

        // 3. Rebind token with allowMismatchRebind=false must NEVER schedule a second rebind
        val noLoopToken = staleToken.copy(allowMismatchRebind = false)
        val (loopSlot, loopStage) = service.tryScheduleWeChatMismatchRebind(noLoopToken, observedActiveWindowId = 20, nowMonoMs = 1_060L)
        assertNull(loopSlot)
        assertEquals("rebind_rejected", loopStage)

        // 4. Valid WeChat pay-success root at window 20 -> accepted exactly once
        val validPayRoot = CountingFakeNode(
            packageName = ScreenBillParser.PKG_WECHAT,
            windowId = 20,
            children = listOf(
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "支付成功"),
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "合成咖啡馆"),
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "￥15.00"),
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "支付方式"),
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "零钱")
            )
        )
        val captured = ArrayList<ScreenBillCapture>()
        val outcomeOk = service.executeWeChatRebind(
            slot = slot1,
            activeRoot = validPayRoot,
            nowMs = 1_760_000_100_000L,
            onCaptureAccepted = { cap, _ -> captured.add(cap) }
        )
        assertTrue("Expected rebind to accept valid WeChat pay success page", outcomeOk.accepted)
        assertEquals(1, captured.size)
        assertEquals(1500L, captured.first().amountMinor)

        // 5. Negative: active window changed to another windowId or another package -> rejected
        val movedWindowRoot = CountingFakeNode(ScreenBillParser.PKG_WECHAT, windowId = 25, rawText = "支付成功")
        val outcomeMoved = service.executeWeChatRebind(slot1, movedWindowRoot, 1_760_000_105_000L)
        assertFalse(outcomeMoved.accepted)
        assertEquals("rebind_active_changed", outcomeMoved.stage)

        val otherAppRoot = CountingFakeNode("com.example.other", windowId = 20, rawText = "支付成功")
        val outcomeOtherPkg = service.executeWeChatRebind(slot1, otherAppRoot, 1_760_000_106_000L)
        assertFalse(outcomeOtherPkg.accepted)
        assertEquals("left_target_app", outcomeOtherPkg.stage)

        // 6. Negative: password field in tree -> aborted immediately without reading password node text
        val pwdCounter = AtomicInteger(0)
        val pwdRoot = CountingFakeNode(
            packageName = ScreenBillParser.PKG_WECHAT,
            windowId = 20,
            children = listOf(
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "支付成功"),
                CountingFakeNode(ScreenBillParser.PKG_WECHAT, 20, rawText = "123456", isPassword = true, readCounter = pwdCounter)
            )
        )
        val outcomePwd = service.executeWeChatRebind(slot1, pwdRoot, 1_760_000_107_000L)
        assertFalse(outcomePwd.accepted)
        assertEquals("password_field", outcomePwd.stage)
        assertEquals("Password node text must never be read", 0, pwdCounter.get())

        // 7. Negative: BlockedUI window class -> rejected before traversal
        val blockedSession = service.recordWindowState(ScreenBillParser.PKG_WECHAT, 30, "com.tencent.mm.ui.LauncherUI")
        val blockedToken = staleToken.copy(expectedSessionId = blockedSession)
        val (blockedSlot, blockedStage) = service.tryScheduleWeChatMismatchRebind(blockedToken, observedActiveWindowId = 30, nowMonoMs = 2_000L)
        assertNull(blockedSlot)
        assertEquals("blocked_window_class", blockedStage)

        // 8. Negative: unbind invalidates pending slot
        service.handleUnbindLifecycle()
        val outcomeUnbound = service.executeWeChatRebind(slot1, validPayRoot, 1_760_000_110_000L)
        assertFalse(outcomeUnbound.accepted)
        assertEquals("stale_session", outcomeUnbound.stage)
    }
}
