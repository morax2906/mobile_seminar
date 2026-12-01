package com.seminar.biometric.biometric.face

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Rect
import android.media.Image
import androidx.camera.core.ImageInfo
import androidx.camera.core.ImageProxy
import com.google.android.gms.tasks.OnCompleteListener
import com.google.android.gms.tasks.OnFailureListener
import com.google.android.gms.tasks.OnSuccessListener
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetector
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import org.tensorflow.lite.DataType
import org.tensorflow.lite.InterpreterApi
import org.tensorflow.lite.Tensor
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class CameraFaceFrameAnalyzerLifecycleTest {

    @Test
    fun `in-flight ML Kit completion after analyzer and embedder close does not crash or emit frame`() {
        val interpreter = FakeInterpreterApi()
        val embedder = MobileFaceNetEmbedder(
            interpreter = interpreter,
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val pendingTask = FakeTask<List<Face>>()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java))).thenReturn(pendingTask)

        val imageProxy = mockImageProxy()
        val emittedResults = mutableListOf<FaceFrameAnalysis>()

        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = { emittedResults.add(it) }
        )

        analyzer.analyze(imageProxy)

        // Simulates FaceScanActivity DisposableEffect.onDispose closing analyzer and embedder
        // while an ML Kit Task from an already-submitted frame is still in flight.
        analyzer.close()
        embedder.close()

        val face = mockDetectedFace()
        pendingTask.completeSuccess(listOf(face))

        assertTrue(emittedResults.isEmpty())
        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun `MobileFaceNetEmbedder returns null when extractEmbedding is called after close`() {
        val interpreter = FakeInterpreterApi()
        val embedder = MobileFaceNetEmbedder(
            interpreter = interpreter,
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        embedder.close()
        embedder.close()

        val result = embedder.extractEmbedding(
            frameBitmap = Mockito.mock(Bitmap::class.java),
            faceBoundingBox = Mockito.mock(Rect::class.java)
        )

        assertNull(result)
        assertEquals(1, interpreter.closeCount.get())
    }

    @Test
    fun `MobileFaceNetEmbedder close waits for in-flight inference before closing interpreter`() {
        val inferenceStarted = CountDownLatch(1)
        val allowInferenceFinish = CountDownLatch(1)
        val interpreter = FakeInterpreterApi(
            onRun = {
                inferenceStarted.countDown()
                assertTrue(allowInferenceFinish.await(5, TimeUnit.SECONDS))
            }
        )
        val embedder = MobileFaceNetEmbedder(
            interpreter = interpreter,
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val worker = Executors.newSingleThreadExecutor()
        try {
            val future = worker.submit<FloatArray?> {
                embedder.extractEmbedding(
                    frameBitmap = Mockito.mock(Bitmap::class.java),
                    faceBoundingBox = Mockito.mock(Rect::class.java)
                )
            }

            assertTrue(inferenceStarted.await(5, TimeUnit.SECONDS))

            val closeFinished = CountDownLatch(1)
            val closer = Thread {
                embedder.close()
                closeFinished.countDown()
            }
            closer.start()

            // Interpreter must stay open while run() is actively executing.
            assertFalse(closeFinished.await(150, TimeUnit.MILLISECONDS))
            assertFalse(interpreter.closed.get())

            allowInferenceFinish.countDown()

            val embedding = future.get(5, TimeUnit.SECONDS)
            assertNotNull(embedding)
            assertTrue(closeFinished.await(5, TimeUnit.SECONDS))
            assertTrue(interpreter.closed.get())
            assertNull(
                embedder.extractEmbedding(
                    frameBitmap = Mockito.mock(Bitmap::class.java),
                    faceBoundingBox = Mockito.mock(Rect::class.java)
                )
            )
        } finally {
            worker.shutdownNow()
        }
    }

    @Test
    fun `analyze after close closes imageProxy immediately without invoking detector`() {
        val embedder = MobileFaceNetEmbedder(
            interpreter = FakeInterpreterApi(),
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )
        val detector = Mockito.mock(FaceDetector::class.java)
        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = {}
        )

        analyzer.close()

        val imageProxy = mockImageProxy()
        analyzer.analyze(imageProxy)

        Mockito.verify(detector, Mockito.never()).process(any(InputImage::class.java))
        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun `late ML Kit completion after close shuts down owned executor does not throw and still closes imageProxy`() {
        val interpreter = FakeInterpreterApi()
        val embedder = MobileFaceNetEmbedder(
            interpreter = interpreter,
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val pendingTask = FakeTask<List<Face>>()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java))).thenReturn(pendingTask)

        val ownedExecutor = Executors.newSingleThreadExecutor()
        val imageProxy = mockImageProxy()
        val emittedResults = mutableListOf<FaceFrameAnalysis>()

        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            inferenceExecutor = ownedExecutor,
            ownsInferenceExecutor = true,
            callbackExecutor = Executor { it.run() },
            onFrameAnalyzed = { emittedResults.add(it) }
        )

        analyzer.analyze(imageProxy)
        analyzer.close()
        embedder.close()

        assertTrue(ownedExecutor.isShutdown)

        // Complete from another thread (simulating ML Kit background thread after executor shutdown)
        val uncaught = AtomicReference<Throwable?>()
        val completionThread = Thread {
            pendingTask.completeSuccess(listOf(mockDetectedFace()))
        }.apply {
            setUncaughtExceptionHandler { _, throwable -> uncaught.set(throwable) }
        }
        completionThread.start()
        completionThread.join(5000)

        assertFalse(completionThread.isAlive)
        assertNull(uncaught.get())
        assertTrue(emittedResults.isEmpty())
        Mockito.verify(imageProxy, Mockito.times(1)).close()
    }

    @Test
    fun `normal completion runs inference off caller thread and resets processing after failure`() {
        val interpreter = FakeInterpreterApi()
        val embedder = MobileFaceNetEmbedder(
            interpreter = interpreter,
            preprocessBitmap = { _, _, _, _ -> ByteBuffer.allocate(4) }
        )

        val task1 = FakeTask<List<Face>>()
        val task2 = FakeTask<List<Face>>()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java)))
            .thenReturn(task1)
            .thenReturn(task2)

        val inferenceExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "test-inference-worker")
        }
        val callbackThreadNames = mutableListOf<String>()
        val extractorThreadNames = mutableListOf<String>()
        val emittedResults = mutableListOf<FaceFrameAnalysis>()
        val firstCallbackLatch = CountDownLatch(1)
        val secondCallbackLatch = CountDownLatch(1)

        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ ->
                extractorThreadNames.add(Thread.currentThread().name)
                Mockito.mock(Bitmap::class.java)
            },
            inferenceExecutor = inferenceExecutor,
            ownsInferenceExecutor = true,
            callbackExecutor = Executor { runnable ->
                callbackThreadNames.add("dispatched")
                runnable.run()
                if (emittedResults.size == 1) {
                    firstCallbackLatch.countDown()
                } else {
                    secondCallbackLatch.countDown()
                }
            },
            onFrameAnalyzed = { emittedResults.add(it) }
        )

        try {
            val proxy1 = mockImageProxy()
            analyzer.analyze(proxy1)
            task1.completeFailure(RuntimeException("Transient ML Kit error"))
            assertTrue(firstCallbackLatch.await(5, TimeUnit.SECONDS))

            val proxy2 = mockImageProxy()
            analyzer.analyze(proxy2)
            task2.completeSuccess(listOf(mockDetectedFace()))

            assertTrue(secondCallbackLatch.await(5, TimeUnit.SECONDS))
            assertEquals(2, emittedResults.size)
            assertNull(emittedResults[0].sample)
            assertNotNull(emittedResults[1].sample)
            assertNotNull(emittedResults[1].sample!!.embedding)
            assertEquals(listOf("test-inference-worker"), extractorThreadNames)
            assertEquals(2, callbackThreadNames.size)
            Mockito.verify(proxy1, Mockito.times(1)).close()
            Mockito.verify(proxy2, Mockito.times(1)).close()
        } finally {
            analyzer.close()
            embedder.close()
        }
    }

    private fun mockImageProxy(): ImageProxy {
        val image = Mockito.mock(Image::class.java)
        val imageInfo = Mockito.mock(ImageInfo::class.java)
        Mockito.`when`(imageInfo.rotationDegrees).thenReturn(0)

        val proxy = Mockito.mock(ImageProxy::class.java)
        Mockito.`when`(proxy.image).thenReturn(image)
        Mockito.`when`(proxy.imageInfo).thenReturn(imageInfo)
        Mockito.`when`(proxy.width).thenReturn(480)
        Mockito.`when`(proxy.height).thenReturn(640)
        return proxy
    }

    private fun mockDetectedFace(): Face {
        val box = Mockito.mock(Rect::class.java)
        Mockito.`when`(box.width()).thenReturn(200)
        Mockito.`when`(box.height()).thenReturn(200)

        val face = Mockito.mock(Face::class.java)
        Mockito.`when`(face.boundingBox).thenReturn(box)
        Mockito.`when`(face.leftEyeOpenProbability).thenReturn(0.95f)
        Mockito.`when`(face.rightEyeOpenProbability).thenReturn(0.95f)
        Mockito.`when`(face.headEulerAngleX).thenReturn(0f)
        Mockito.`when`(face.headEulerAngleY).thenReturn(0f)
        Mockito.`when`(face.headEulerAngleZ).thenReturn(0f)
        return face
    }
}

private class FakeInterpreterApi(
    private val embeddingDim: Int = 192,
    private val onRun: (() -> Unit)? = null
) : InterpreterApi {
    val closed = AtomicBoolean(false)
    val closeCount = AtomicInteger(0)

    override fun run(input: Any, output: Any) {
        checkNotClosed()
        onRun?.invoke()
        checkNotClosed()
        @Suppress("UNCHECKED_CAST")
        val outArray = output as Array<FloatArray>
        outArray[0] = FloatArray(embeddingDim) { 0.5f }
    }

    override fun close() {
        closed.set(true)
        closeCount.incrementAndGet()
    }

    private fun checkNotClosed() {
        if (closed.get()) {
            throw IllegalStateException("Internal error: The Interpreter has already been closed.")
        }
    }

    override fun getInputTensor(inputIndex: Int): Tensor = fakeTensor(intArrayOf(1, 112, 112, 3))
    override fun getOutputTensor(outputIndex: Int): Tensor = fakeTensor(intArrayOf(1, embeddingDim))

    private fun fakeTensor(shape: IntArray): Tensor {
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

private class FakeTask<T> : Task<T>() {
    private val successListeners = mutableListOf<Pair<Executor?, OnSuccessListener<in T>>>()
    private val failureListeners = mutableListOf<Pair<Executor?, OnFailureListener>>()
    private val completeListeners = mutableListOf<Pair<Executor?, OnCompleteListener<T>>>()

    private var complete = false
    private var successful = false
    private var canceled = false
    private var resultValue: T? = null
    private var errorValue: Exception? = null

    fun completeSuccess(value: T) {
        complete = true
        successful = true
        resultValue = value

        successListeners.forEach { (executor, listener) ->
            val runnable = Runnable { listener.onSuccess(value) }
            if (executor != null) executor.execute(runnable) else runnable.run()
        }
        completeListeners.forEach { (executor, listener) ->
            val runnable = Runnable { listener.onComplete(this) }
            if (executor != null) executor.execute(runnable) else runnable.run()
        }
    }

    fun completeFailure(error: Exception) {
        complete = true
        successful = false
        errorValue = error

        failureListeners.forEach { (executor, listener) ->
            val runnable = Runnable { listener.onFailure(error) }
            if (executor != null) executor.execute(runnable) else runnable.run()
        }
        completeListeners.forEach { (executor, listener) ->
            val runnable = Runnable { listener.onComplete(this) }
            if (executor != null) executor.execute(runnable) else runnable.run()
        }
    }

    override fun isComplete(): Boolean = complete
    override fun isSuccessful(): Boolean = successful
    override fun isCanceled(): Boolean = canceled
    override fun getResult(): T = resultValue ?: throw IllegalStateException("No result")
    override fun <X : Throwable?> getResult(exceptionType: Class<X>): T = getResult()
    override fun getException(): Exception? = errorValue

    override fun addOnSuccessListener(listener: OnSuccessListener<in T>): Task<T> {
        successListeners.add(null to listener)
        return this
    }

    override fun addOnSuccessListener(executor: Executor, listener: OnSuccessListener<in T>): Task<T> {
        successListeners.add(executor to listener)
        return this
    }

    override fun addOnSuccessListener(activity: Activity, listener: OnSuccessListener<in T>): Task<T> =
        addOnSuccessListener(listener)

    override fun addOnFailureListener(listener: OnFailureListener): Task<T> {
        failureListeners.add(null to listener)
        return this
    }

    override fun addOnFailureListener(executor: Executor, listener: OnFailureListener): Task<T> {
        failureListeners.add(executor to listener)
        return this
    }

    override fun addOnFailureListener(activity: Activity, listener: OnFailureListener): Task<T> =
        addOnFailureListener(listener)

    override fun addOnCompleteListener(listener: OnCompleteListener<T>): Task<T> {
        completeListeners.add(null to listener)
        return this
    }

    override fun addOnCompleteListener(executor: Executor, listener: OnCompleteListener<T>): Task<T> {
        completeListeners.add(executor to listener)
        return this
    }

    override fun addOnCompleteListener(activity: Activity, listener: OnCompleteListener<T>): Task<T> =
        addOnCompleteListener(listener)
}
