package com.walletwatcher.app.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.Closeable
import java.nio.FloatBuffer
import java.util.Collections
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

fun interface OcrAssetProvider {
    fun readAssetBytes(assetName: String): ByteArray
}

class OcrEngineException(
    val diagCode: OcrDiagCode,
    message: String,
    cause: Throwable? = null
) : RuntimeException(message, cause)

/**
 * Pure offline ONNX Runtime PP-OCRv4 Mobile engine.
 * - Single bounded serial worker manages lazy initialization, inference, and generation-checked idle release.
 * - Never closes OrtSession while native run() is in flight.
 * - Explicit try/finally cleanup for every OnnxTensor, OrtSession.Result, and partial init failure.
 * - Zero network calls, zero disk writes, zero raw text logging.
 */
class OfflineOcrEngine(
    private val assetProvider: OcrAssetProvider,
    private val idleCloseTimeoutMs: Long = OcrBudgetConfig.IDLE_CLOSE_TIMEOUT_MS,
    private val intraOpThreads: Int = OcrBudgetConfig.ORT_INTRA_OP_THREADS
) : Closeable {

    private val worker: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "ww-offline-ocr").apply { isDaemon = true }
    }

    private val closed = AtomicBoolean(false)
    private val activeTasks = AtomicInteger(0)
    private val sessionGeneration = AtomicLong(0L)

    // Owned exclusively by `worker` thread
    private var ortEnv: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var dictionary: List<String>? = null
    private var detInputName: String = "x"
    private var recInputName: String = "x"
    private var idleCloseFuture: ScheduledFuture<*>? = null

    fun recognize(
        image: OcrImageInput,
        isCancelled: () -> Boolean = { false }
    ): OcrRecognitionResult {
        if (closed.get() || isCancelled()) {
            throw OcrEngineException(OcrDiagCode.CANCELLED, "OCR engine closed or cancelled")
        }
        OcrBudgetConfig.validateImageDimensions(image.width, image.height)?.let { err ->
            throw OcrEngineException(err, "Image exceeds OCR budget")
        }
        // Strictly bound in-flight + queued OCR work so rapid bursts never pile up in the worker queue
        val slot = activeTasks.incrementAndGet()
        if (slot > OcrBudgetConfig.MAX_INFLIGHT_TASKS) {
            activeTasks.decrementAndGet()
            throw OcrEngineException(OcrDiagCode.BUSY, "OCR worker queue is full")
        }
        return try {
            val future = worker.submit(Callable {
                cancelPendingIdleCloseLocked()
                try {
                    if (isCancelled()) {
                        throw OcrEngineException(OcrDiagCode.CANCELLED, "OCR cancelled before run")
                    }
                    runInferenceOnWorker(image, isCancelled)
                } finally {
                    scheduleIdleCloseLocked()
                }
            })
            future.get()
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            if (cause is OcrEngineException) throw cause
            throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "OCR inference failed", cause)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw OcrEngineException(OcrDiagCode.CANCELLED, "OCR interrupted", e)
        } finally {
            activeTasks.decrementAndGet()
        }
    }

    fun releaseSessionsNow() {
        if (closed.get()) return
        runCatching {
            worker.submit {
                if (activeTasks.get() == 0) {
                    releaseSessionsLocked()
                }
            }.get(5, TimeUnit.SECONDS)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching {
            worker.submit {
                cancelPendingIdleCloseLocked()
                releaseSessionsLocked()
            }.get(5, TimeUnit.SECONDS)
        }
        worker.shutdown()
    }

    internal fun isSessionLoadedForTest(): Boolean {
        if (closed.get()) return false
        return runCatching {
            worker.submit(Callable { detSession != null && recSession != null }).get(2, TimeUnit.SECONDS)
        }.getOrDefault(false)
    }

    private fun ensureInitializedLocked() {
        if (detSession != null && recSession != null && dictionary != null) return
        var createdDet: OrtSession? = null
        var createdRec: OrtSession? = null
        try {
            val env = ortEnv ?: OrtEnvironment.getEnvironment().also {
                it.setTelemetry(false)
                ortEnv = it
            }
            val dictBytes = assetProvider.readAssetBytes(ASSET_DICT)
            val dictLines = String(dictBytes, Charsets.UTF_8)
                .replace("\r\n", "\n")
                .replace("\r", "\n")
                .split('\n')
                .filter { it.isNotEmpty() }
            if (dictLines.isEmpty()) {
                throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Empty OCR dictionary")
            }

            val detBytes = assetProvider.readAssetBytes(ASSET_DET_MODEL)
            val recBytes = assetProvider.readAssetBytes(ASSET_REC_MODEL)

            OrtSession.SessionOptions().use { opts ->
                opts.setIntraOpNumThreads(intraOpThreads.coerceIn(1, 4))
                opts.setInterOpNumThreads(OcrBudgetConfig.ORT_INTER_OP_THREADS)
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                createdDet = env.createSession(detBytes, opts)
                createdRec = env.createSession(recBytes, opts)
            }

            detSession = createdDet
            recSession = createdRec
            dictionary = dictLines
            detInputName = createdDet?.inputNames?.firstOrNull() ?: "x"
            recInputName = createdRec?.inputNames?.firstOrNull() ?: "x"
            sessionGeneration.incrementAndGet()
        } catch (e: Throwable) {
            runCatching { createdRec?.close() }
            runCatching { createdDet?.close() }
            if (e is OcrEngineException) throw e
            throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Failed to initialize OCR sessions", e)
        }
    }

    private fun runInferenceOnWorker(
        image: OcrImageInput,
        isCancelled: () -> Boolean
    ): OcrRecognitionResult {
        val startNs = System.nanoTime()
        if (isCancelled()) {
            throw OcrEngineException(OcrDiagCode.CANCELLED, "OCR cancelled")
        }
        ensureInitializedLocked()

        val env = ortEnv ?: throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Missing OrtEnvironment")
        val det = detSession ?: throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Missing det session")
        val rec = recSession ?: throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Missing rec session")
        val dict = dictionary ?: throw OcrEngineException(OcrDiagCode.ENGINE_INIT_FAILED, "Missing dictionary")

        // 1. Detection
        val detInput = PaddleOcrPostProcessor.prepareDetInput(image)
        val detShape = longArrayOf(1L, 3L, detInput.resizedHeight.toLong(), detInput.resizedWidth.toLong())
        val probMap: FloatArray
        val outH: Int
        val outW: Int

        OnnxTensor.createTensor(env, FloatBuffer.wrap(detInput.data), detShape).use { tensor ->
            det.run(Collections.singletonMap(detInputName, tensor)).use { result ->
                val outTensor = result[0] as? OnnxTensor
                    ?: throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Det output is not tensor")
                val shape = outTensor.info.shape
                validateTensorElements(shape)
                if (shape.size != 4 || shape[0] != 1L || shape[1] != 1L) {
                    throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Unexpected det output shape")
                }
                outH = shape[2].toInt()
                outW = shape[3].toInt()
                val buf = outTensor.floatBuffer
                probMap = FloatArray(buf.remaining())
                buf.get(probMap)
            }
        }

        val (boxes, truncated) = PaddleOcrPostProcessor.extractDetBoxes(
            probMap = probMap,
            mapWidth = outW,
            mapHeight = outH,
            srcWidth = image.width,
            srcHeight = image.height
        )

        // 2. Recognition (serial crop-by-crop to keep peak memory strictly bounded)
        val recognized = ArrayList<OcrTextBox>(boxes.size)
        for (box in boxes) {
            if (isCancelled()) {
                throw OcrEngineException(OcrDiagCode.CANCELLED, "OCR cancelled during recognition")
            }
            val recInput = PaddleOcrPostProcessor.prepareRecInput(image, box)
            val recShape = longArrayOf(1L, 3L, recInput.height.toLong(), recInput.width.toLong())
            OnnxTensor.createTensor(env, FloatBuffer.wrap(recInput.data), recShape).use { tensor ->
                rec.run(Collections.singletonMap(recInputName, tensor)).use { result ->
                    val outTensor = result[0] as? OnnxTensor
                        ?: throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Rec output is not tensor")
                    val shape = outTensor.info.shape
                    validateTensorElements(shape)
                    if (shape.size != 3 || shape[0] != 1L) {
                        throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Unexpected rec output shape")
                    }
                    val timeSteps = shape[1].toInt()
                    val numClasses = shape[2].toInt()
                    val buf = outTensor.floatBuffer
                    val logits = Array(timeSteps) { FloatArray(numClasses) }
                    for (t in 0 until timeSteps) {
                        buf.get(logits[t])
                    }
                    val (text, score) = PaddleOcrPostProcessor.decodeCtcGreedy(logits, dict)
                    if (text.isNotBlank() && score >= MIN_REC_SCORE) {
                        recognized.add(
                            OcrTextBox(
                                text = text,
                                score = score,
                                left = box.left,
                                top = box.top,
                                right = box.right,
                                bottom = box.bottom,
                                imageWidth = image.width,
                                imageHeight = image.height
                            )
                        )
                    }
                }
            }
        }

        val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(1L)
        return OcrRecognitionResult(
            boxes = recognized,
            elapsedMs = elapsedMs,
            truncatedBoxes = truncated
        )
    }

    private fun validateTensorElements(shape: LongArray) {
        var total = 1L
        for (dim in shape) {
            if (dim <= 0L) {
                throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Non-positive tensor dimension")
            }
            if (total > OcrBudgetConfig.MAX_OUTPUT_TENSOR_ELEMENTS / dim) {
                throw OcrEngineException(OcrDiagCode.INFERENCE_FAILED, "Tensor element budget exceeded")
            }
            total *= dim
        }
    }

    private fun cancelPendingIdleCloseLocked() {
        idleCloseFuture?.cancel(false)
        idleCloseFuture = null
    }

    private fun scheduleIdleCloseLocked() {
        if (idleCloseTimeoutMs <= 0L || closed.get()) return
        val expectedGen = sessionGeneration.get()
        idleCloseFuture = worker.schedule({
            if (!closed.get() && activeTasks.get() == 0 && sessionGeneration.get() == expectedGen) {
                releaseSessionsLocked()
            }
        }, idleCloseTimeoutMs, TimeUnit.MILLISECONDS)
    }

    private fun releaseSessionsLocked() {
        cancelPendingIdleCloseLocked()
        runCatching { recSession?.close() }
        runCatching { detSession?.close() }
        recSession = null
        detSession = null
        sessionGeneration.incrementAndGet()
    }

    companion object {
        const val ASSET_DET_MODEL = "ocr/ch_PP-OCRv4_det_infer.onnx"
        const val ASSET_REC_MODEL = "ocr/ch_PP-OCRv4_rec_infer.onnx"
        const val ASSET_DICT = "ocr/ppocr_keys_v1.txt"
        private const val MIN_REC_SCORE = 0.48f
    }
}
