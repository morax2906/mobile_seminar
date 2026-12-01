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
    fun `extractLivenessScore returns live class probability from softmax output`() {
        val interpreter = FakeLivenessInterpreterApi(
            inputShape = intArrayOf(1, 3, 80, 80),
            outputScores = floatArrayOf(0.82f, 0.12f, 0.06f) // spoof print/replay vs live class[1]
        )
        val detector = SilentFaceAntiSpoofingDetector(
            interpreter = interpreter,
            preprocessFace = { _, _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val spoofScore = detector.extractLivenessScore(
            frameBitmap = Mockito.mock(Bitmap::class.java),
            faceBoundingBox = Mockito.mock(Rect::class.java)
        )
        assertNotNull(spoofScore)
        assertEquals(0.12f, spoofScore!!, 0.0001f)

        interpreter.outputScores = floatArrayOf(0.03f, 0.94f, 0.03f)
        val liveScore = detector.extractLivenessScore(
            frameBitmap = Mockito.mock(Bitmap::class.java),
            faceBoundingBox = Mockito.mock(Rect::class.java)
        )
        assertNotNull(liveScore)
        assertEquals(0.94f, liveScore!!, 0.0001f)
    }

    @Test
    fun `returns null safely when extractLivenessScore is called after close`() {
        val interpreter = FakeLivenessInterpreterApi()
        val detector = SilentFaceAntiSpoofingDetector(
            interpreter = interpreter,
            preprocessFace = { _, _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        detector.close()
        detector.close()

        val score = detector.extractLivenessScore(
            frameBitmap = Mockito.mock(Bitmap::class.java),
            faceBoundingBox = Mockito.mock(Rect::class.java)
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
            preprocessFace = { _, _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<Float?> {
                detector.extractLivenessScore(
                    frameBitmap = Mockito.mock(Bitmap::class.java),
                    faceBoundingBox = Mockito.mock(Rect::class.java)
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
}

private class FakeLivenessInterpreterApi(
    private val inputShape: IntArray = intArrayOf(1, 3, 80, 80),
    var outputScores: FloatArray = floatArrayOf(0.05f, 0.90f, 0.05f),
    private val onRun: (() -> Unit)? = null
) : InterpreterApi {
    val closed = AtomicBoolean(false)
    val closeCount = AtomicInteger(0)

    override fun run(input: Any, output: Any) {
        if (closed.get()) {
            throw IllegalStateException("Internal error: The Interpreter has already been closed.")
        }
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
