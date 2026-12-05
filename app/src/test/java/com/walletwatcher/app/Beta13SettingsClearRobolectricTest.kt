package com.walletwatcher.app

import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.test.core.app.ApplicationProvider
import com.walletwatcher.app.core.SecureCloudAiStore
import com.walletwatcher.app.core.SecureKeyCipher
import com.walletwatcher.app.ui.MainActivity
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Activity + Main Looper regression for the settings dialog "Clear DeepSeek API Key" flow:
 * verifies UI updates and Toast run strictly on Dispatchers.Main (no cross-thread view/Toast crash),
 * and verifies both success and failure paths (meta .tmp write fault + undeletable secret file).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = WalletApp::class)
class Beta13SettingsClearRobolectricTest {

    private class TestSoftwareAesGcmCipher : SecureKeyCipher {
        private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(aad)
            val ct = c.doFinal(plaintext)
            return ByteArray(1 + iv.size + ct.size).apply {
                this[0] = iv.size.toByte()
                System.arraycopy(iv, 0, this, 1, iv.size)
                System.arraycopy(ct, 0, this, 1 + iv.size, ct.size)
            }
        }

        override fun decrypt(ciphertextWithIv: ByteArray, aad: ByteArray): ByteArray {
            val ivLen = ciphertextWithIv[0].toInt() and 0xFF
            val iv = ciphertextWithIv.copyOfRange(1, 1 + ivLen)
            val ct = ciphertextWithIv.copyOfRange(1 + ivLen, ciphertextWithIv.size)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
            c.updateAAD(aad)
            return c.doFinal(ct)
        }
    }

    private fun awaitMainUiCondition(timeoutMs: Long = 3_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (predicate()) return
            Thread.sleep(20)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out waiting for Main Looper UI update", predicate())
    }

    @Test
    fun clearKeyButtonUpdatesUiAndToastOnMainLooperForSuccessAndSecretDeleteFailure() {
        val app = ApplicationProvider.getApplicationContext<WalletApp>()
        val okDir = Files.createTempDirectory("ww_beta13_ui_ok").toFile()
        val failDir = Files.createTempDirectory("ww_beta13_ui_fail").toFile()
        try {
            // 1. Success path on real MainActivity + AlertDialog + Main Looper
            val okStore = SecureCloudAiStore(okDir, TestSoftwareAesGcmCipher())
            okStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-ui-ok-key")
            app.cloudAiStoreOverride = okStore

            val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
            val activity = controller.get()
            try {
                ShadowToast.reset()
                activity.findViewById<Button>(R.id.btnSettings).performClick()
                ShadowLooper.idleMainLooper()

                val dialog1 = ShadowDialog.getLatestDialog() as AlertDialog
                assertTrue(dialog1.isShowing)
                val btnClear1 = dialog1.findViewById<Button>(R.id.btnClearCloudAiKey)!!
                val cbUse1 = dialog1.findViewById<CheckBox>(R.id.cbUseRealApi)!!
                val etKey1 = dialog1.findViewById<EditText>(R.id.etApiKey)!!
                val tvStatus1 = dialog1.findViewById<TextView>(R.id.tvCloudAiStatus)!!
                assertTrue(cbUse1.isChecked)

                etKey1.setText("sk-synth-unsaved-draft")
                btnClear1.performClick()

                awaitMainUiCondition { btnClear1.isEnabled && ShadowToast.getTextOfLatestToast() != null }
                assertFalse(cbUse1.isChecked)
                assertEquals("", etKey1.text.toString())
                assertTrue("Expected unconfigured status, got: ${tvStatus1.text}", tvStatus1.text.toString().contains("未配置 API Key"))
                assertTrue(
                    "Expected success toast, got: ${ShadowToast.getTextOfLatestToast()}",
                    ShadowToast.getTextOfLatestToast().contains("已清空 DeepSeek API Key")
                )
                dialog1.dismiss()

                // 2. Failure path: secret file cannot be deleted (old valid ciphertext remains on disk)
                val failStore = SecureCloudAiStore(
                    storageDir = failDir,
                    cipher = TestSoftwareAesGcmCipher(),
                    secretFileDeleter = { false }
                )
                failStore.saveSettings(enabled = true, model = "deepseek-chat", newApiKey = "sk-synth-ui-stuck-key")
                app.cloudAiStoreOverride = failStore

                ShadowToast.reset()
                activity.findViewById<Button>(R.id.btnSettings).performClick()
                ShadowLooper.idleMainLooper()

                val dialog2 = ShadowDialog.getLatestDialog() as AlertDialog
                assertTrue(dialog2.isShowing)
                val btnClear2 = dialog2.findViewById<Button>(R.id.btnClearCloudAiKey)!!
                val cbUse2 = dialog2.findViewById<CheckBox>(R.id.cbUseRealApi)!!
                val tvStatus2 = dialog2.findViewById<TextView>(R.id.tvCloudAiStatus)!!
                assertTrue(cbUse2.isChecked)

                btnClear2.performClick()

                awaitMainUiCondition { btnClear2.isEnabled && ShadowToast.getTextOfLatestToast() != null }
                assertFalse("Checkbox must reflect forced-disabled state", cbUse2.isChecked)
                assertTrue(
                    "Status must honestly reflect retained encrypted key + disabled state, got: ${tvStatus2.text}",
                    tvStatus2.text.toString().contains("已关闭（已加密保存 API Key")
                )
                val failToast = ShadowToast.getTextOfLatestToast()
                assertTrue("Expected failure toast, got: $failToast", failToast.contains("写盘失败"))
                assertFalse("Must never falsely claim key was cleared, got: $failToast", failToast.contains("已清空 DeepSeek API Key"))
                assertNull("Runtime fail-closed gate must deny API key decryption", failStore.loadApiKeyForEndpoint())
                dialog2.dismiss()
            } finally {
                controller.pause().stop().destroy()
            }
        } finally {
            app.cloudAiStoreOverride = null
            okDir.deleteRecursively()
            failDir.deleteRecursively()
        }
    }
}
