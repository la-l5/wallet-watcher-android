package com.walletwatcher.app

import com.walletwatcher.app.core.AiConfig
import com.walletwatcher.app.core.BackupCodec
import com.walletwatcher.app.core.ExternalIntentGuard
import com.walletwatcher.app.core.ExternalPayloadKind
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.ScreenPageKind
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.core.TxStatus
import com.walletwatcher.app.core.UserProfile
import com.walletwatcher.app.ocr.OcrAssetProvider
import com.walletwatcher.app.ocr.OcrBillCandidate
import com.walletwatcher.app.ocr.OcrBillCandidateParser
import com.walletwatcher.app.ocr.OcrBillParseOutcome
import com.walletwatcher.app.ocr.OcrBitmapLoader
import com.walletwatcher.app.ocr.OcrBudgetConfig
import com.walletwatcher.app.ocr.OcrDiagCode
import com.walletwatcher.app.ocr.OcrEngineException
import com.walletwatcher.app.ocr.OcrImageInput
import com.walletwatcher.app.ocr.OcrRecognitionResult
import com.walletwatcher.app.ocr.OcrTextBox
import com.walletwatcher.app.ocr.OfflineOcrEngine
import com.walletwatcher.app.ocr.PaddleOcrPostProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId

class OcrEngineAndParserTest {

    private val cnZone = ZoneId.of("Asia/Shanghai")

    private fun assetRootDir(): File {
        val candidates = listOf(
            File("src/main/assets"),
            File("app/src/main/assets")
        )
        return candidates.firstOrNull { File(it, "ocr/ch_PP-OCRv4_det_infer.onnx").exists() }
            ?: error("OCR assets directory not found from cwd=${File(".").absolutePath}")
    }

    private fun localAssetProvider(): OcrAssetProvider {
        val root = assetRootDir()
        return OcrAssetProvider { name ->
            File(root, name).readBytes()
        }
    }

    private fun readImageViaDesktopJvm(file: File): OcrImageInput {
        val imageIo = Class.forName("javax.imageio.ImageIO")
        val readMethod = imageIo.getMethod("read", File::class.java)
        val bufferedImg = readMethod.invoke(null, file)
            ?: error("ImageIO.read returned null for ${file.name}")
        return bufferedImageObjToOcrInput(bufferedImg)
    }

    private fun bufferedImageObjToOcrInput(bufferedImg: Any): OcrImageInput {
        val cls = bufferedImg.javaClass
        val w = cls.getMethod("getWidth").invoke(bufferedImg) as Int
        val h = cls.getMethod("getHeight").invoke(bufferedImg) as Int
        val pixels = IntArray(w * h)
        cls.getMethod(
            "getRGB",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).invoke(bufferedImg, 0, 0, w, h, pixels, 0, w)
        return OcrImageInput(w, h, pixels)
    }

    private fun renderSyntheticReceiptViaDesktopJvm(): OcrImageInput {
        val biCls = Class.forName("java.awt.image.BufferedImage")
        val typeIntArgb = biCls.getField("TYPE_INT_ARGB").getInt(null)
        val img = biCls.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).newInstance(720, 1280, typeIntArgb)

        val g = biCls.getMethod("createGraphics").invoke(img)
        val gCls = Class.forName("java.awt.Graphics2D")
        val colorCls = Class.forName("java.awt.Color")
        val fontCls = Class.forName("java.awt.Font")
        val setColor = gCls.getMethod("setColor", colorCls)
        val setFont = gCls.getMethod("setFont", fontCls)
        val fillRect = gCls.getMethod(
            "fillRect",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        val drawString = gCls.getMethod(
            "drawString",
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        )
        fun color(r: Int, gr: Int, b: Int) = colorCls.getConstructor(
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).newInstance(r, gr, b)
        fun font(name: String, style: Int, size: Int) = fontCls.getConstructor(
            String::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType
        ).newInstance(name, style, size)

        val plain = fontCls.getField("PLAIN").getInt(null)
        val bold = fontCls.getField("BOLD").getInt(null)

        setColor.invoke(g, color(25, 25, 25))
        fillRect.invoke(g, 0, 0, 720, 1280)
        setColor.invoke(g, color(235, 235, 235))
        setFont.invoke(g, font("SansSerif", bold, 64))
        drawString.invoke(g, "506.00", 220, 440)
        setFont.invoke(g, font("SansSerif", plain, 32))
        drawString.invoke(g, "2026-11-29 19:33:04", 140, 620)
        gCls.getMethod("dispose").invoke(g)
        return bufferedImageObjToOcrInput(img)
    }

    @Test
    fun budgetConfigRejectsOversizedPixelsAndExtremeAspectRatioBeforeAllocation() {
        assertEquals(
            OcrDiagCode.BUDGET_PIXELS_EXCEEDED,
            OcrBudgetConfig.validateImageDimensions(10_000, 5_000)
        )
        assertEquals(
            OcrDiagCode.BUDGET_ASPECT_EXCEEDED,
            OcrBudgetConfig.validateImageDimensions(400, 6_000)
        )
        assertEquals(
            OcrDiagCode.UNSUPPORTED_IMAGE,
            OcrBudgetConfig.validateImageDimensions(0, 100)
        )
        assertNull(OcrBudgetConfig.validateImageDimensions(1080, 2400))
    }

    @Test
    fun ctcGreedyDecoderHandlesBlankDuplicatesAndSpaceToken() {
        val dict = listOf("¥", "5", "0", "6", ".", "元")
        val numClasses = dict.size + 2 // 0=blank, 1..6=dict, 7=space
        fun step(idx: Int): FloatArray = FloatArray(numClasses) { if (it == idx) 0.95f else 0.005f }

        val logits = arrayOf(
            step(0),
            step(1), // ¥
            step(1), // duplicate ¥ -> collapsed
            step(2), // 5
            step(0), // blank
            step(3), // 0
            step(4), // 6
            step(5), // .
            step(3), // 0
            step(0),
            step(3), // second 0 separated by blank
            step(7), // trailing space -> trimmed
        )
        val (text, score) = PaddleOcrPostProcessor.decodeCtcGreedy(logits, dict)
        assertEquals("¥506.00", text)
        assertTrue(score > 0.9f)
    }

    @Test
    fun wechatLiveReceiveWithBottomBillDetailLinkParsesAsLiveReceiveNotBillDetail() {
        val texts = listOf(
            "你已收款，资金已存入零钱",
            "¥506.00",
            "零钱余额",
            "转账说明",
            "生活费",
            "转账时间",
            "2026年11月29日 18:45:15",
            "收款时间",
            "2026年11月29日 19:33:04",
            "账单详情"
        )
        val capture = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_WECHAT,
            className = null,
            rawTexts = texts,
            hasPasswordField = false,
            observedAtMs = 1_795_954_478_000L,
            zoneId = cnZone
        )
        assertNotNull("Live dark-mode WeChat receipt must not be hijacked by bottom 账单详情 link", capture)
        assertEquals(ScreenPageKind.RECEIVE_SUCCESS, capture!!.pageKind)
        assertEquals("IN", capture.directionHint)
        assertEquals(50600L, capture.amountMinor)
    }

    @Test
    fun genuineWechatBillDetailWithPaySuccessStatusStaysBillDetail() {
        val texts = listOf(
            "账单详情",
            "星巴克",
            "-35.00",
            "当前状态",
            "支付成功",
            "支付时间",
            "2026年11月29日 10:15:20",
            "支付方式",
            "零钱",
            "交易单号",
            "420000202611291234567890"
        )
        val capture = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_WECHAT,
            className = null,
            rawTexts = texts,
            hasPasswordField = false,
            observedAtMs = 1_795_954_478_000L,
            zoneId = cnZone
        )
        assertNotNull(capture)
        assertEquals(ScreenPageKind.BILL_DETAIL, capture!!.pageKind)
        assertEquals("OUT", capture.directionHint)
        assertEquals(3500L, capture.amountMinor)
    }

    @Test
    fun ocrCandidateParserBlocksSensitivePasswordAndChatScreens() {
        val boxes = listOf(
            OcrTextBox("请输入支付密码", 0.96f, 100, 200, 500, 260, 1080, 2400),
            OcrTextBox("¥506.00", 0.98f, 300, 400, 700, 500, 1080, 2400)
        )
        val outcome = OcrBillCandidateParser.parse(OcrRecognitionResult(boxes, 120L), 1_795_954_478_000L, cnZone)
        assertTrue(outcome is OcrBillParseOutcome.Rejected)
        assertEquals(OcrDiagCode.BLOCKED_SENSITIVE_PAGE, (outcome as OcrBillParseOutcome.Rejected).diagCode)
    }

    @Test
    fun ocrCandidateParserDoesNotPromoteShortOrAmbiguousOrderIdToStrongExternalId() {
        val boxes = listOf(
            OcrTextBox("账单详情", 0.95f, 400, 100, 680, 150, 1080, 2400),
            OcrTextBox("星巴克", 0.95f, 420, 220, 640, 280, 1080, 2400),
            OcrTextBox("-35.00", 0.97f, 380, 320, 700, 400, 1080, 2400),
            OcrTextBox("当前状态", 0.95f, 80, 500, 260, 550, 1080, 2400),
            OcrTextBox("支付成功", 0.95f, 700, 500, 960, 550, 1080, 2400),
            OcrTextBox("交易单号", 0.95f, 80, 600, 260, 650, 1080, 2400),
            OcrTextBox("6789", 0.95f, 800, 600, 960, 650, 1080, 2400)
        )
        val outcome = OcrBillCandidateParser.parse(OcrRecognitionResult(boxes, 100L), 1_795_954_478_000L, cnZone)
        assertTrue(outcome is OcrBillParseOutcome.Candidate)
        val cand = (outcome as OcrBillParseOutcome.Candidate).candidate
        assertNull("Last-4 digits must NEVER become a strong externalId", cand.trustedOrderExternalId)
        assertEquals(3500L, cand.amountMinor)
    }

    @Test
    fun realOnnxPpOcrV4EngineRecognizesSyntheticImageAndReleasesOnIdle() {
        val syntheticInput = renderSyntheticReceiptViaDesktopJvm()

        OfflineOcrEngine(localAssetProvider(), idleCloseTimeoutMs = 300L, intraOpThreads = 2).use { engine ->
            val result = engine.recognize(syntheticInput)
            assertTrue("Expected OCR boxes > 0, got ${result.boxes}", result.boxes.isNotEmpty())
            val joined = result.boxes.joinToString(" | ") { it.text }
            assertTrue("Expected 506.00 in OCR output, got: $joined", joined.contains("506.00"))
            assertTrue("Expected date in OCR output, got: $joined", joined.contains("2026-11-29"))

            assertTrue(engine.isSessionLoadedForTest())
            Thread.sleep(600L)
            assertFalse("Idle timer should release native ORT sessions", engine.isSessionLoadedForTest())

            // Re-inference after idle release must lazily reload cleanly
            val second = engine.recognize(syntheticInput)
            assertTrue(second.boxes.isNotEmpty())
        }

        // Optional local-only verification if developer provides an external test image via env/property
        val localProbePath = System.getenv("WW_LOCAL_OCR_PROBE_IMAGE")
            ?: System.getProperty("ww.localOcrProbeImage")
        if (!localProbePath.isNullOrBlank() && File(localProbePath).exists()) {
            val probeInput = readImageViaDesktopJvm(File(localProbePath))
            OfflineOcrEngine(localAssetProvider(), idleCloseTimeoutMs = 0L, intraOpThreads = 2).use { engine ->
                val probeRes = engine.recognize(probeInput)
                val probeParsed = OcrBillCandidateParser.parse(probeRes, 1_795_954_478_000L, cnZone)
                assertTrue("Probe image must parse to Candidate", probeParsed is OcrBillParseOutcome.Candidate)
                val c = (probeParsed as OcrBillParseOutcome.Candidate).candidate
                assertTrue("Probe image must yield OCR boxes", probeRes.boxes.isNotEmpty())
                assertEquals(50600L, c.amountMinor)
                assertEquals(TxDirection.INCOME, c.direction)
                assertFalse("Status bar clock must not leak into merchant", c.merchant.contains("19:59"))
                assertFalse("Wallet balance label must not become merchant", c.merchant == "零钱余额")
                assertNotNull("Receive timestamp must be parsed accurately", c.eventTimeMs)
                assertNotNull("Dual second-precision receiptDedupKey must be generated", c.receiptDedupKey)
            }
        }
    }

    @Test
    fun ocrCommitEnforcesStrongIdIdempotencyConflictIsolationZeroCloudAiQueueAndSchema3Backup() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val sentinelName = "张三秘密姓名"
        val engine = LedgerEngine(store = store, isNetworkAvailable = { false })
        engine.updateProfile(UserProfile(realName = sentinelName))
        // Even if cloud AI mode is enabled, manual OCR MUST stay 100% offline and NEVER enter pendingAiQueue
        engine.updateAiConfig(
            AiConfig(
                mode = AiConfig.MODE_OPENAI_COMPATIBLE,
                baseUrl = "https://example.invalid",
                apiKey = "sk-testonlyplaceholder0000000000",
                model = "mock-cloud"
            )
        )

        val strongExtId = "scr_wx_test_order_001"
        val cand = OcrBillCandidate(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.RECEIVE_SUCCESS,
            direction = TxDirection.INCOME,
            amountMinor = 50600L,
            merchant = "微信收款",
            paymentMethod = "微信零钱",
            noteTag = "生活费",
            eventTimeMs = 1_795_951_984_000L,
            trustedOrderExternalId = strongExtId,
            receiptDedupKey = null,
            needsExplicitReview = false,
            reviewReasons = emptyList(),
            averageOcrScore = 0.96f,
            boxCount = 10,
            elapsedMs = 200L
        )

        // 1. First commit succeeds locally, zero pending AI queue, PII sanitized
        val first = engine.commitOcrCandidate(
            candidate = cand,
            editedMerchant = "$sentinelName 付款",
            editedCategory = "人情转账",
            editedAmountMinor = 50600L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "$sentinelName 生活费",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_000_000L
        )
        assertTrue(first is LedgerEngine.OcrCommitResult.CommittedNew)
        val committedTx = (first as LedgerEngine.OcrCommitResult.CommittedNew).transaction
        assertEquals(AiConfig.MODE_LOCAL, committedTx.aiModeUsed)
        assertTrue("OCR commit must NEVER enter offline AI replay queue", store.listOfflineQueue().isEmpty())
        assertFalse("PII sentinel must not leak into merchant", committedTx.merchant.contains(sentinelName))
        assertFalse("PII sentinel must not leak into sanitizedText", committedTx.sanitizedText.contains(sentinelName))
        assertTrue(store.listLogs(50).none { it.message.contains(sentinelName) || it.sanitizedSample.contains(sentinelName) })

        // 2. Exact same strong ID re-commit -> AlreadyExists (idempotent)
        val dup = engine.commitOcrCandidate(
            candidate = cand,
            editedMerchant = "微信收款",
            editedCategory = "人情转账",
            editedAmountMinor = 50600L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "生活费",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_005_000L
        )
        assertTrue(dup is LedgerEngine.OcrCommitResult.AlreadyExists)
        assertEquals(committedTx.id, (dup as LedgerEngine.OcrCommitResult.AlreadyExists).existingTxId)

        // 3. Same strong ID with conflicting amount -> StrongIdConflict (never silent overwrite)
        val conflict = engine.commitOcrCandidate(
            candidate = cand,
            editedMerchant = "微信收款",
            editedCategory = "人情转账",
            editedAmountMinor = 99900L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "冲突测试",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_010_000L
        )
        assertTrue(conflict is LedgerEngine.OcrCommitResult.StrongIdConflict)

        // 4. Same amount/time without strong ID -> inspect detects weak match, explicit CREATE_NEW does NOT swallow
        val weakCand = cand.copy(trustedOrderExternalId = null)
        val check = engine.inspectOcrCandidate(weakCand, nowMs = 1_795_952_015_000L)
        assertTrue(check.weakCandidateTxIds.contains(committedTx.id))
        val secondIndependent = engine.commitOcrCandidate(
            candidate = weakCand,
            editedMerchant = "微信收款",
            editedCategory = "人情转账",
            editedAmountMinor = 50600L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "第二笔同额收款",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_015_000L
        )
        assertTrue("Two distinct same-amount payments without strong ID must not be silently swallowed", secondIndependent is LedgerEngine.OcrCommitResult.CommittedNew)

        // 5. Schema 3 encrypted backup round-trip preserves ocr_screenshot sourceType and never leaks sentinel in tx/sources/logs
        val backupMgr = com.walletwatcher.app.core.BackupManager(engine)
        val encrypted = backupMgr.exportEncryptedBackup("testpass1234".toCharArray())
        val restoredSnap = BackupCodec.decryptSnapshot(encrypted, "testpass1234".toCharArray())
        val snapObj = BackupCodec.serializeSnapshot(restoredSnap)
        assertEquals(BackupCodec.SNAPSHOT_SCHEMA_VERSION, restoredSnap.schemaVersion)
        assertFalse(snapObj.optJSONArray("transactions")?.toString().orEmpty().contains(sentinelName))
        assertFalse(snapObj.optJSONArray("sources")?.toString().orEmpty().contains(sentinelName))
        assertFalse(snapObj.optJSONArray("auditLogs")?.toString().orEmpty().contains(sentinelName))
        assertTrue(snapObj.optJSONArray("sources")?.toString().orEmpty().contains(LedgerEngine.SOURCE_TYPE_OCR_SCREENSHOT))
    }

    @Test
    fun externalPayloadSnifferRejectsSpoofedMimeAnimatedGifAndPdf() {
        val pngMagic = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13)
        val jpgMagic = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0, 16, 0x4A, 0x46, 0x49, 0x46, 0, 1)
        val zipMagic = byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x14, 0, 0, 0)
        val gifMagic = "GIF89a\u0001\u0000\u0001\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        val pdfMagic = "%PDF-1.7\n1 0 obj".toByteArray(Charsets.ISO_8859_1)
        val csvSample = "交易时间,交易类型,交易对方,商品,收/支,金额(元)\n2026-11-29 19:33:04,转账,微信,生活费,收入,¥506.00\n".toByteArray(Charsets.UTF_8)

        assertEquals(ExternalPayloadKind.IMAGE, ExternalIntentGuard.sniffPayloadKind(pngMagic))
        assertEquals(ExternalPayloadKind.IMAGE, ExternalIntentGuard.sniffPayloadKind(jpgMagic))
        assertEquals(ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE, ExternalIntentGuard.sniffPayloadKind(zipMagic))
        assertEquals(ExternalPayloadKind.BILL_ARCHIVE_OR_TABLE, ExternalIntentGuard.sniffPayloadKind(csvSample))
        assertEquals(ExternalPayloadKind.UNSUPPORTED, ExternalIntentGuard.sniffPayloadKind(gifMagic))
        assertEquals(ExternalPayloadKind.UNSUPPORTED, ExternalIntentGuard.sniffPayloadKind(pdfMagic))
        assertFalse(OcrBitmapLoader.hasSupportedStaticImageMagic(gifMagic))
    }

    @Test
    fun partialInitFailureCleansUpWithoutLeakingAndAllowsNormalRetry() {
        var failRec = true
        val root = assetRootDir()
        val flakyProvider = OcrAssetProvider { name ->
            if (failRec && name == OfflineOcrEngine.ASSET_REC_MODEL) {
                throw IllegalStateException("Simulated rec asset read failure")
            }
            File(root, name).readBytes()
        }
        val tiny = OcrImageInput(64, 64, IntArray(64 * 64) { -1 })
        OfflineOcrEngine(flakyProvider, idleCloseTimeoutMs = 0L, intraOpThreads = 1).use { engine ->
            var threw = false
            try {
                engine.recognize(tiny)
            } catch (e: OcrEngineException) {
                threw = (e.diagCode == OcrDiagCode.ENGINE_INIT_FAILED)
            }
            assertTrue("Expected ENGINE_INIT_FAILED on partial init failure", threw)
            assertFalse("Partial det session must be cleaned up on rec init failure", engine.isSessionLoadedForTest())

            failRec = false
            val res = engine.recognize(tiny)
            assertNotNull(res)
            assertTrue(engine.isSessionLoadedForTest())
        }
    }

    @Test
    fun undoCreatedOcrTransactionRevertsRestoresTotalsDeactivatesSourceAndAllowsReimport() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, isNetworkAvailable = { false })
        val strongExtId = "scr_wx_undo_test_001"
        val cand = OcrBillCandidate(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.PAY_SUCCESS,
            direction = TxDirection.EXPENSE,
            amountMinor = 8800L,
            merchant = "星巴克",
            paymentMethod = "微信零钱",
            noteTag = "微信支付成功",
            eventTimeMs = 1_795_952_000_000L,
            trustedOrderExternalId = strongExtId,
            receiptDedupKey = null,
            needsExplicitReview = false,
            reviewReasons = emptyList(),
            averageOcrScore = 0.95f,
            boxCount = 8,
            elapsedMs = 400L
        )

        val firstCommit = engine.commitOcrCandidate(
            candidate = cand,
            editedMerchant = "星巴克",
            editedCategory = "餐饮",
            editedAmountMinor = 8800L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "咖啡",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_005_000L
        )
        assertTrue(firstCommit is LedgerEngine.OcrCommitResult.CommittedNew)
        val tx = (firstCommit as LedgerEngine.OcrCommitResult.CommittedNew).transaction
        fun activeNetExpense(): Long = store.listTransactions(limit = Int.MAX_VALUE)
            .filter { it.status == TxStatus.RECORDED && it.direction == TxDirection.EXPENSE }
            .sumOf { it.amountMinor }
        assertEquals(8800L, activeNetExpense())
        assertEquals(1, store.listSourcesForTransaction(tx.id).size)

        // Find the CREATE change and undo it
        val createChange = store.listChanges().first { it.affectedTxIds.contains(tx.id) && it.opType == com.walletwatcher.app.core.ChangeOpType.CREATE }
        assertTrue("undoChange must succeed for created OCR tx", engine.undoChange(createChange.opId))

        // Verify soft-revert protocol: status == REVERTED, totals restored, active links removed
        val reverted = store.getTransaction(tx.id)!!
        assertEquals(TxStatus.REVERTED, reverted.status)
        assertEquals(0L, activeNetExpense())
        assertTrue("Active source links must be cleared on undo", store.listSourcesForTransaction(tx.id).isEmpty())

        // Re-confirming the exact same screenshot/strongId must succeed cleanly after undo
        val reimportCheck = engine.inspectOcrCandidate(cand, nowMs = 1_795_952_010_000L)
        assertNull(reimportCheck.strongIdExactMatchTxId)
        assertNull(reimportCheck.strongIdConflictTxId)
        val secondCommit = engine.commitOcrCandidate(
            candidate = cand,
            editedMerchant = "星巴克",
            editedCategory = "餐饮",
            editedAmountMinor = 8800L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "咖啡重导",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = 1_795_952_010_000L
        )
        assertTrue("Same screenshot must be re-bookable after undo", secondCommit is LedgerEngine.OcrCommitResult.CommittedNew)
        assertEquals(8800L, activeNetExpense())
    }

    @Test
    fun ocrMergeValidatesSelectedTargetRevisionStatusAndAmount() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, isNetworkAvailable = { false })
        val baseTime = 1_795_952_000_000L

        val baseCand = OcrBillCandidate(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.PAY_SUCCESS,
            direction = TxDirection.EXPENSE,
            amountMinor = 2500L,
            merchant = "便利店A",
            paymentMethod = "微信",
            noteTag = "支付",
            eventTimeMs = baseTime,
            trustedOrderExternalId = null,
            receiptDedupKey = null,
            needsExplicitReview = true,
            reviewReasons = emptyList(),
            averageOcrScore = 0.94f,
            boxCount = 6,
            elapsedMs = 300L
        )

        // Create two distinct same-amount transactions within the weak-match window
        val tx1 = (engine.commitOcrCandidate(
            candidate = baseCand,
            editedMerchant = "便利店A",
            editedCategory = "日用",
            editedAmountMinor = 2500L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "第一笔",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = baseTime + 1_000L
        ) as LedgerEngine.OcrCommitResult.CommittedNew).transaction

        val tx2 = (engine.commitOcrCandidate(
            candidate = baseCand.copy(eventTimeMs = baseTime + 60_000L, merchant = "便利店B"),
            editedMerchant = "便利店B",
            editedCategory = "日用",
            editedAmountMinor = 2500L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "第二笔",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = baseTime + 61_000L
        ) as LedgerEngine.OcrCommitResult.CommittedNew).transaction

        val check = engine.inspectOcrCandidate(baseCand.copy(eventTimeMs = baseTime + 30_000L), nowMs = baseTime + 65_000L)
        assertEquals(2, check.weakCandidates.size)
        val pickedSecond = check.weakCandidates.first { it.txId == tx2.id }

        // 1. User edits amount away from 2500 -> merge must be rejected with MergeTargetMismatch
        val editedAmtMerge = engine.commitOcrCandidate(
            candidate = baseCand,
            editedMerchant = "便利店B",
            editedCategory = "日用",
            editedAmountMinor = 2600L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "改金额",
            mode = LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING,
            mergeTargetTxId = pickedSecond.txId,
            expectedMergeTargetRevision = pickedSecond.revision,
            nowMs = baseTime + 70_000L
        )
        assertEquals(LedgerEngine.OcrCommitResult.MergeTargetMismatch, editedAmtMerge)

        // 2. Target tx1 is marked IGNORED after dialog opened -> merge MUST fail and NOT resurrect it
        store.saveTransaction(tx1.copy(status = TxStatus.IGNORED, revision = tx1.revision + 1))
        val ignoredMerge = engine.commitOcrCandidate(
            candidate = baseCand,
            editedMerchant = "便利店A",
            editedCategory = "日用",
            editedAmountMinor = 2500L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "尝试合并已忽略",
            mode = LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING,
            mergeTargetTxId = tx1.id,
            expectedMergeTargetRevision = tx1.revision,
            nowMs = baseTime + 75_000L
        )
        assertEquals(LedgerEngine.OcrCommitResult.MergeTargetMismatch, ignoredMerge)
        assertEquals(TxStatus.IGNORED, store.getTransaction(tx1.id)!!.status)

        // 3. Explicitly merge into the 2nd candidate with matching revision -> succeeds and leaves tx1 untouched
        val validMerge = engine.commitOcrCandidate(
            candidate = baseCand,
            editedMerchant = "便利店B",
            editedCategory = "日用",
            editedAmountMinor = 2500L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "合入第二笔",
            mode = LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING,
            mergeTargetTxId = pickedSecond.txId,
            expectedMergeTargetRevision = pickedSecond.revision,
            nowMs = baseTime + 80_000L
        )
        assertTrue(validMerge is LedgerEngine.OcrCommitResult.MergedExisting)
        assertEquals(tx2.id, (validMerge as LedgerEngine.OcrCommitResult.MergedExisting).transaction.id)
        assertEquals(tx2.revision + 1, validMerge.transaction.revision)
        assertEquals(TxStatus.IGNORED, store.getTransaction(tx1.id)!!.status)
    }

    @Test
    fun ocrStrongIdDowngradesOnRefundAmountEditAndBlocksIgnoredStrongIdReimport() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, isNetworkAvailable = { false })
        val now = 1_795_952_100_000L

        // 1. Refund candidate with strong scr_ref_ ID: user edits refund amount -> strong ID must be downgraded to null
        val refundCand = OcrBillCandidate(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.BILL_DETAIL,
            direction = TxDirection.REFUND,
            amountMinor = 5000L,
            merchant = "某电商",
            paymentMethod = "微信",
            noteTag = "微信退款",
            eventTimeMs = now,
            trustedOrderExternalId = "scr_ref_abcdef1234567890",
            receiptDedupKey = null,
            needsExplicitReview = true,
            reviewReasons = emptyList(),
            averageOcrScore = 0.93f,
            boxCount = 7,
            elapsedMs = 200L
        )
        val editedCommit = engine.commitOcrCandidate(
            candidate = refundCand,
            editedMerchant = "某电商",
            editedCategory = "退款",
            editedAmountMinor = 3500L, // modified amount!
            editedDirection = TxDirection.REFUND,
            editedSummary = "部分退款",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = now + 1_000L
        )
        assertTrue(editedCommit is LedgerEngine.OcrCommitResult.CommittedNew)
        val editedTx = (editedCommit as LedgerEngine.OcrCommitResult.CommittedNew).transaction
        val editedSrcs = store.listSourcesForTransaction(editedTx.id)
        assertEquals(1, editedSrcs.size)
        assertNull(
            "Edited refund amount must NOT persist stale strong externalId hashed for old amount",
            editedSrcs.first().first.externalId
        )

        // 2. Active IGNORED transaction with strong ID must be caught by inspect & commit
        val payCand = refundCand.copy(
            direction = TxDirection.EXPENSE,
            amountMinor = 9900L,
            trustedOrderExternalId = "scr_wx_ignored_order_999"
        )
        val created = (engine.commitOcrCandidate(
            candidate = payCand,
            editedMerchant = "测试商户",
            editedCategory = "日用",
            editedAmountMinor = 9900L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "先记后忽略",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = now + 2_000L
        ) as LedgerEngine.OcrCommitResult.CommittedNew).transaction
        store.saveTransaction(created.copy(status = TxStatus.IGNORED, revision = created.revision + 1))

        val inspectIgnored = engine.inspectOcrCandidate(payCand, nowMs = now + 3_000L)
        assertEquals(created.id, inspectIgnored.strongIdIgnoredTxId)
        val reCommitIgnored = engine.commitOcrCandidate(
            candidate = payCand,
            editedMerchant = "测试商户",
            editedCategory = "日用",
            editedAmountMinor = 9900L,
            editedDirection = TxDirection.EXPENSE,
            editedSummary = "重导已忽略",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = now + 3_000L
        )
        assertTrue(
            "Re-importing active IGNORED strong ID must return StrongIdIgnoredConflict",
            reCommitIgnored is LedgerEngine.OcrCommitResult.StrongIdIgnoredConflict
        )
    }

    @Test
    fun externalStreamReadAbortsSlowProviderWithinDeadlineAndClosesStream() {
        val closedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val hangingStream = object : java.io.InputStream() {
            override fun read(): Int {
                while (!closedFlag.get()) {
                    try {
                        Thread.sleep(50L)
                    } catch (_: InterruptedException) {
                        throw java.io.IOException("interrupted")
                    }
                }
                throw java.io.IOException("closed by watchdog")
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int = read()

            override fun close() {
                closedFlag.set(true)
            }
        }

        val startMs = System.currentTimeMillis()
        var threwTimeout = false
        try {
            ExternalIntentGuard.readBoundedStream(
                input = hangingStream,
                maxBytes = 1024L,
                timeoutMs = 250L
            )
        } catch (e: com.walletwatcher.app.core.BillImportException) {
            threwTimeout = e.message?.contains("超时") == true
        }
        val elapsedMs = System.currentTimeMillis() - startMs
        assertTrue("Expected timeout BillImportException on slow provider", threwTimeout)
        assertTrue("Watchdog must close hanging stream", closedFlag.get())
        assertTrue("Expected read to abort promptly (< 2000ms), took ${elapsedMs}ms", elapsedMs < 2000L)
    }

    @Test
    fun externalStreamTimeoutCoversBlockingOpenAndRejectsPartialCsvOnWatchdogEof() {
        // 1. Provider hangs inside openInputStream() -> must abort within deadline
        val startOpen = System.currentTimeMillis()
        var openTimedOut = false
        try {
            ExternalIntentGuard.readBoundedFromOpener(
                opener = {
                    Thread.sleep(5_000L)
                    null
                },
                maxBytes = 4096L,
                timeoutMs = 250L
            )
        } catch (e: com.walletwatcher.app.core.BillImportException) {
            openTimedOut = e.message?.contains("超时") == true
        }
        val openElapsed = System.currentTimeMillis() - startOpen
        assertTrue("Expected timeout when provider hangs in openInputStream", openTimedOut)
        assertTrue("Open timeout must abort promptly (< 2000ms), took ${openElapsed}ms", openElapsed < 2000L)

        // 2. Provider sends valid CSV prefix, then blocks; watchdog closes stream and read() returns -1 (EOF)
        // MUST throw timeout and NEVER return truncated partial CSV bytes!
        val csvPrefix = "交易时间,交易类型,交易对方,商品,收/支,金额(元)\n".toByteArray(Charsets.UTF_8)
        val closedFlag = java.util.concurrent.atomic.AtomicBoolean(false)
        val partialEofStream = object : java.io.InputStream() {
            private var sentPrefix = false
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!sentPrefix) {
                    sentPrefix = true
                    val n = minOf(len, csvPrefix.size)
                    System.arraycopy(csvPrefix, 0, b, off, n)
                    return n
                }
                while (!closedFlag.get()) {
                    try {
                        Thread.sleep(30L)
                    } catch (_: InterruptedException) {
                        return -1
                    }
                }
                // Simulate a provider stream that returns EOF (-1) instead of throwing IOException after close()
                return -1
            }

            override fun close() {
                closedFlag.set(true)
            }
        }
        var eofTimedOut = false
        try {
            ExternalIntentGuard.readBoundedStream(
                input = partialEofStream,
                maxBytes = 4096L,
                timeoutMs = 250L
            )
        } catch (e: com.walletwatcher.app.core.BillImportException) {
            eofTimedOut = e.message?.contains("超时") == true
        }
        assertTrue("Watchdog EOF after partial CSV prefix MUST fail with timeout, never return truncated bytes", eofTimedOut)
        assertTrue(closedFlag.get())
    }

    @Test
    fun ocrMergeRejectsDifferentStrongIdEvenAfterEditingDirectionOrAmountAndRequiresRevision() {
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(store = store, isNetworkAvailable = { false })
        val now = 1_795_953_000_000L

        // Target transaction owns strong ID "B" (¥15.00 INCOME)
        val targetCand = OcrBillCandidate(
            appPackage = ScreenBillParser.PKG_WECHAT,
            appName = "微信",
            pageKind = ScreenPageKind.RECEIVE_SUCCESS,
            direction = TxDirection.INCOME,
            amountMinor = 1500L,
            merchant = "目标收款",
            paymentMethod = "微信",
            noteTag = "收款",
            eventTimeMs = now,
            trustedOrderExternalId = "scr_wx_strong_B",
            receiptDedupKey = null,
            needsExplicitReview = false,
            reviewReasons = emptyList(),
            averageOcrScore = 0.96f,
            boxCount = 8,
            elapsedMs = 200L
        )
        val targetTx = (engine.commitOcrCandidate(
            candidate = targetCand,
            editedMerchant = "目标收款",
            editedCategory = "人情转账",
            editedAmountMinor = 1500L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "目标B",
            mode = LedgerEngine.OcrCommitMode.CREATE_NEW,
            nowMs = now + 1_000L
        ) as LedgerEngine.OcrCommitResult.CommittedNew).transaction
        val initialSources = store.listSourcesForTransaction(targetTx.id)

        // Incoming screenshot parsed as strong ID "A" (¥15.00 EXPENSE), user edits direction to INCOME (matches target!)
        val incomingCandA = targetCand.copy(
            pageKind = ScreenPageKind.PAY_SUCCESS,
            direction = TxDirection.EXPENSE,
            trustedOrderExternalId = "scr_wx_strong_A"
        )
        val conflictMerge = engine.commitOcrCandidate(
            candidate = incomingCandA,
            editedMerchant = "目标收款",
            editedCategory = "人情转账",
            editedAmountMinor = 1500L,
            editedDirection = TxDirection.INCOME, // edited to match target direction!
            editedSummary = "尝试绕过强单号冲突",
            mode = LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING,
            mergeTargetTxId = targetTx.id,
            expectedMergeTargetRevision = targetTx.revision,
            nowMs = now + 2_000L
        )
        assertTrue(
            "Merging raw strong ID A into target owning strong ID B MUST return StrongIdConflict even when direction/amount edited",
            conflictMerge is LedgerEngine.OcrCommitResult.StrongIdConflict
        )
        assertEquals(targetTx, store.getTransaction(targetTx.id))
        assertEquals(initialSources.size, store.listSourcesForTransaction(targetTx.id).size)

        // Omitting expectedMergeTargetRevision (null) MUST be rejected on merge
        val missingRevMerge = engine.commitOcrCandidate(
            candidate = targetCand.copy(trustedOrderExternalId = null),
            editedMerchant = "目标收款",
            editedCategory = "人情转账",
            editedAmountMinor = 1500L,
            editedDirection = TxDirection.INCOME,
            editedSummary = "缺版本",
            mode = LedgerEngine.OcrCommitMode.MERGE_INTO_EXISTING,
            mergeTargetTxId = targetTx.id,
            expectedMergeTargetRevision = null,
            nowMs = now + 3_000L
        )
        assertEquals(LedgerEngine.OcrCommitResult.MergeTargetMismatch, missingRevMerge)
        assertEquals(targetTx, store.getTransaction(targetTx.id))
    }

    @Test
    fun streamHandoffClosesStreamExactlyOnceWhenCallerCancelsBeforeOrAfterWorkerPublishes() {
        // Case A: Stream is already opened, caller cancels BEFORE worker publishes -> worker closes stream exactly once
        val closeCountA = java.util.concurrent.atomic.AtomicInteger(0)
        val openedLatch = java.util.concurrent.CountDownLatch(1)
        val allowPublishLatch = java.util.concurrent.CountDownLatch(1)
        val closedLatch = java.util.concurrent.CountDownLatch(1)
        val cancelledFlag = java.util.concurrent.atomic.AtomicBoolean(false)

        val streamA = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() {
                closeCountA.incrementAndGet()
                closedLatch.countDown()
            }
        }

        val callerThread = Thread {
            try {
                ExternalIntentGuard.readBoundedFromOpener(
                    opener = {
                        openedLatch.countDown()
                        streamA
                    },
                    maxBytes = 1024L,
                    timeoutMs = 5_000L,
                    isCancelled = { cancelledFlag.get() },
                    onBeforePublishForTest = {
                        // Catch InterruptedException from Future.cancel(true) and keep waiting
                        // until the test explicitly releases allowPublishLatch so publish() is guaranteed to run.
                        while (true) {
                            try {
                                if (allowPublishLatch.await(3, java.util.concurrent.TimeUnit.SECONDS)) {
                                    break
                                }
                                break
                            } catch (_: InterruptedException) {
                                // Continue waiting for allowPublishLatch after clearing interrupt status
                            }
                        }
                    }
                )
            } catch (_: kotlinx.coroutines.CancellationException) {
                // expected
            }
        }
        callerThread.start()
        assertTrue("Opener must open stream", openedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))

        // Caller cancels while worker holds the opened stream prior to publishing
        cancelledFlag.set(true)
        callerThread.join(3_000L)
        assertFalse("Caller must exit promptly upon cancellation", callerThread.isAlive)
        assertEquals("Stream must not be closed before worker publishes", 0, closeCountA.get())

        // Now allow worker to attempt publish -> atomic handoff sees ABANDONED and closes streamA exactly once
        allowPublishLatch.countDown()
        assertTrue("Worker must close streamA upon late publish", closedLatch.await(3, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("Stream must be closed EXACTLY ONCE when cancelled before publish", 1, closeCountA.get())

        // Case B: Worker publishes stream FIRST, then caller abandons without claiming -> abandon() closes stream exactly once
        val closeCountB = java.util.concurrent.atomic.AtomicInteger(0)
        val streamB = object : java.io.InputStream() {
            override fun read(): Int = -1
            override fun close() {
                closeCountB.incrementAndGet()
            }
        }
        val handoff = ExternalIntentGuard.StreamHandoff()
        assertTrue(handoff.publish(streamB))
        handoff.abandon()
        handoff.abandon() // idempotent
        assertNull(handoff.claim())
        assertEquals("Stream must be closed EXACTLY ONCE when abandoned after publish", 1, closeCountB.get())
    }
}
