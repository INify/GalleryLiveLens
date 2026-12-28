package io.github.inify.gallerylivelens.ocr

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

data class DetectedTextBox(
    val rect: RectF,      // axis-aligned bounding box in source bitmap coords
    val centerX: Float,   // oriented box center X
    val centerY: Float,   // oriented box center Y
    val width: Float,     // oriented box length along text axis
    val height: Float,    // oriented box thickness perpendicular to text axis
    val angleDeg: Float   // text axis angle in degrees (-90..90, +Y down)
)

data class OcrLineResult(
    val text: String,
    val rect: RectF, // axis-aligned bounding box in source bitmap pixel coordinates
    val confidence: Float,
    val centerX: Float = rect.centerX(),
    val centerY: Float = rect.centerY(),
    val obWidth: Float = rect.width(),
    val obHeight: Float = rect.height(),
    val angleDeg: Float = 0f
)

/**
 * Pure offline PaddleOCR PP-OCRv4 mobile engine powered by ONNX Runtime Android.
 * - Stage 1: DBNet text detection (ch_PP-OCRv4_det_infer.onnx)
 * - Stage 2: Batched PP-OCRv4 Chinese+English line recognition (ch_PP-OCRv4_rec_infer.onnx)
 */
class PaddleOcrEngine(private val context: Context) {

    companion object {
        private const val TAG = "PaddleOcrEngine"
        private const val ASSET_DIR = "ppocr"
        private const val DET_MODEL = "ppocrv6_small_det.onnx"
        private const val REC_MODEL = "ppocrv6_small_rec.onnx"
        private const val DICT_FILE = "ppocrv6_keys.txt"

        private const val DET_MAX_SIDE = 960
        private const val DET_BIN_THRESH = 0.20f
        private const val DET_BOX_THRESH = 0.45f
        private const val DET_UNCLIP_RATIO = 1.4f
        private const val REC_IMG_H = 48
        private const val REC_MIN_CONF = 0.52f
        private const val REC_BATCH_SIZE = 8
        private const val REC_MAX_W = 960
    }

    private var env: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var detInputName: String = "x"
    private var recInputName: String = "x"
    private var keys: List<String> = emptyList()
    private val initLock = Any()

    private fun ensureInit(): Boolean {
        if (detSession != null && recSession != null && keys.isNotEmpty()) return true
        synchronized(initLock) {
            if (detSession != null && recSession != null && keys.isNotEmpty()) return true
            return try {
                val t0 = System.currentTimeMillis()
                val ortEnv = OrtEnvironment.getEnvironment()
                env = ortEnv

                val detFile = ensureAssetCopied(DET_MODEL)
                val recFile = ensureAssetCopied(REC_MODEL)

                val detOpts = buildSessionOptions("det", useXnnpack = true)
                // Keep rec on 4-thread CPU EP: PP-OCRv4 SVTR/Transformer ops fall back to CPU,
                // and XNNPACK forces ORT CPU threads to 1 which halved rec throughput.
                val recOpts = buildSessionOptions("rec", useXnnpack = false)

                val dSess = ortEnv.createSession(detFile.absolutePath, detOpts)
                val rSess = ortEnv.createSession(recFile.absolutePath, recOpts)
                detInputName = dSess.inputNames.first()
                recInputName = rSess.inputNames.first()

                val dictList = ArrayList<String>(18720)
                dictList.add("") // index 0 = CTC blank
                context.assets.open("$ASSET_DIR/$DICT_FILE").use { ins ->
                    BufferedReader(InputStreamReader(ins, Charsets.UTF_8)).use { br ->
                        var line = br.readLine()
                        while (line != null) {
                            dictList.add(line)
                            line = br.readLine()
                        }
                    }
                }
                dictList.add(" ") // trailing space token
                keys = dictList

                detSession = dSess
                recSession = rSess
                Log.i(TAG, "PP-OCRv6 Small initialized in ${System.currentTimeMillis() - t0}ms (dict=${keys.size})")
                true
            } catch (t: Throwable) {
                Log.e(TAG, "Failed to init PP-OCRv4: ${t.message}", t)
                false
            }
        }
    }

    private fun buildSessionOptions(label: String, useXnnpack: Boolean): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            val cpuThreads = Runtime.getRuntime().availableProcessors().coerceIn(4, 6)
            val xnnAdded = if (useXnnpack) {
                try {
                    addXnnpack(mapOf("intra_op_num_threads" to cpuThreads.toString()))
                    true
                } catch (t: Throwable) {
                    Log.w(TAG, "XNNPACK unavailable for $label, using CPU: ${t.message}")
                    false
                }
            } else {
                false
            }
            setIntraOpNumThreads(if (xnnAdded) 1 else cpuThreads)
            if (xnnAdded) {
                Log.i(TAG, "Enabled XNNPACK EP for $label ($cpuThreads threads)")
            } else {
                Log.i(TAG, "Using CPU EP for $label ($cpuThreads threads)")
            }
        }
    }

    private fun ensureAssetCopied(name: String): File {
        val dir = File(context.filesDir, ASSET_DIR)
        if (!dir.exists()) dir.mkdirs()
        val dst = File(dir, name)
        val assetSize = try {
            context.assets.openFd("$ASSET_DIR/$name").use { it.length }
        } catch (_: Throwable) {
            -1L
        }
        if (dst.exists() && dst.length() > 0L && (assetSize <= 0L || dst.length() == assetSize)) {
            return dst
        }
        context.assets.open("$ASSET_DIR/$name").use { ins ->
            dst.outputStream().use { outs ->
                ins.copyTo(outs, 65536)
            }
        }
        return dst
    }

    /**
     * Stage 1: DBNet text-box detection only (~200ms), returning PCA oriented boxes.
     */
    fun detectBoxes(srcBmp: Bitmap): List<DetectedTextBox> {
        if (srcBmp.isRecycled || srcBmp.width < 8 || srcBmp.height < 8) return emptyList()
        if (!ensureInit()) return emptyList()
        val t0 = System.currentTimeMillis()
        val boxes = detectTextBoxes(srcBmp)
        Log.i(TAG, "PP-OCRv6 stage1 det=${System.currentTimeMillis() - t0}ms (${boxes.size} boxes)")
        return boxes
    }

    /**
     * Stage 2: Batched recognition on detected oriented boxes, supporting early cancellation.
     */
    fun recognizeBoxes(
        srcBmp: Bitmap,
        boxes: List<DetectedTextBox>,
        isCancelled: () -> Boolean = { false }
    ): List<OcrLineResult> {
        if (boxes.isEmpty() || srcBmp.isRecycled || srcBmp.width < 8 || srcBmp.height < 8) return emptyList()
        if (!ensureInit()) return emptyList()
        val t0 = System.currentTimeMillis()
        val results = recognizeBoxesBatched(srcBmp, boxes, isCancelled)
        if (!isCancelled()) {
            Log.i(TAG, "PP-OCRv6 stage2 rec=${System.currentTimeMillis() - t0}ms (${results.size} lines)")
        }
        return results
    }

    /**
     * Urgent single-line recognition on an already-cropped (and deskewed) line bitmap (~20-40ms).
     */
    fun recognizeSingleCrop(cropBmp: Bitmap, box: DetectedTextBox, tryFlip180: Boolean = false): OcrLineResult? {
        if (cropBmp.isRecycled || cropBmp.width < 4 || cropBmp.height < 4) return null
        if (!ensureInit()) return null
        val t0 = System.currentTimeMillis()
        val unitBox = DetectedTextBox(
            rect = RectF(0f, 0f, cropBmp.width.toFloat(), cropBmp.height.toFloat()),
            centerX = cropBmp.width * 0.5f,
            centerY = cropBmp.height * 0.5f,
            width = cropBmp.width.toFloat(),
            height = cropBmp.height.toFloat(),
            angleDeg = 0f
        )
        val res = recognizeBoxesBatched(
            cropBmp,
            listOf(unitBox),
            isCancelled = { false },
            forceTryFlip180 = tryFlip180
        ).firstOrNull() ?: return null
        Log.i(TAG, "PP-OCRv4 urgent single-line rec=${System.currentTimeMillis() - t0}ms -> '${res.text.take(24)}'")
        return OcrLineResult(
            text = res.text,
            rect = box.rect,
            confidence = res.confidence,
            centerX = box.centerX,
            centerY = box.centerY,
            obWidth = box.width,
            obHeight = box.height,
            angleDeg = box.angleDeg
        )
    }

    /**
     * Deskews and crops an oriented box from [srcBmp] into a horizontal bitmap.
     */
    fun cropOrientedBox(srcBmp: Bitmap, box: DetectedTextBox, flip180: Boolean = false): Bitmap? {
        if (srcBmp.isRecycled) return null
        val w = box.width.roundToInt().coerceAtLeast(4)
        val h = box.height.roundToInt().coerceAtLeast(4)
        if (abs(box.angleDeg) <= 6f && !flip180) {
            val x0 = box.rect.left.toInt().coerceIn(0, srcBmp.width - 1)
            val y0 = box.rect.top.toInt().coerceIn(0, srcBmp.height - 1)
            val x1 = box.rect.right.toInt().coerceIn(x0 + 1, srcBmp.width)
            val y1 = box.rect.bottom.toInt().coerceIn(y0 + 1, srcBmp.height)
            return Bitmap.createBitmap(srcBmp, x0, y0, x1 - x0, y1 - y0)
        }
        val recW = ((w.toFloat() / h.toFloat()) * REC_IMG_H).roundToInt().coerceIn(32, REC_MAX_W)
        return warpOrientedCrop(srcBmp, box, recW, REC_IMG_H, flip180)
    }

    private fun warpOrientedCrop(
        srcBmp: Bitmap,
        box: DetectedTextBox,
        dstW: Int,
        dstH: Int,
        flip180: Boolean
    ): Bitmap {
        val out = Bitmap.createBitmap(dstW, dstH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val mat = Matrix()
        mat.postTranslate(-box.centerX, -box.centerY)
        mat.postRotate(-box.angleDeg + if (flip180) 180f else 0f)
        mat.postScale(dstW.toFloat() / box.width.coerceAtLeast(1f), dstH.toFloat() / box.height.coerceAtLeast(1f))
        mat.postTranslate(dstW * 0.5f, dstH * 0.5f)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        canvas.drawBitmap(srcBmp, mat, paint)
        return out
    }

    fun recognize(srcBmp: Bitmap): List<OcrLineResult> {
        if (srcBmp.isRecycled || srcBmp.width < 8 || srcBmp.height < 8) return emptyList()
        if (!ensureInit()) return emptyList()

        val t0 = System.currentTimeMillis()
        val boxes = detectTextBoxes(srcBmp)
        val tDet = System.currentTimeMillis() - t0
        if (boxes.isEmpty()) {
            Log.i(TAG, "PP-OCRv4 det=${tDet}ms, boxes=0")
            return emptyList()
        }

        val t1 = System.currentTimeMillis()
        val results = recognizeBoxesBatched(srcBmp, boxes)
        val tRec = System.currentTimeMillis() - t1
        Log.i(TAG, "PP-OCRv4 det=${tDet}ms (${boxes.size} boxes), rec=${tRec}ms (${results.size} lines)")
        return results
    }

    private fun detectTextBoxes(srcBmp: Bitmap): List<DetectedTextBox> {
        val ortEnv = env ?: return emptyList()
        val sess = detSession ?: return emptyList()

        val srcW = srcBmp.width
        val srcH = srcBmp.height
        val maxSide = max(srcW, srcH)
        val ratio = if (maxSide > DET_MAX_SIDE) DET_MAX_SIDE.toFloat() / maxSide.toFloat() else 1f
        val detW = (((srcW * ratio) / 32f).roundToInt().coerceAtLeast(1)) * 32
        val detH = (((srcH * ratio) / 32f).roundToInt().coerceAtLeast(1)) * 32

        val scaled = if (detW == srcW && detH == srcH) srcBmp else Bitmap.createScaledBitmap(srcBmp, detW, detH, true)
        val pixels = IntArray(detW * detH)
        scaled.getPixels(pixels, 0, detW, 0, 0, detW, detH)
        if (scaled !== srcBmp) scaled.recycle()

        // NCHW BGR ImageNet normalization matching PaddleOCR/RapidOCR
        val planeSize = detW * detH
        val inputArr = FloatArray(3 * planeSize)
        val inv255 = 1f / 255f
        for (i in 0 until planeSize) {
            val p = pixels[i]
            val r = ((p ushr 16) and 0xFF) * inv255
            val g = ((p ushr 8) and 0xFF) * inv255
            val b = (p and 0xFF) * inv255
            inputArr[i] = (b - 0.485f) / 0.229f
            inputArr[planeSize + i] = (g - 0.456f) / 0.224f
            inputArr[2 * planeSize + i] = (r - 0.406f) / 0.225f
        }

        val tensor = OnnxTensor.createTensor(ortEnv, FloatBuffer.wrap(inputArr), longArrayOf(1, 3, detH.toLong(), detW.toLong()))
        val probMap: FloatArray
        try {
            sess.run(mapOf(detInputName to tensor)).use { out ->
                val outTensor = out[0] as? OnnxTensor ?: return emptyList()
                val fb = outTensor.floatBuffer
                val need = detH * detW
                if (fb == null || fb.remaining() < need) return emptyList()
                probMap = FloatArray(need)
                fb.get(probMap, 0, need)
            }
        } finally {
            tensor.close()
        }

        // Fast BFS connected components on thresholded probability map
        val visited = BooleanArray(planeSize)
        val queue = IntArray(planeSize)
        val boxes = mutableListOf<DetectedTextBox>()
        val scaleBackX = srcW.toFloat() / detW.toFloat()
        val scaleBackY = srcH.toFloat() / detH.toFloat()

        for (y in 0 until detH) {
            val rowOff = y * detW
            for (x in 0 until detW) {
                val startIdx = rowOff + x
                if (visited[startIdx] || probMap[startIdx] <= DET_BIN_THRESH) continue

                var head = 0
                var tail = 0
                queue[tail++] = startIdx
                visited[startIdx] = true

                var minX = x
                var maxX = x
                var minY = y
                var maxY = y
                var probSum = 0f
                var count = 0
                var sumX = 0.0
                var sumY = 0.0
                var sumXX = 0.0
                var sumYY = 0.0
                var sumXY = 0.0

                while (head < tail) {
                    val cur = queue[head++]
                    val cx = cur % detW
                    val cy = cur / detW
                    probSum += probMap[cur]
                    count++
                    val dx = cx.toDouble()
                    val dy = cy.toDouble()
                    sumX += dx
                    sumY += dy
                    sumXX += dx * dx
                    sumYY += dy * dy
                    sumXY += dx * dy
                    if (cx < minX) minX = cx
                    if (cx > maxX) maxX = cx
                    if (cy < minY) minY = cy
                    if (cy > maxY) maxY = cy

                    // 4-connected neighbors
                    if (cx > 0) {
                        val n = cur - 1
                        if (!visited[n] && probMap[n] > DET_BIN_THRESH) {
                            visited[n] = true; queue[tail++] = n
                        }
                    }
                    if (cx + 1 < detW) {
                        val n = cur + 1
                        if (!visited[n] && probMap[n] > DET_BIN_THRESH) {
                            visited[n] = true; queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = cur - detW
                        if (!visited[n] && probMap[n] > DET_BIN_THRESH) {
                            visited[n] = true; queue[tail++] = n
                        }
                    }
                    if (cy + 1 < detH) {
                        val n = cur + detW
                        if (!visited[n] && probMap[n] > DET_BIN_THRESH) {
                            visited[n] = true; queue[tail++] = n
                        }
                    }
                }

                val bw = maxX - minX + 1
                val bh = maxY - minY + 1
                if (bw < 3 || bh < 3 || count < 8) continue
                val meanProb = probSum / count.toFloat()
                if (meanProb < DET_BOX_THRESH) continue

                // Compute 2D PCA principal axis for tilted / vertical text deskewing
                val mx = sumX / count
                val my = sumY / count
                val cxx = sumXX / count - mx * mx
                val cyy = sumYY / count - my * my
                val cxy = sumXY / count - mx * my
                var angleRad = 0.5 * atan2(2.0 * cxy, cxx - cyy)
                var cosA = cos(angleRad)
                var sinA = sin(angleRad)

                var minU = Double.POSITIVE_INFINITY
                var maxU = Double.NEGATIVE_INFINITY
                var minV = Double.POSITIVE_INFINITY
                var maxV = Double.NEGATIVE_INFINITY
                for (qi in 0 until tail) {
                    val idx = queue[qi]
                    val px = (idx % detW) - mx
                    val py = (idx / detW) - my
                    val u = px * cosA + py * sinA
                    val v = -px * sinA + py * cosA
                    if (u < minU) minU = u
                    if (u > maxU) maxU = u
                    if (v < minV) minV = v
                    if (v > maxV) maxV = v
                }

                var obw = (maxU - minU + 1.0).toFloat()
                var obh = (maxV - minV + 1.0).toFloat()
                if (obh > obw) {
                    // Swap so angleRad always aligns with the longer axis
                    angleRad += Math.PI * 0.5
                    cosA = cos(angleRad)
                    sinA = sin(angleRad)
                    val tmpMinU = minU; val tmpMaxU = maxU
                    minU = minV; maxU = maxV
                    minV = -tmpMaxU; maxV = -tmpMinU
                    val tmp = obw; obw = obh; obh = tmp
                }

                // Normalize angle to (-90, 90] degrees; for vertical lines prefer -90° (bottom-to-top)
                var angleDeg = Math.toDegrees(angleRad).toFloat()
                while (angleDeg > 90f) angleDeg -= 180f
                while (angleDeg <= -90f) angleDeg += 180f
                if (angleDeg > 82f) angleDeg -= 180f // e.g. +88° -> -92° -> normalize to -88°? Keep -90..90:
                if (angleDeg < -90f) angleDeg += 180f

                // DBNet unclip expansion along oriented axes
                val area = obw * obh
                val perim = 2f * (obw + obh)
                val dist = (area * DET_UNCLIP_RATIO) / perim.coerceAtLeast(1f)
                val padU = min(dist * 0.88f, obh * 0.85f).coerceAtLeast(1.5f)
                val padV = min(dist * 0.85f, obh * 0.44f).coerceAtLeast(1.5f)

                val uMid = ((minU + maxU) * 0.5).toFloat()
                val vMid = ((minV + maxV) * 0.5).toFloat()
                val cxDet = (mx + uMid * cosA - vMid * sinA).toFloat()
                val cyDet = (my + uMid * sinA + vMid * cosA).toFloat()
                val fullWDet = obw + 2f * padU
                val fullHDet = obh + 2f * padV

                // Axis-aligned fallback box in source coordinates
                val aabbArea = (bw * bh).toFloat()
                val aabbPerim = 2f * (bw + bh).toFloat()
                val aabbDist = (aabbArea * DET_UNCLIP_RATIO) / aabbPerim.coerceAtLeast(1f)
                val padX = min(aabbDist * 0.88f, bh * 0.85f).coerceAtLeast(1.5f)
                val padY = min(aabbDist * 0.85f, bh * 0.44f).coerceAtLeast(1.5f)
                val l = ((minX - padX) * scaleBackX).coerceIn(0f, srcW.toFloat())
                val t = ((minY - padY) * scaleBackY).coerceIn(0f, srcH.toFloat())
                val r = ((maxX + 1 + padX) * scaleBackX).coerceIn(l + 1f, srcW.toFloat())
                val b = ((maxY + 1 + padY) * scaleBackY).coerceIn(t + 1f, srcH.toFloat())

                if (r - l >= 6f && b - t >= 6f) {
                    val avgScale = (scaleBackX + scaleBackY) * 0.5f
                    boxes.add(
                        DetectedTextBox(
                            rect = RectF(l, t, r, b),
                            centerX = cxDet * scaleBackX,
                            centerY = cyDet * scaleBackY,
                            width = (fullWDet * avgScale).coerceAtLeast(6f),
                            height = (fullHDet * avgScale).coerceAtLeast(6f),
                            angleDeg = angleDeg
                        )
                    )
                }
            }
        }
        return boxes
    }

    @Suppress("UNCHECKED_CAST")
    private fun extractDetProbMap(raw: Any?, h: Int, w: Int): FloatArray? {
        val arr4 = raw as? Array<Array<Array<FloatArray>>> ?: return null
        val plane = arr4.firstOrNull()?.firstOrNull() ?: return null
        val out = FloatArray(h * w)
        for (y in 0 until min(h, plane.size)) {
            System.arraycopy(plane[y], 0, out, y * w, min(w, plane[y].size))
        }
        return out
    }

    private fun recognizeBoxesBatched(
        srcBmp: Bitmap,
        boxes: List<DetectedTextBox>,
        isCancelled: () -> Boolean = { false },
        forceTryFlip180: Boolean = false
    ): List<OcrLineResult> {
        val ortEnv = env ?: return emptyList()
        val sess = recSession ?: return emptyList()

        data class CropItem(
            val box: DetectedTextBox,
            val recW: Int,
            val bmp: Bitmap,
            val initialFlipped: Boolean,
            val needsFlipCheck: Boolean
        )

        val crops = mutableListOf<CropItem>()
        for (box in boxes) {
            if (isCancelled()) break
            val isTilted = abs(box.angleDeg) > 6f
            val resized: Bitmap
            val recW: Int
            var initialFlip = false
            if (!isTilted) {
                val x0 = box.rect.left.toInt().coerceIn(0, srcBmp.width - 1)
                val y0 = box.rect.top.toInt().coerceIn(0, srcBmp.height - 1)
                val x1 = box.rect.right.toInt().coerceIn(x0 + 1, srcBmp.width)
                val y1 = box.rect.bottom.toInt().coerceIn(y0 + 1, srcBmp.height)
                val cw = x1 - x0
                val ch = y1 - y0
                if (cw < 4 || ch < 4) continue
                recW = ((cw.toFloat() / ch.toFloat()) * REC_IMG_H).roundToInt().coerceIn(32, REC_MAX_W)
                val crop = Bitmap.createBitmap(srcBmp, x0, y0, cw, ch)
                resized = Bitmap.createScaledBitmap(crop, recW, REC_IMG_H, true)
                if (resized !== crop) crop.recycle()
            } else {
                val bw = box.width.coerceAtLeast(4f)
                val bh = box.height.coerceAtLeast(4f)
                recW = ((bw / bh) * REC_IMG_H).roundToInt().coerceIn(32, REC_MAX_W)
                // For near-vertical lines (~90°), prefer -90° first (bottom-to-top, common on PCBs/labels)
                initialFlip = box.angleDeg > 45f
                resized = warpOrientedCrop(srcBmp, box, recW, REC_IMG_H, flip180 = initialFlip)
            }
            crops.add(CropItem(box, recW, resized, initialFlip, needsFlipCheck = forceTryFlip180 || abs(box.angleDeg) > 35f))
        }

        // Sort by width so batches have minimal right-padding waste
        crops.sortBy { it.recW }

        val results = mutableListOf<OcrLineResult>()
        val retryCandidates = mutableListOf<Pair<CropItem, Pair<String, Float>>>()
        try {
            var idx = 0
            while (idx < crops.size) {
                if (isCancelled()) return emptyList()
                val minW = crops[idx].recW
                var end = idx + 1
                while (end < crops.size && end - idx < REC_BATCH_SIZE && crops[end].recW <= minW * 1.85f) {
                    end++
                }
                val batch = crops.subList(idx, end)
                val decoded = runRecBatch(ortEnv, sess, batch.map { it.bmp to it.recW })
                for (bi in decoded.indices) {
                    val item = batch[bi]
                    val (text, conf) = decoded[bi]
                    val trimmed = text.trim()
                    if (item.needsFlipCheck && (trimmed.isEmpty() || conf < 0.74f)) {
                        retryCandidates.add(item to (trimmed to conf))
                    } else if (trimmed.isNotEmpty() && conf >= REC_MIN_CONF) {
                        val effAngle = if (item.initialFlipped) normalizeAngle180(item.box.angleDeg + 180f) else item.box.angleDeg
                        results.add(
                            OcrLineResult(
                                text = trimmed,
                                rect = item.box.rect,
                                confidence = conf,
                                centerX = item.box.centerX,
                                centerY = item.box.centerY,
                                obWidth = item.box.width,
                                obHeight = item.box.height,
                                angleDeg = effAngle
                            )
                        )
                    }
                }
                idx = end
            }

            // Second-pass 180° flip for ambiguous vertical/upside-down text (e.g. top-to-bottom or inverted silkscreen)
            if (retryCandidates.isNotEmpty() && !isCancelled()) {
                val flippedBmps = mutableListOf<Pair<Bitmap, Int>>()
                try {
                    for ((item, _) in retryCandidates) {
                        val m = Matrix().apply { postRotate(180f) }
                        val fb = Bitmap.createBitmap(item.bmp, 0, 0, item.bmp.width, item.bmp.height, m, false)
                        flippedBmps.add(fb to item.recW)
                    }
                    var rIdx = 0
                    while (rIdx < flippedBmps.size && !isCancelled()) {
                        val rEnd = min(rIdx + REC_BATCH_SIZE, flippedBmps.size)
                        val rDecoded = runRecBatch(ortEnv, sess, flippedBmps.subList(rIdx, rEnd))
                        for (bi in rDecoded.indices) {
                            val (item, orig) = retryCandidates[rIdx + bi]
                            val (fText, fConf) = rDecoded[bi]
                            val fTrim = fText.trim()
                            val flipWon = fTrim.isNotEmpty() && fConf > orig.second
                            val (bestText, bestConf) = if (flipWon) {
                                fTrim to fConf
                            } else {
                                orig.first to orig.second
                            }
                            if (bestText.isNotEmpty() && bestConf >= REC_MIN_CONF) {
                                val finalFlipped = item.initialFlipped xor flipWon
                                val effAngle = if (finalFlipped) normalizeAngle180(item.box.angleDeg + 180f) else item.box.angleDeg
                                results.add(
                                    OcrLineResult(
                                        text = bestText,
                                        rect = item.box.rect,
                                        confidence = bestConf,
                                        centerX = item.box.centerX,
                                        centerY = item.box.centerY,
                                        obWidth = item.box.width,
                                        obHeight = item.box.height,
                                        angleDeg = effAngle
                                    )
                                )
                            }
                        }
                        rIdx = rEnd
                    }
                } finally {
                    for ((fb, _) in flippedBmps) {
                        if (!fb.isRecycled) fb.recycle()
                    }
                }
            }
        } finally {
            for (c in crops) {
                if (!c.bmp.isRecycled) c.bmp.recycle()
            }
        }
        return results
    }

    private fun normalizeAngle180(deg: Float): Float {
        var a = deg
        while (a > 180f) a -= 360f
        while (a <= -180f) a += 360f
        return a
    }

    private fun runRecBatch(
        ortEnv: OrtEnvironment,
        sess: OrtSession,
        batch: List<Pair<Bitmap, Int>>
    ): List<Pair<String, Float>> {
        val bSize = batch.size
        if (bSize == 0) return emptyList()
        val maxW = batch.maxOf { it.second }.coerceAtLeast(32)
        val plane = REC_IMG_H * maxW
        val batchStride = 3 * plane
        val inputArr = FloatArray(bSize * batchStride)

        for (bi in 0 until bSize) {
            val (bmp, w) = batch[bi]
            val px = IntArray(w * REC_IMG_H)
            bmp.getPixels(px, 0, w, 0, 0, w, REC_IMG_H)
            val base = bi * batchStride
            for (y in 0 until REC_IMG_H) {
                val srcRow = y * w
                val dstRow = y * maxW
                for (x in 0 until w) {
                    val p = px[srcRow + x]
                    val r = ((p ushr 16) and 0xFF) / 127.5f - 1f
                    val g = ((p ushr 8) and 0xFF) / 127.5f - 1f
                    val b = (p and 0xFF) / 127.5f - 1f
                    val off = dstRow + x
                    inputArr[base + off] = b
                    inputArr[base + plane + off] = g
                    inputArr[base + 2 * plane + off] = r
                }
            }
        }

        val outList = MutableList(bSize) { "" to 0f }
        val tensor = OnnxTensor.createTensor(
            ortEnv,
            FloatBuffer.wrap(inputArr),
            longArrayOf(bSize.toLong(), 3L, REC_IMG_H.toLong(), maxW.toLong())
        )
        try {
            sess.run(mapOf(recInputName to tensor)).use { out ->
                val outTensor = out[0] as? OnnxTensor ?: return outList
                val shape = outTensor.info.shape
                val fb = outTensor.floatBuffer ?: return outList
                if (shape.size == 3) {
                    val outBatch = min(bSize, shape[0].toInt())
                    val seqLen = shape[1].toInt()
                    val numClasses = shape[2].toInt()
                    val rowBuf = FloatArray(numClasses)
                    val batchFloats = seqLen * numClasses
                    for (bi in 0 until outBatch) {
                        outList[bi] = ctcDecodeFromBuffer(fb, bi * batchFloats, seqLen, numClasses, rowBuf)
                    }
                }
            }
        } finally {
            tensor.close()
        }
        return outList
    }

    private fun ctcDecodeFromBuffer(
        fb: FloatBuffer,
        baseOffset: Int,
        seqLen: Int,
        numClasses: Int,
        rowBuf: FloatArray
    ): Pair<String, Float> {
        val sb = StringBuilder()
        var prevIdx = -1
        var confSum = 0f
        var count = 0
        val dictSize = keys.size
        val spaceIdx = dictSize - 1
        for (t in 0 until seqLen) {
            fb.position(baseOffset + t * numClasses)
            fb.get(rowBuf, 0, numClasses)
            var bestIdx = 0
            var bestVal = rowBuf[0]
            for (c in 1 until numClasses) {
                val v = rowBuf[c]
                if (v > bestVal) {
                    bestVal = v
                    bestIdx = c
                }
            }
            // Boost PP-OCRv4's own trained space token when it's suppressed by CTC blank
            if (bestIdx == 0 && spaceIdx < numClasses && rowBuf[spaceIdx] >= 0.10f) {
                bestIdx = spaceIdx
                bestVal = rowBuf[spaceIdx]
            }
            if (bestIdx > 0 && bestIdx != prevIdx) {
                if (bestIdx < dictSize) {
                    sb.append(keys[bestIdx])
                }
                if (bestIdx != spaceIdx) {
                    confSum += bestVal
                    count++
                }
            }
            prevIdx = bestIdx
        }
        val avgConf = if (count > 0) confSum / count.toFloat() else 0f
        return sb.toString() to avgConf
    }

    fun close() {
        synchronized(initLock) {
            try { detSession?.close() } catch (_: Throwable) {}
            try { recSession?.close() } catch (_: Throwable) {}
            detSession = null
            recSession = null
        }
    }
}
