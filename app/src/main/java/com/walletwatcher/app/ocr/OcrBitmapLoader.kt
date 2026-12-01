package com.walletwatcher.app.ocr

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.walletwatcher.app.core.BillImportException
import com.walletwatcher.app.core.ExternalIntentGuard
import kotlinx.coroutines.CancellationException
import kotlin.math.max

/**
 * Memory-bounded Android image decoder for manual OCR screenshot intake.
 * - Reads encoded stream up to OcrBudgetConfig.MAX_ENCODED_BYTES with hard deadline & cancellation
 *   (never trusts declared size/MIME and closes hanging provider streams).
 * - Rejects animated/unsupported magic headers (e.g. GIF).
 * - Checks pixel product (Long) and aspect ratio via inJustDecodeBounds BEFORE allocating pixels.
 * - Downsamples to MAX_DECODE_SIDE and immediately recycles Android Bitmap after copying ARGB ints.
 * - Zero disk writes.
 */
object OcrBitmapLoader {

    fun loadFromContentUri(
        resolver: ContentResolver,
        uri: Uri,
        maxEncodedBytes: Long = OcrBudgetConfig.MAX_ENCODED_BYTES,
        maxDecodeSide: Int = OcrBudgetConfig.MAX_DECODE_SIDE,
        timeoutMs: Long = OcrBudgetConfig.STREAM_READ_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false }
    ): OcrImageInput {
        val encoded = readBoundedBytes(resolver, uri, maxEncodedBytes, timeoutMs, isCancelled)
        return decodeBoundedImageBytes(encoded, maxDecodeSide)
    }

    internal fun readBoundedBytes(
        resolver: ContentResolver,
        uri: Uri,
        maxBytes: Long,
        timeoutMs: Long = OcrBudgetConfig.STREAM_READ_TIMEOUT_MS,
        isCancelled: () -> Boolean = { false }
    ): ByteArray {
        return try {
            ExternalIntentGuard.readBoundedFromOpener(
                opener = { resolver.openInputStream(uri) },
                maxBytes = maxBytes,
                timeoutMs = timeoutMs,
                isCancelled = isCancelled
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            throw OcrEngineException(OcrDiagCode.UNSUPPORTED_IMAGE, "URI permission denied", se)
        } catch (e: BillImportException) {
            val code = if (e.message?.contains("大小上限") == true) {
                OcrDiagCode.BUDGET_BYTES_EXCEEDED
            } else {
                OcrDiagCode.UNSUPPORTED_IMAGE
            }
            throw OcrEngineException(code, e.message ?: "Image stream rejected", e)
        } catch (e: Exception) {
            throw OcrEngineException(OcrDiagCode.UNSUPPORTED_IMAGE, "Failed to read image stream", e)
        }
    }

    internal fun decodeBoundedImageBytes(
        encoded: ByteArray,
        maxDecodeSide: Int = OcrBudgetConfig.MAX_DECODE_SIDE
    ): OcrImageInput {
        if (!hasSupportedStaticImageMagic(encoded)) {
            throw OcrEngineException(OcrDiagCode.UNSUPPORTED_IMAGE, "Unsupported or animated image header")
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(encoded, 0, encoded.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        OcrBudgetConfig.validateImageDimensions(rawW, rawH)?.let { err ->
            throw OcrEngineException(err, "Image dimensions rejected by budget")
        }

        var sampleSize = 1
        val longest = max(rawW, rawH)
        while ((longest / sampleSize) > maxDecodeSide * 2) {
            sampleSize *= 2
        }

        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inMutable = false
            inScaled = false
        }
        val rawBitmap = BitmapFactory.decodeByteArray(encoded, 0, encoded.size, decodeOpts)
            ?: throw OcrEngineException(OcrDiagCode.UNSUPPORTED_IMAGE, "BitmapFactory decode returned null")

        var working: Bitmap = rawBitmap
        try {
            val curLongest = max(working.width, working.height)
            if (curLongest > maxDecodeSide) {
                val scale = maxDecodeSide.toFloat() / curLongest.toFloat()
                val targetW = (working.width * scale).toInt().coerceAtLeast(1)
                val targetH = (working.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(working, targetW, targetH, true)
                if (scaled !== working) {
                    working.recycle()
                    working = scaled
                }
            }
            val w = working.width
            val h = working.height
            OcrBudgetConfig.validateImageDimensions(w, h)?.let { err ->
                throw OcrEngineException(err, "Decoded image rejected by budget")
            }
            val pixels = IntArray(w * h)
            working.getPixels(pixels, 0, w, 0, 0, w, h)
            return OcrImageInput(w, h, pixels)
        } finally {
            if (!working.isRecycled) {
                working.recycle()
            }
        }
    }

    /**
     * Sniffs image magic bytes rather than trusting MIME type or file extension.
     * Supports PNG, JPEG, WebP, and BMP; explicitly rejects GIF animations and non-image payloads.
     */
    internal fun hasSupportedStaticImageMagic(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() &&
            bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()
        ) return true
        // JPEG: FF D8 FF
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() &&
            bytes[2] == 0xFF.toByte()
        ) return true
        // WebP: RIFF....WEBP (reject animated ANIM chunk)
        if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
            bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() &&
            bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            val probeLen = minOf(bytes.size, 64)
            val headerStr = String(bytes, 0, probeLen, Charsets.ISO_8859_1)
            return !headerStr.contains("ANIM")
        }
        // BMP: BM
        if (bytes[0] == 'B'.code.toByte() && bytes[1] == 'M'.code.toByte()) return true
        return false
    }
}
