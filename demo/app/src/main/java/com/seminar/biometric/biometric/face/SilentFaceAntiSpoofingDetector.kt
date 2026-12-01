package com.seminar.biometric.biometric.face

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Rect
import org.tensorflow.lite.InterpreterApi
import java.io.Closeable
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

interface FaceLivenessDetector : Closeable {
    fun extractLivenessScore(frameBitmap: Bitmap, faceBoundingBox: Rect): Float?
}

/**
 * Wrapper cho mô hình LiteRT Silent-Face-Anti-Spoofing (MiniFASNetV2, assets/silentface.tflite)
 * chấm điểm xác suất khuôn mặt thật [0, 1] từ ảnh crop mở rộng ~2.7x quanh khuôn mặt.
 */
class SilentFaceAntiSpoofingDetector internal constructor(
    interpreter: InterpreterApi,
    private val preprocessFace: ((Bitmap, Rect, Int, Int, Boolean) -> ByteBuffer?)? = null
) : FaceLivenessDetector {

    constructor(
        context: Context,
        modelAssetName: String = DEFAULT_MODEL_ASSET
    ) : this(
        interpreter = TfliteInterpreterRunner.openFromAssets(context, modelAssetName),
        preprocessFace = null
    )

    private val runner = TfliteInterpreterRunner(interpreter)
    private val isNchw: Boolean
    private val inputWidth: Int
    private val inputHeight: Int
    private val outputClasses: Int

    init {
        try {
            val inputShape = interpreter.getInputTensor(0).shape()
            if (inputShape.size >= 4 && inputShape[1] == 3 && inputShape[3] != 3) {
                isNchw = true
                inputHeight = inputShape[2]
                inputWidth = inputShape[3]
            } else if (inputShape.size >= 4) {
                isNchw = false
                inputHeight = inputShape[1]
                inputWidth = inputShape[2]
            } else {
                isNchw = true
                inputHeight = DEFAULT_INPUT_SIZE
                inputWidth = DEFAULT_INPUT_SIZE
            }

            val outputShape = interpreter.getOutputTensor(0).shape()
            outputClasses = if (outputShape.size >= 2) outputShape[1] else DEFAULT_OUTPUT_CLASSES
        } catch (t: Throwable) {
            runCatching { runner.close() }
            throw t
        }
    }

    override fun extractLivenessScore(frameBitmap: Bitmap, faceBoundingBox: Rect): Float? {
        if (runner.isClosed) return null

        val inputBuffer = if (preprocessFace != null) {
            preprocessFace.invoke(frameBitmap, faceBoundingBox, inputWidth, inputHeight, isNchw) ?: return null
        } else {
            val cropped = cropExpandedFace(frameBitmap, faceBoundingBox) ?: return null
            val scaled = Bitmap.createScaledBitmap(cropped, inputWidth, inputHeight, true)
            if (scaled !== cropped) {
                cropped.recycle()
            }
            convertBitmapToBgrFloatBuffer(scaled).also {
                scaled.recycle()
            }
        }

        val output = Array(1) { FloatArray(outputClasses) }
        val ran = runner.runIfOpen { interpreter ->
            interpreter.run(inputBuffer, output)
            true
        } ?: return null

        if (!ran || output[0].size <= LIVE_CLASS_INDEX) return null
        return output[0][LIVE_CLASS_INDEX].coerceIn(0f, 1f)
    }

    private fun cropExpandedFace(bitmap: Bitmap, box: Rect): Bitmap? {
        val srcWidth = bitmap.width
        val srcHeight = bitmap.height
        val boxW = box.width().toFloat()
        val boxH = box.height().toFloat()
        if (srcWidth <= 1 || srcHeight <= 1 || boxW <= 0f || boxH <= 0f) return null

        val maxScale = min((srcHeight - 1f) / boxH, (srcWidth - 1f) / boxW)
        val scale = min(maxScale, CROP_SCALE)
        if (scale <= 0f) return null

        val newWidth = boxW * scale
        val newHeight = boxH * scale
        val centerX = box.left + boxW / 2f
        val centerY = box.top + boxH / 2f

        var leftTopX = centerX - newWidth / 2f
        var leftTopY = centerY - newHeight / 2f
        var rightBottomX = centerX + newWidth / 2f
        var rightBottomY = centerY + newHeight / 2f

        if (leftTopX < 0f) {
            rightBottomX -= leftTopX
            leftTopX = 0f
        }
        if (leftTopY < 0f) {
            rightBottomY -= leftTopY
            leftTopY = 0f
        }
        if (rightBottomX > srcWidth - 1f) {
            leftTopX -= (rightBottomX - (srcWidth - 1f))
            rightBottomX = srcWidth - 1f
        }
        if (rightBottomY > srcHeight - 1f) {
            leftTopY -= (rightBottomY - (srcHeight - 1f))
            rightBottomY = srcHeight - 1f
        }

        val cropLeft = leftTopX.toInt().coerceIn(0, srcWidth - 1)
        val cropTop = leftTopY.toInt().coerceIn(0, srcHeight - 1)
        val cropRight = (rightBottomX.toInt() + 1).coerceIn(cropLeft + 1, srcWidth)
        val cropBottom = (rightBottomY.toInt() + 1).coerceIn(cropTop + 1, srcHeight)

        val width = cropRight - cropLeft
        val height = cropBottom - cropTop
        if (width <= 0 || height <= 0) return null

        return Bitmap.createBitmap(bitmap, cropLeft, cropTop, width, height)
    }

    private fun convertBitmapToBgrFloatBuffer(bitmap: Bitmap): ByteBuffer {
        val planeSize = inputWidth * inputHeight
        val buffer = ByteBuffer.allocateDirect(4 * 3 * planeSize)
        buffer.order(ByteOrder.nativeOrder())

        val pixels = IntArray(planeSize)
        bitmap.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)

        if (isNchw) {
            val greenOffset = planeSize * 4
            val redOffset = planeSize * 8
            for (i in 0 until planeSize) {
                val pixel = pixels[i]
                buffer.putFloat(i * 4, (pixel and 0xFF) / 255.0f)
                buffer.putFloat(greenOffset + i * 4, ((pixel shr 8) and 0xFF) / 255.0f)
                buffer.putFloat(redOffset + i * 4, ((pixel shr 16) and 0xFF) / 255.0f)
            }
        } else {
            for (pixel in pixels) {
                buffer.putFloat((pixel and 0xFF) / 255.0f)
                buffer.putFloat(((pixel shr 8) and 0xFF) / 255.0f)
                buffer.putFloat(((pixel shr 16) and 0xFF) / 255.0f)
            }
        }
        buffer.rewind()
        return buffer
    }

    override fun close() {
        runner.close()
    }

    companion object {
        const val DEFAULT_MODEL_ASSET = "silentface.tflite"
        private const val DEFAULT_INPUT_SIZE = 80
        private const val DEFAULT_OUTPUT_CLASSES = 3
        private const val CROP_SCALE = 2.7f
        private const val LIVE_CLASS_INDEX = 1
    }
}
