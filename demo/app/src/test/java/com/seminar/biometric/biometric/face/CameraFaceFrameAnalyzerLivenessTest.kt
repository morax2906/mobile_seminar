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
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.ArgumentMatchers.any
import org.mockito.Mockito
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class CameraFaceFrameAnalyzerLivenessTest {

    @Test
    fun `skips embedding extraction when liveness score is below threshold and emits liveness score`() {
        val livenessDetector = FakeLivenessDetector(nextScore = 0.22f)
        val embedder = CountingFakeEmbedder()
        val task = PendingFaceTask()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java))).thenReturn(task)

        val emitted = mutableListOf<FaceFrameAnalysis>()
        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            livenessDetector = livenessDetector,
            livenessThresholdProvider = { 0.55f },
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = { emitted.add(it) }
        )

        val proxy = mockImageProxy()
        analyzer.analyze(proxy)
        task.complete(listOf(mockFace()))

        assertEquals(1, emitted.size)
        val sample = emitted.single().sample
        assertNotNull(sample)
        assertEquals(0.22f, sample!!.livenessScore!!, 0.0001f)
        assertNull(sample.embedding)
        assertEquals(0, embedder.extractCalls.get())
        Mockito.verify(proxy, Mockito.times(1)).close()
    }

    @Test
    fun `skips embedding extraction when liveness detector returns null`() {
        val livenessDetector = FakeLivenessDetector(nextScore = null)
        val embedder = CountingFakeEmbedder()
        val task = PendingFaceTask()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java))).thenReturn(task)

        val emitted = mutableListOf<FaceFrameAnalysis>()
        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            livenessDetector = livenessDetector,
            livenessThresholdProvider = { 0.55f },
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = { emitted.add(it) }
        )

        val proxy = mockImageProxy()
        analyzer.analyze(proxy)
        task.complete(listOf(mockFace()))

        assertEquals(1, emitted.size)
        val sample = emitted.single().sample
        assertNotNull(sample)
        assertNull(sample!!.livenessScore)
        assertNull(sample.embedding)
        assertEquals(0, embedder.extractCalls.get())
    }

    @Test
    fun `extracts embedding only when liveness score meets dynamic threshold`() {
        val livenessDetector = FakeLivenessDetector(nextScore = 0.62f)
        val embedder = CountingFakeEmbedder(embedding = floatArrayOf(0.6f, 0.8f))
        var dynamicThreshold = 0.70f

        val task1 = PendingFaceTask()
        val task2 = PendingFaceTask()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java)))
            .thenReturn(task1)
            .thenReturn(task2)

        val emitted = mutableListOf<FaceFrameAnalysis>()
        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            livenessDetector = livenessDetector,
            livenessThresholdProvider = { dynamicThreshold },
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = { emitted.add(it) }
        )

        analyzer.analyze(mockImageProxy())
        task1.complete(listOf(mockFace()))
        assertEquals(0, embedder.extractCalls.get())
        assertNull(emitted[0].sample!!.embedding)

        dynamicThreshold = 0.55f
        analyzer.analyze(mockImageProxy())
        task2.complete(listOf(mockFace()))
        assertEquals(1, embedder.extractCalls.get())
        assertEquals(0.62f, emitted[1].sample!!.livenessScore!!, 0.0001f)
        assertArrayEquals(floatArrayOf(0.6f, 0.8f), emitted[1].sample!!.embedding, 0.0001f)
    }

    @Test
    fun `late ML Kit completion after close does not invoke livenessDetector or embedder`() {
        val livenessDetector = FakeLivenessDetector(nextScore = 0.90f)
        val embedder = CountingFakeEmbedder()
        val task = PendingFaceTask()
        val detector = Mockito.mock(FaceDetector::class.java)
        Mockito.`when`(detector.process(any(InputImage::class.java))).thenReturn(task)

        val emitted = mutableListOf<FaceFrameAnalysis>()
        val analyzer = CameraFaceFrameAnalyzer(
            embedder = embedder,
            livenessDetector = livenessDetector,
            livenessThresholdProvider = { 0.55f },
            detector = detector,
            inputImageFactory = { _, _ -> Mockito.mock(InputImage::class.java) },
            bitmapExtractor = { _, _ -> Mockito.mock(Bitmap::class.java) },
            onFrameAnalyzed = { emitted.add(it) }
        )

        val proxy = mockImageProxy()
        analyzer.analyze(proxy)
        analyzer.close()
        livenessDetector.close()
        embedder.close()

        task.complete(listOf(mockFace()))

        assertEquals(0, livenessDetector.calls.get())
        assertEquals(0, embedder.extractCalls.get())
        assertTrue(emitted.isEmpty())
        Mockito.verify(proxy, Mockito.times(1)).close()
    }

    private fun mockImageProxy(): ImageProxy {
        val image = Mockito.mock(Image::class.java)
        val info = Mockito.mock(ImageInfo::class.java)
        Mockito.`when`(info.rotationDegrees).thenReturn(0)
        return Mockito.mock(ImageProxy::class.java).also {
            Mockito.`when`(it.image).thenReturn(image)
            Mockito.`when`(it.imageInfo).thenReturn(info)
            Mockito.`when`(it.width).thenReturn(480)
            Mockito.`when`(it.height).thenReturn(640)
        }
    }

    private fun mockFace(): Face {
        val box = Mockito.mock(Rect::class.java)
        Mockito.`when`(box.width()).thenReturn(200)
        Mockito.`when`(box.height()).thenReturn(200)
        return Mockito.mock(Face::class.java).also {
            Mockito.`when`(it.boundingBox).thenReturn(box)
            Mockito.`when`(it.leftEyeOpenProbability).thenReturn(0.95f)
            Mockito.`when`(it.rightEyeOpenProbability).thenReturn(0.95f)
        }
    }
}

private class FakeLivenessDetector(
    private val nextScore: Float?
) : FaceLivenessDetector {
    val calls = AtomicInteger(0)
    private var closed = false

    override fun extractLivenessScore(frameBitmap: Bitmap, faceBoundingBox: Rect): Float? {
        if (closed) throw IllegalStateException("Liveness detector already closed")
        calls.incrementAndGet()
        return nextScore
    }

    override fun close() {
        closed = true
    }
}

private class CountingFakeEmbedder(
    private val embedding: FloatArray = floatArrayOf(1f, 0f)
) : FaceEmbedder {
    val extractCalls = AtomicInteger(0)
    private var closed = false

    override fun extractEmbedding(frameBitmap: Bitmap, faceBoundingBox: Rect): FloatArray? {
        if (closed) throw IllegalStateException("Embedder already closed")
        extractCalls.incrementAndGet()
        return embedding.copyOf()
    }

    override fun close() {
        closed = true
    }
}

private class PendingFaceTask : Task<List<Face>>() {
    private val completeListeners = mutableListOf<Pair<Executor?, OnCompleteListener<List<Face>>>>()
    private var completed = false
    private var resultValue: List<Face>? = null

    fun complete(faces: List<Face>) {
        completed = true
        resultValue = faces
        completeListeners.forEach { (executor, listener) ->
            val runnable = Runnable { listener.onComplete(this) }
            if (executor != null) executor.execute(runnable) else runnable.run()
        }
    }

    override fun isComplete(): Boolean = completed
    override fun isSuccessful(): Boolean = completed
    override fun isCanceled(): Boolean = false
    override fun getResult(): List<Face> = resultValue ?: emptyList()
    override fun <X : Throwable?> getResult(exceptionType: Class<X>): List<Face> = getResult()
    override fun getException(): Exception? = null
    override fun addOnSuccessListener(listener: OnSuccessListener<in List<Face>>): Task<List<Face>> = this
    override fun addOnSuccessListener(executor: Executor, listener: OnSuccessListener<in List<Face>>): Task<List<Face>> = this
    override fun addOnSuccessListener(activity: Activity, listener: OnSuccessListener<in List<Face>>): Task<List<Face>> = this
    override fun addOnFailureListener(listener: OnFailureListener): Task<List<Face>> = this
    override fun addOnFailureListener(executor: Executor, listener: OnFailureListener): Task<List<Face>> = this
    override fun addOnFailureListener(activity: Activity, listener: OnFailureListener): Task<List<Face>> = this
    override fun addOnCompleteListener(listener: OnCompleteListener<List<Face>>): Task<List<Face>> {
        completeListeners.add(null to listener)
        return this
    }
    override fun addOnCompleteListener(executor: Executor, listener: OnCompleteListener<List<Face>>): Task<List<Face>> {
        completeListeners.add(executor to listener)
        return this
    }
    override fun addOnCompleteListener(activity: Activity, listener: OnCompleteListener<List<Face>>): Task<List<Face>> = this
}
