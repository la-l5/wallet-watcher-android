package com.walletwatcher.app.debug

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import com.walletwatcher.app.WalletApp
import com.walletwatcher.app.core.RawNotification
import com.walletwatcher.app.core.ScreenBillParser

/**
 * Debug-only instrumentation entry point for Maestro E2E tests.
 * Lives strictly under src/debug so it is never compiled into Release APK/DEX/Manifest.
 * Seeds the synthetic 65.45 cross-channel NEEDS_REVIEW fixture solely through LedgerEngine's
 * normal ingestNotification + flushExpired pipeline (no direct SQLite writes, no production Intent).
 */
class DebugE2eSeedInstrumentation : Instrumentation() {

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            // Ensure Application.onCreate() has finished on the main thread before accessing WalletApp.engine
            runOnMainSync { }
            val app = targetContext.applicationContext as WalletApp
            app.engine.clearAllData()

            val now = System.currentTimeMillis()
            val monthStartMs = java.util.Calendar.getInstance().apply {
                timeInMillis = now
                set(java.util.Calendar.DAY_OF_MONTH, 1)
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }.timeInMillis
            val baseTime = maxOf(monthStartMs + 1_000L, now - 60_000L)
            val secondTime = minOf(now, baseTime + 25_000L)
            app.engine.ingestNotification(
                RawNotification(
                    appPackage = ScreenBillParser.PKG_ALIPAY,
                    appName = "支付宝",
                    title = "支付宝支付成功",
                    content = "支付宝支付成功，商户：合成商户甲，实付65.45元",
                    timestampMs = baseTime,
                    notificationId = "e2e-eq-1",
                    merchantOverride = "合成商户甲"
                )
            )
            app.engine.flushExpired(forceAll = true)

            app.engine.ingestNotification(
                RawNotification(
                    appPackage = "com.chinamworld.main",
                    appName = "中国建设银行",
                    title = "动账通知",
                    content = "您尾号1234储蓄卡向合成收单网络科技有限公司支出人民币65.45元",
                    timestampMs = secondTime,
                    notificationId = "e2e-eq-2"
                )
            )
            app.engine.flushExpired(forceAll = true)

            val summary = app.engine.getSummary()
            result.putInt("recordedCount", summary.recordedCount)
            result.putInt("needsReviewCount", summary.needsReviewCount)
            finish(Activity.RESULT_OK, result)
        } catch (t: Throwable) {
            result.putString("error", "${t.javaClass.simpleName}: ${t.message}")
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
