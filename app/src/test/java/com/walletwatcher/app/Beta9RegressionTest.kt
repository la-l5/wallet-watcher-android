package com.walletwatcher.app

import com.walletwatcher.app.core.AuditLogEntry
import com.walletwatcher.app.core.DiagnosticEnvSnapshot
import com.walletwatcher.app.core.DiagnosticLogBuffer
import com.walletwatcher.app.core.ExternalIntentGuard
import com.walletwatcher.app.core.LedgerEngine
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillParser
import com.walletwatcher.app.core.TxDirection
import com.walletwatcher.app.ui.PermissionRouter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId

class Beta9RegressionTest {

    @Test
    fun diagnosticBundleExportsAllProductionStagesAndMimeAliasesWithoutPii() {
        val buf = DiagnosticLogBuffer(nowProvider = { 1_700_000_000_000L })
        buf.record(
            category = "A11Y",
            action = "SCAN",
            fields = mapOf(
                "pkgBucket" to "ALIPAY",
                "stage" to "no_anchor",
                "windowBucket" to "BillDetailUI",
                "visitedNodes" to 42,
                "textCount" to 18,
                "elapsedMs" to 25,
                "secretLeak" to "合成敏感商户名"
            )
        )
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE_IGNORED",
            fields = mapOf(
                "intentAction" to "android.intent.action.VIEW",
                "mime" to "application/x-excel",
                "scheme" to "file",
                "stage" to "no_uri"
            )
        )
        buf.record(
            category = "INTENT",
            action = "EXTERNAL_INTAKE",
            fields = mapOf(
                "intentAction" to "android.intent.action.SEND",
                "mime" to "application/csv",
                "scheme" to "content",
                "uriCount" to 1
            )
        )

        val env = DiagnosticEnvSnapshot(
            versionName = "0.2.0-beta.9",
            versionCode = 10,
            androidSdk = 34,
            manufacturer = "SYNTH_OEM",
            model = "SYNTH-01",
            listenerConnected = true,
            accessibilityConnected = true,
            ignoringBatteryOpt = true,
            aiMode = "local",
            totalActiveTx = 5,
            needsReviewTx = 0,
            ignoredTx = 0,
            lastExitReason = "无历史"
        )
        val productionStages = listOf(
            "ACCESSIBILITY", "AI_DECISION", "BILL_IMPORT", "BILL_MERGE", "CAPTURE", "CONFIG",
            "CROSS_CHANNEL_REVIEW", "DEDUP_MERGE", "MIRROR_NETTING", "OCR_COMMIT", "OCR_DIAG",
            "OCR_MERGE", "OFFLINE_QUEUE", "OFFLINE_REPLAY", "RESTORE_REPLAY_ERR", "SANITIZE",
            "SCREEN_BACKFILL", "SCREEN_DIAG", "SCREEN_SKIP", "SERVICE", "SPLIT_LINK", "UNPACK",
            "USER_EDIT", "USER_IGNORE", "USER_RESCUE", "USER_RULE"
        )
        val audits = productionStages.mapIndexed { idx, stage ->
            AuditLogEntry(idx.toLong() + 1L, 1_700_000_000_000L + idx * 1000L, stage, "内部文本绝不导出_$idx", "")
        }

        val report = buf.formatDiagnosticBundle(env, "", audits)
        assertTrue(report.contains("[A11Y] SCAN pkgBucket=ALIPAY stage=no_anchor windowBucket=BillDetailUI visitedNodes=42 textCount=18 elapsedMs=25"))
        assertTrue(report.contains("[INTENT] EXTERNAL_INTAKE_IGNORED intentAction=ACTION_VIEW mime=EXCEL scheme=FILE stage=no_uri"))
        assertTrue(report.contains("[INTENT] EXTERNAL_INTAKE intentAction=ACTION_SEND mime=CSV scheme=CONTENT uriCount=1"))
        assertEquals("CSV", DiagnosticLogBuffer.classifyMimeCategory("text/x-comma-separated-values"))
        assertEquals("EXCEL", DiagnosticLogBuffer.classifyMimeCategory("application/msexcel"))
        for (stage in productionStages) {
            assertTrue("Missing stage $stage in report", report.contains("[$stage]"))
        }
        assertFalse("Real production stages must never flatten into OTHER_STAGE", report.contains("OTHER_STAGE"))
        assertFalse("Arbitrary PII fields must never leak", report.contains("合成敏感商户名"))
        assertFalse("Audit message raw text must never leak", report.contains("内部文本绝不导出"))
    }

    @Test
    fun bankCreditSmsWithBrandOrGreetingRemarksIsRecordedWhilePromoRedPacketSmsIsRejected() {
        var clock = 1_700_003_000_000L
        val store = LedgerEngineCoreTest.InMemoryLedgerStore()
        val engine = LedgerEngine(
            store = store,
            nowProvider = { clock },
            forceLocalOnly = true
        )

        // 1. Standard salary credit + remark containing consumer brand & red-packet words -> MUST record INCOME
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "95533",
                content = "您尾号1234储蓄卡薪资入账人民币5200.00元，备注：美团节日红包",
                timestampMs = clock,
                sourceType = "sms",
                notificationId = "sms-salary-brand-remark"
            )
        )
        // 2. Standard generic credit ("已入账") + remark containing consumer brand & red-packet words -> MUST record INCOME
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "95588",
                content = "您尾号5678账户已入账80.00元，附言：美团节日红包",
                timestampMs = clock + 15_000L,
                sourceType = "sms",
                notificationId = "sms-credit-brand-remark"
            )
        )
        // 3. Standard payroll credit + greeting phrase "向您发来" -> MUST record INCOME
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "95555",
                content = "您尾号9012储蓄卡代发工资入账人民币5200.00元，附言：向您发来节日祝福",
                timestampMs = clock + 30_000L,
                sourceType = "sms",
                notificationId = "sms-payroll-greeting-remark"
            )
        )

        // 4. Genuine consumer promo red-packet SMS (including "红包已入账" / "红包已存入" variants) -> MUST reject
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "10690000",
                content = "【淘宝】您有15.00元红包已到账，快去下单使用",
                timestampMs = clock + 45_000L,
                sourceType = "sms",
                notificationId = "sms-promo-tb"
            )
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "10690001",
                content = "【美团】收到7.00元红包，今日有效",
                timestampMs = clock + 60_000L,
                sourceType = "sms",
                notificationId = "sms-promo-mt"
            )
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "10690002",
                content = "【美团】您的专享红包已入账7.00元，今日有效",
                timestampMs = clock + 65_000L,
                sourceType = "sms",
                notificationId = "sms-promo-mt-credited"
            )
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "10690003",
                content = "【淘宝】购物红包已入账人民币7.00元，今日有效",
                timestampMs = clock + 68_000L,
                sourceType = "sms",
                notificationId = "sms-promo-tb-credited"
            )
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.hihonor.mms",
                appName = "短信",
                title = "10690004",
                content = "【京东】您的现金红包已存入7.00元，今日有效",
                timestampMs = clock + 70_000L,
                sourceType = "sms",
                notificationId = "sms-promo-jd-deposited"
            )
        )
        // 5. Non-transactional Alipay job / greeting message -> MUST reject
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.eg.android.AlipayGphone",
                appName = "支付宝",
                title = "消息提醒",
                content = "你发来一份岗位信息，月薪4500.00元",
                timestampMs = clock + 75_000L,
                sourceType = "notification",
                notificationId = "ali-job-msg"
            )
        )
        engine.ingestNotification(
            RawNotification(
                appPackage = "com.eg.android.AlipayGphone",
                appName = "支付宝",
                title = "消息提醒",
                content = "向您发来新消息，参考薪资4500.00元",
                timestampMs = clock + 90_000L,
                sourceType = "notification",
                notificationId = "ali-greeting-msg"
            )
        )

        clock += 120_000L
        engine.flushExpired(forceAll = true, nowMs = clock)

        val txs = store.listTransactions().sortedBy { it.occurredAtMs }
        assertEquals("All 3 real bank credits must be recorded while promo/noise are rejected", 3, txs.size)
        assertEquals(listOf(TxDirection.INCOME, TxDirection.INCOME, TxDirection.INCOME), txs.map { it.direction })
        assertEquals(listOf(520_000L, 8_000L, 520_000L), txs.map { it.amountMinor })
    }

    @Test
    fun externalIntentAuthorityGuardRejectsMultiUserOwnProviderAndNonContentSchemes() {
        val ownAuthority = "com.walletwatcher.app.fileprovider"

        // Reject direct own provider (exact and mixed case)
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = ownAuthority,
                host = ownAuthority,
                ownFileProviderAuthority = ownAuthority
            )
        )
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = "COM.WALLETWATCHER.APP.FILEPROVIDER",
                host = "COM.WALLETWATCHER.APP.FILEPROVIDER",
                ownFileProviderAuthority = ownAuthority
            )
        )
        // Reject Android multi-user userId@authority forms (both own and arbitrary userInfo)
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = "0@$ownAuthority",
                host = ownAuthority,
                ownFileProviderAuthority = ownAuthority
            )
        )
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = "10@$ownAuthority",
                host = ownAuthority,
                ownFileProviderAuthority = ownAuthority
            )
        )
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = "0@com.tencent.mm.external.fileprovider",
                host = "com.tencent.mm.external.fileprovider",
                ownFileProviderAuthority = ownAuthority
            )
        )
        // Reject non-content schemes
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "file",
                authority = "",
                host = "",
                ownFileProviderAuthority = ownAuthority
            )
        )
        assertFalse(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "https",
                authority = "example.com",
                host = "example.com",
                ownFileProviderAuthority = ownAuthority
            )
        )
        // Allow genuine third-party content provider authority
        assertTrue(
            ExternalIntentGuard.isSafeExternalContentAuthority(
                scheme = "content",
                authority = "com.tencent.mm.external.fileprovider",
                host = "com.tencent.mm.external.fileprovider",
                ownFileProviderAuthority = ownAuthority
            )
        )
    }

    @Test
    fun screenBillParserCleansTrailingChevronFromSyntheticBillDetail() {
        assertEquals("花呗", ScreenBillParser.cleanPaymentMethodValue("花呗>"))
        assertEquals("零钱通", ScreenBillParser.cleanPaymentMethodValue("零钱通 › "))
        assertEquals("合成银行(1234)", ScreenBillParser.cleanPaymentMethodValue("合成银行(1234)→"))

        val capture = ScreenBillParser.parse(
            packageName = ScreenBillParser.PKG_ALIPAY,
            className = "com.alipay.mobile.bill.detail.BillDetailActivity",
            rawTexts = listOf(
                "账单详情",
                "合成电商平台商户",
                "-123.45",
                "交易成功",
                "支付时间",
                "2025-01-15 10:20:30",
                "付款方式",
                "花呗 >",
                "商品说明",
                "商户单号SYNTHORDER202501150000123456"
            ),
            hasPasswordField = false,
            observedAtMs = 1_736_907_630_000L,
            zoneId = ZoneId.of("Asia/Shanghai")
        )
        assertNotNull(capture)
        assertEquals("花呗", capture!!.paymentMethod)
        assertEquals(12345L, capture.amountMinor)
        assertEquals("合成电商平台商户", capture.merchant)
    }

    @Test
    fun permissionRouterAutoSkipsAlreadyGrantedPermissions() {
        val pending = PermissionRouter.filterPendingPermissionKeys(
            listOf(
                "notify_listener" to true,
                "battery_opt" to true,
                "oem_autostart" to false,
                "post_notifications" to false,
                "install_unknown_apps" to true
            )
        )
        assertEquals(listOf("oem_autostart", "post_notifications"), pending)
    }
}
