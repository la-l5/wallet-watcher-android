package com.walletwatcher.app.ocr

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class DetInputTensor(
    val data: FloatArray,
    val resizedWidth: Int,
    val resizedHeight: Int,
    val scaleX: Float,
    val scaleY: Float
)

internal data class DetBox(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
    val score: Float
)

internal data class RecInputTensor(
    val data: FloatArray,
    val width: Int,
    val height: Int
)

/**
 * Pure Kotlin PP-OCRv4 Mobile preprocessing & postprocessing (zero OpenCV / zero NDK):
 * - DBNet resize (multiple of 32) & ImageNet BGR normalization
 * - Probability map thresholding, 8-connected component AABB extraction, DBNet unclip expansion
 * - Line-aware reading-order sorting (top-to-bottom, left-to-right)
 * - Fixed-height 48 dynamic-width crop normalization & CTC greedy decoding
 */
object PaddleOcrPostProcessor {

    private const val DET_MEAN_B = 0.485f
    private const val DET_MEAN_G = 0.456f
    private const val DET_MEAN_R = 0.406f
    private const val DET_STD_B = 0.229f
    private const val DET_STD_G = 0.224f
    private const val DET_STD_R = 0.225f

    private const val DET_THRESH = 0.30f
    private const val DET_BOX_THRESH = 0.50f
    private const val DET_UNCLIP_RATIO = 1.65f
    private const val MIN_COMPONENT_PIXELS = 6

    internal fun prepareDetInput(
        image: OcrImageInput,
        maxSide: Int = OcrBudgetConfig.MAX_DET_SIDE
    ): DetInputTensor {
        val srcW = image.width
        val srcH = image.height
        val longest = max(srcW, srcH)
        val ratio = if (longest > maxSide) maxSide.toFloat() / longest.toFloat() else 1f

        val targetW = (((srcW * ratio) / 32f).roundToInt().coerceAtLeast(1)) * 32
        val targetH = (((srcH * ratio) / 32f).roundToInt().coerceAtLeast(1)) * 32

        val planeSize = targetW * targetH
        val tensor = FloatArray(3 * planeSize)
        val pixels = image.argbPixels

        val invScaleX = srcW.toFloat() / targetW.toFloat()
        val invScaleY = srcH.toFloat() / targetH.toFloat()

        for (y in 0 until targetH) {
            val sy = min(srcH - 1, (y * invScaleY).toInt())
            val srcRowOffset = sy * srcW
            val dstRowOffset = y * targetW
            for (x in 0 until targetW) {
                val sx = min(srcW - 1, (x * invScaleX).toInt())
                val argb = pixels[srcRowOffset + sx]
                val r = ((argb ushr 16) and 0xFF) / 255f
                val g = ((argb ushr 8) and 0xFF) / 255f
                val b = (argb and 0xFF) / 255f
                val idx = dstRowOffset + x
                tensor[idx] = (b - DET_MEAN_B) / DET_STD_B
                tensor[planeSize + idx] = (g - DET_MEAN_G) / DET_STD_G
                tensor[2 * planeSize + idx] = (r - DET_MEAN_R) / DET_STD_R
            }
        }

        return DetInputTensor(
            data = tensor,
            resizedWidth = targetW,
            resizedHeight = targetH,
            scaleX = srcW.toFloat() / targetW.toFloat(),
            scaleY = srcH.toFloat() / targetH.toFloat()
        )
    }

    internal fun extractDetBoxes(
        probMap: FloatArray,
        mapWidth: Int,
        mapHeight: Int,
        srcWidth: Int,
        srcHeight: Int,
        maxBoxes: Int = OcrBudgetConfig.MAX_DET_BOXES
    ): Pair<List<DetBox>, Boolean> {
        val total = mapWidth * mapHeight
        if (total <= 0 || probMap.size < total) return emptyList<DetBox>() to false

        val visited = BooleanArray(total)
        val queue = IntArray(total)
        val rawBoxes = ArrayList<DetBox>(32)

        val scaleX = srcWidth.toFloat() / mapWidth.toFloat()
        val scaleY = srcHeight.toFloat() / mapHeight.toFloat()

        for (startIdx in 0 until total) {
            if (visited[startIdx] || probMap[startIdx] < DET_THRESH) continue

            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var minX = mapWidth
            var maxX = 0
            var minY = mapHeight
            var maxY = 0
            var count = 0
            var probSum = 0f

            while (head < tail) {
                val cur = queue[head++]
                val cy = cur / mapWidth
                val cx = cur - cy * mapWidth
                if (cx < minX) minX = cx
                if (cx > maxX) maxX = cx
                if (cy < minY) minY = cy
                if (cy > maxY) maxY = cy
                count++
                probSum += probMap[cur]

                // 8-connected neighbors
                for (dy in -1..1) {
                    val ny = cy + dy
                    if (ny < 0 || ny >= mapHeight) continue
                    val rowBase = ny * mapWidth
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = cx + dx
                        if (nx < 0 || nx >= mapWidth) continue
                        val nIdx = rowBase + nx
                        if (!visited[nIdx] && probMap[nIdx] >= DET_THRESH) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            if (count < MIN_COMPONENT_PIXELS) continue
            val boxW = (maxX - minX + 1).toFloat()
            val boxH = (maxY - minY + 1).toFloat()
            if (boxW < 3f || boxH < 3f) continue

            val meanScore = probSum / count.toFloat()
            if (meanScore < DET_BOX_THRESH) continue

            // DBNet unclip expansion: compensate for shrink kernel so characters & decimal points are intact
            val area = boxW * boxH
            val perimeter = 2f * (boxW + boxH)
            val dist = if (perimeter > 0f) (area * DET_UNCLIP_RATIO / perimeter) else 2f
            val padX = max(2f, min(dist * 1.15f, boxH * 1.2f))
            val padY = max(2f, min(dist * 0.95f, boxH * 0.85f))

            val left = floor((minX - padX) * scaleX).toInt().coerceIn(0, srcWidth - 1)
            val top = floor((minY - padY) * scaleY).toInt().coerceIn(0, srcHeight - 1)
            val right = ceil((maxX + 1 + padX) * scaleX).toInt().coerceIn(left + 1, srcWidth)
            val bottom = ceil((maxY + 1 + padY) * scaleY).toInt().coerceIn(top + 1, srcHeight)

            if ((right - left) >= 4 && (bottom - top) >= 4) {
                rawBoxes.add(DetBox(left, top, right, bottom, meanScore))
            }
        }

        val sorted = sortBoxesReadingOrder(rawBoxes)
        return if (sorted.size > maxBoxes) {
            sorted.subList(0, maxBoxes) to true
        } else {
            sorted to false
        }
    }

    internal fun sortBoxesReadingOrder(boxes: List<DetBox>): List<DetBox> {
        if (boxes.size <= 1) return boxes
        val byTop = boxes.sortedWith(compareBy<DetBox> { it.top }.thenBy { it.left })
        val lines = ArrayList<MutableList<DetBox>>()
        for (box in byTop) {
            val boxCenterY = (box.top + box.bottom) * 0.5f
            val boxHeight = (box.bottom - box.top).coerceAtLeast(1).toFloat()
            var placed = false
            for (line in lines) {
                val ref = line.first()
                val refCenterY = (ref.top + ref.bottom) * 0.5f
                val refHeight = (ref.bottom - ref.top).coerceAtLeast(1).toFloat()
                val tolerance = max(boxHeight, refHeight) * 0.55f
                if (kotlin.math.abs(boxCenterY - refCenterY) <= tolerance) {
                    line.add(box)
                    placed = true
                    break
                }
            }
            if (!placed) {
                lines.add(mutableListOf(box))
            }
        }
        val result = ArrayList<DetBox>(boxes.size)
        for (line in lines) {
            line.sortBy { it.left }
            result.addAll(line)
        }
        return result
    }

    internal fun prepareRecInput(
        image: OcrImageInput,
        box: DetBox,
        recHeight: Int = OcrBudgetConfig.REC_HEIGHT,
        maxRecWidth: Int = OcrBudgetConfig.MAX_REC_WIDTH
    ): RecInputTensor {
        val cropW = (box.right - box.left).coerceAtLeast(1)
        val cropH = (box.bottom - box.top).coerceAtLeast(1)
        val ratio = cropW.toFloat() / cropH.toFloat()
        val resizedW = ceil(recHeight * ratio).toInt().coerceIn(1, maxRecWidth)
        val paddedW = max(resizedW, OcrBudgetConfig.MIN_REC_WIDTH)

        val planeSize = recHeight * paddedW
        val tensor = FloatArray(3 * planeSize)
        val pixels = image.argbPixels
        val srcW = image.width
        val srcH = image.height

        for (y in 0 until recHeight) {
            val fy = (y + 0.5f) * cropH.toFloat() / recHeight.toFloat() - 0.5f
            val y0 = floor(fy).toInt().coerceIn(0, cropH - 1)
            val y1 = min(cropH - 1, y0 + 1)
            val wy = (fy - y0).coerceIn(0f, 1f)
            val sy0 = (box.top + y0).coerceIn(0, srcH - 1)
            val sy1 = (box.top + y1).coerceIn(0, srcH - 1)

            val dstRowBase = y * paddedW
            for (x in 0 until resizedW) {
                val fx = (x + 0.5f) * cropW.toFloat() / resizedW.toFloat() - 0.5f
                val x0 = floor(fx).toInt().coerceIn(0, cropW - 1)
                val x1 = min(cropW - 1, x0 + 1)
                val wx = (fx - x0).coerceIn(0f, 1f)
                val sx0 = (box.left + x0).coerceIn(0, srcW - 1)
                val sx1 = (box.left + x1).coerceIn(0, srcW - 1)

                val p00 = pixels[sy0 * srcW + sx0]
                val p01 = pixels[sy0 * srcW + sx1]
                val p10 = pixels[sy1 * srcW + sx0]
                val p11 = pixels[sy1 * srcW + sx1]

                val r = bilerpChannel(p00, p01, p10, p11, 16, wx, wy)
                val g = bilerpChannel(p00, p01, p10, p11, 8, wx, wy)
                val b = bilerpChannel(p00, p01, p10, p11, 0, wx, wy)

                val idx = dstRowBase + x
                tensor[idx] = (b / 255f - 0.5f) / 0.5f
                tensor[planeSize + idx] = (g / 255f - 0.5f) / 0.5f
                tensor[2 * planeSize + idx] = (r / 255f - 0.5f) / 0.5f
            }
        }

        return RecInputTensor(data = tensor, width = paddedW, height = recHeight)
    }

    private fun bilerpChannel(
        p00: Int,
        p01: Int,
        p10: Int,
        p11: Int,
        shift: Int,
        wx: Float,
        wy: Float
    ): Float {
        val c00 = ((p00 ushr shift) and 0xFF).toFloat()
        val c01 = ((p01 ushr shift) and 0xFF).toFloat()
        val c10 = ((p10 ushr shift) and 0xFF).toFloat()
        val c11 = ((p11 ushr shift) and 0xFF).toFloat()
        val top = c00 + (c01 - c00) * wx
        val bottom = c10 + (c11 - c10) * wx
        return top + (bottom - top) * wy
    }

    /**
     * Greedy CTC decoding matching PaddleOCR PP-OCRv4 contract:
     * - Index 0 is CTC blank
     * - Indices 1..dict.size map to ppocr_keys_v1.txt lines
     * - Index dict.size + 1 maps to space (" ")
     */
    fun decodeCtcGreedy(
        logits: Array<FloatArray>,
        dictionary: List<String>
    ): Pair<String, Float> {
        if (logits.isEmpty()) return "" to 0f
        val sb = StringBuilder()
        var prevIdx = -1
        var scoreSum = 0f
        var charCount = 0
        val spaceIdx = dictionary.size + 1

        for (step in logits) {
            if (step.isEmpty()) continue
            var maxIdx = 0
            var maxVal = step[0]
            for (i in 1 until step.size) {
                if (step[i] > maxVal) {
                    maxVal = step[i]
                    maxIdx = i
                }
            }
            if (maxIdx != 0 && maxIdx != prevIdx) {
                val ch = when {
                    maxIdx in 1..dictionary.size -> dictionary[maxIdx - 1]
                    maxIdx == spaceIdx -> " "
                    else -> null
                }
                if (ch != null) {
                    sb.append(ch)
                    scoreSum += maxVal.coerceIn(0f, 1f)
                    charCount++
                }
            }
            prevIdx = maxIdx
        }
        val text = sb.toString().trim()
        val avgScore = if (charCount > 0) scoreSum / charCount.toFloat() else 0f
        return text to avgScore
    }
}
