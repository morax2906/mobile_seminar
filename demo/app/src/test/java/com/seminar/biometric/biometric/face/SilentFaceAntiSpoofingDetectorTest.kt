package com.seminar.biometric.biometric.face

import android.graphics.Bitmap
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.tensorflow.lite.DataType
import org.tensorflow.lite.InterpreterApi
import org.tensorflow.lite.Tensor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class SilentFaceAntiSpoofingDetectorTest {

    @Test
    fun `extractLivenessScore crops 2_7x face box, encodes NCHW BGR 0-255 floats, and returns live class probability`() {
        var capturedBuffer: ByteBuffer? = null
        var capturedCrop: IntArray? = null

        val interpreter = FakeLivenessInterpreterApi(
            inputShape = intArrayOf(1, 3, 80, 80),
            outputScores = floatArrayOf(0.82f, 0.12f, 0.06f),
            onInspectInput = { buffer -> capturedBuffer = buffer }
        )
        val scaledBitmap = mockBitmapWithPixels(80, 80, 0xFF102030.toInt()) // R=16, G=32, B=48
        val detector = SilentFaceAntiSpoofingDetector(
            interpreter = interpreter,
            cropBitmap = { _, x, y, w, h ->
                capturedCrop = intArrayOf(x, y, w, h)
                Mockito.mock(Bitmap::class.java)
            },
            scaleBitmap = { _, _, _ -> scaledBitmap }
        )

        val frameBitmap = mockBitmapFrame(width = 640, height = 640)
        val faceBox = mockRect(left = 200, top = 200, width = 100, height = 100)

        val spoofScore = detector.extractLivenessScore(frameBitmap, faceBox)
        assertNotNull(spoofScore)
        assertEquals(0.12f, spoofScore!!, 0.0001f)

        // Expected 2.7x crop centered at (250, 250): size 270 -> [115..386]
        assertNotNull(capturedCrop)
        assertEquals(115, capturedCrop!![0])
        assertEquals(115, capturedCrop!![1])
        assertEquals(271, capturedCrop!![2])
        assertEquals(271, capturedCrop!![3])

        // Verify NCHW [1, 3, 80, 80] BGR unscaled [0, 255] layout
        val buf = capturedBuffer!!
        val planeSize = 80 * 80
        assertEquals(4 * 3 * planeSize, buf.capacity())
        assertEquals(48.0f, buf.getFloat(0), 0.0001f)
        assertEquals(48.0f, buf.getFloat((planeSize - 1) * 4), 0.0001f)
        assertEquals(32.0f, buf.getFloat(planeSize * 4), 0.0001f)
        assertEquals(16.0f, buf.getFloat(planeSize * 8), 0.0001f)

        interpreter.outputScores = floatArrayOf(0.03f, 0.94f, 0.03f)
        val liveScore = detector.extractLivenessScore(frameBitmap, faceBox)
        assertNotNull(liveScore)
        assertEquals(0.94f, liveScore!!, 0.0001f)
    }

    @Test
    fun `returns null safely when extractLivenessScore is called after close`() {
        val interpreter = FakeLivenessInterpreterApi()
        val detector = SilentFaceAntiSpoofingDetector(
            interpreter = interpreter,
            cropBitmap = { _, _, _, _, _ -> Mockito.mock(Bitmap::class.java) },
            scaleBitmap = { _, w, h -> mockBitmapWithPixels(w, h, 0xFF000000.toInt()) }
        )

        detector.close()
        detector.close()

        val score = detector.extractLivenessScore(
            frameBitmap = mockBitmapFrame(480, 640),
            faceBoundingBox = mockRect(100, 100, 100, 100)
        )

        assertNull(score)
        assertEquals(1, interpreter.closeCount.get())
    }

    @Test
    fun `close waits for in-flight inference before closing interpreter`() {
        val inferenceStarted = CountDownLatch(1)
        val allowFinish = CountDownLatch(1)
        val interpreter = FakeLivenessInterpreterApi(
            outputScores = floatArrayOf(0.05f, 0.90f, 0.05f),
            onRun = {
                inferenceStarted.countDown()
                assertTrue(allowFinish.await(5, TimeUnit.SECONDS))
            }
        )
        val detector = SilentFaceAntiSpoofingDetector(
            interpreter = interpreter,
            cropBitmap = { _, _, _, _, _ -> Mockito.mock(Bitmap::class.java) },
            scaleBitmap = { _, w, h -> mockBitmapWithPixels(w, h, 0xFF000000.toInt()) }
        )

        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<Float?> {
                detector.extractLivenessScore(
                    frameBitmap = mockBitmapFrame(480, 640),
                    faceBoundingBox = mockRect(100, 100, 100, 100)
                )
            }

            assertTrue(inferenceStarted.await(5, TimeUnit.SECONDS))

            val closeDone = CountDownLatch(1)
            Thread {
                detector.close()
                closeDone.countDown()
            }.start()

            assertFalse(closeDone.await(150, TimeUnit.MILLISECONDS))
            assertFalse(interpreter.closed.get())

            allowFinish.countDown()

            val score = future.get(5, TimeUnit.SECONDS)
            assertNotNull(score)
            assertEquals(0.90f, score!!, 0.0001f)
            assertTrue(closeDone.await(5, TimeUnit.SECONDS))
            assertTrue(interpreter.closed.get())
        } finally {
            worker.shutdownNow()
        }
    }

    private fun mockBitmapFrame(width: Int, height: Int): Bitmap {
        return Mockito.mock(Bitmap::class.java).also {
            Mockito.`when`(it.width).thenReturn(width)
            Mockito.`when`(it.height).thenReturn(height)
        }
    }

    private fun mockBitmapWithPixels(width: Int, height: Int, argbColor: Int): Bitmap {
        val bitmap = mockBitmapFrame(width, height)
        Mockito.doAnswer { invocation ->
            val pixels = invocation.getArgument<IntArray>(0)
            pixels.fill(argbColor)
            null
        }.`when`(bitmap).getPixels(
            Mockito.any(IntArray::class.java),
            Mockito.anyInt(),
            Mockito.anyInt(),
            Mockito.anyInt(),
            Mockito.anyInt(),
            Mockito.anyInt(),
            Mockito.anyInt()
        )
        return bitmap
    }

    private fun mockRect(left: Int, top: Int, width: Int, height: Int): Rect {
        return Mockito.mock(Rect::class.java).also { rect ->
            rect.left = left
            rect.top = top
            rect.right = left + width
            rect.bottom = top + height
            Mockito.`when`(rect.width()).thenReturn(width)
            Mockito.`when`(rect.height()).thenReturn(height)
        }
    }
}

private class FakeLivenessInterpreterApi(
    private val inputShape: IntArray = intArrayOf(1, 3, 80, 80),
    var outputScores: FloatArray = floatArrayOf(0.05f, 0.90f, 0.05f),
    private val onInspectInput: ((ByteBuffer) -> Unit)? = null,
    private val onRun: (() -> Unit)? = null
) : InterpreterApi {
    val closed = AtomicBoolean(false)
    val closeCount = AtomicInteger(0)

    override fun run(input: Any, output: Any) {
        if (closed.get()) {
            throw IllegalStateException("Internal error: The Interpreter has already been closed.")
        }
        onInspectInput?.invoke((input as ByteBuffer).duplicate().order((input).order()))
        onRun?.invoke()
        if (closed.get()) {
            throw IllegalStateException("Internal error: The Interpreter has already been closed.")
        }
        @Suppress("UNCHECKED_CAST")
        val out = output as Array<FloatArray>
        out[0] = outputScores.copyOf()
    }

    override fun close() {
        closed.set(true)
        closeCount.incrementAndGet()
    }

    override fun getInputTensor(inputIndex: Int): Tensor = mockTensor(inputShape)
    override fun getOutputTensor(outputIndex: Int): Tensor = mockTensor(intArrayOf(1, outputScores.size))

    private fun mockTensor(shape: IntArray): Tensor {
        val tensor = Mockito.mock(Tensor::class.java)
        Mockito.`when`(tensor.shape()).thenReturn(shape)
        Mockito.`when`(tensor.dataType()).thenReturn(DataType.FLOAT32)
        return tensor
    }

    override fun runForMultipleInputsOutputs(inputs: Array<Any>, outputs: MutableMap<Int, Any>) = Unit
    override fun allocateTensors() = Unit
    override fun resizeInput(idx: Int, dims: IntArray) = Unit
    override fun resizeInput(idx: Int, dims: IntArray, strict: Boolean) = Unit
    override fun getInputTensorCount(): Int = 1
    override fun getInputIndex(opName: String): Int = 0
    override fun getOutputTensorCount(): Int = 1
    override fun getOutputIndex(opName: String): Int = 0
    override fun runSignature(inputs: MutableMap<String, Any>, outputs: MutableMap<String, Any>, signatureKey: String) = Unit
    override fun runSignature(inputs: MutableMap<String, Any>, outputs: MutableMap<String, Any>) = Unit
    override fun getInputTensorFromSignature(inputName: String, signatureKey: String): Tensor = getInputTensor(0)
    override fun getSignatureKeys(): Array<String> = emptyArray()
    override fun getSignatureInputs(signatureKey: String): Array<String> = emptyArray()
    override fun getSignatureOutputs(signatureKey: String): Array<String> = emptyArray()
    override fun getOutputTensorFromSignature(outputName: String, signatureKey: String): Tensor = getOutputTensor(0)
    override fun getLastNativeInferenceDurationNanoseconds(): Long? = null
}
