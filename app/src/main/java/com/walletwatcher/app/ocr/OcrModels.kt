package com.walletwatcher.app.ocr

/**
 * Closed-set diagnostic codes for OCR and external share/file intake.
 * No raw text, file name, URI, merchant, or native exception text may ever be appended.
 */
enum class OcrDiagCode(val code: String) {
    OK("ocr_ok"),
    BUDGET_BYTES_EXCEEDED("ocr_budget_bytes_exceeded"),
    BUDGET_PIXELS_EXCEEDED("ocr_budget_pixels_exceeded"),
    BUDGET_ASPECT_EXCEEDED("ocr_budget_aspect_exceeded"),
    BUDGET_BATCH_EXCEEDED("ocr_budget_batch_exceeded"),
    UNSUPPORTED_IMAGE("ocr_unsupported_image"),
    BLOCKED_SENSITIVE_PAGE("ocr_blocked_sensitive_page"),
    NO_BILL_FOUND("ocr_no_bill_found"),
    ENGINE_INIT_FAILED("ocr_engine_init_failed"),
    INFERENCE_FAILED("ocr_inference_failed"),
    BUSY("ocr_busy"),
    CANCELLED("ocr_cancelled")
}

object OcrBudgetConfig {
    const val MAX_ENCODED_BYTES: Long = 20L * 1024L * 1024L
    const val MAX_SOURCE_PIXELS: Long = 40_000_000L
    const val MAX_ASPECT_RATIO: Double = 12.0
    const val MAX_DECODE_SIDE: Int = 1280
    const val MAX_DET_SIDE: Int = 960
    const val MAX_DET_BOXES: Int = 96
    const val REC_HEIGHT: Int = 48
    const val MIN_REC_WIDTH: Int = 32
    const val MAX_REC_WIDTH: Int = 1024
    const val MAX_BATCH_IMAGES: Int = 9
    const val MAX_OUTPUT_TENSOR_ELEMENTS: Long = 16_000_000L
    const val ORT_INTRA_OP_THREADS: Int = 2
    const val ORT_INTER_OP_THREADS: Int = 1
    const val IDLE_CLOSE_TIMEOUT_MS: Long = 60_000L
    const val MAX_INFLIGHT_TASKS: Int = 2
    const val STREAM_READ_TIMEOUT_MS: Long = 8_000L

    fun validateImageDimensions(width: Int, height: Int): OcrDiagCode? {
        if (width <= 0 || height <= 0) return OcrDiagCode.UNSUPPORTED_IMAGE
        val pixels = width.toLong() * height.toLong()
        if (pixels <= 0L || pixels > MAX_SOURCE_PIXELS) return OcrDiagCode.BUDGET_PIXELS_EXCEEDED
        val longer = maxOf(width, height).toDouble()
        val shorter = minOf(width, height).toDouble()
        if (shorter <= 0.0 || (longer / shorter) > MAX_ASPECT_RATIO) {
            return OcrDiagCode.BUDGET_ASPECT_EXCEEDED
        }
        return null
    }
}

/**
 * Pure JVM ARGB image container so preprocessing and ONNX inference run identically
 * on Android devices and desktop JVM unit tests.
 */
class OcrImageInput(
    val width: Int,
    val height: Int,
    val argbPixels: IntArray
) {
    init {
        require(width > 0 && height > 0) { "Invalid image size: ${width}x${height}" }
        val expected = width.toLong() * height.toLong()
        require(expected == argbPixels.size.toLong()) {
            "Pixel array size mismatch: expected=$expected actual=${argbPixels.size}"
        }
    }
}

data class OcrTextBox(
    val text: String,
    val score: Float,
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val imageWidth: Int,
    val imageHeight: Int
) {
    val centerYRatio: Float
        get() = if (imageHeight > 0) ((top + bottom) * 0.5f) / imageHeight.toFloat() else 0.5f

    val heightRatio: Float
        get() = if (imageHeight > 0) (bottom - top).coerceAtLeast(1) / imageHeight.toFloat() else 0f
}

data class OcrRecognitionResult(
    val boxes: List<OcrTextBox>,
    val elapsedMs: Long,
    val truncatedBoxes: Boolean = false
)
