package com.seminar.biometric.biometric.face

import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.Image
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.camera.core.ExperimentalGetImage
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.Face
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetector
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.io.Closeable
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

data class NormalizedFaceBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class FaceFrameAnalysis(
    val faceCount: Int,
    val sample: DetectedFaceSample?,
    val mirroredNormalizedBox: NormalizedFaceBox?
)

/**
 * Bộ phân tích CameraX sử dụng ML Kit Face Detection + MobileFaceNetEmbedder.
 */
class CameraFaceFrameAnalyzer internal constructor(
    private val embedder: FaceEmbedder,
    private val livenessDetector: FaceLivenessDetector? = null,
    private val livenessThresholdProvider: () -> Float = { FaceTemplateStore.DEFAULT_LIVENESS_THRESHOLD },
    private val detector: FaceDetector,
    private val inputImageFactory: (Image, Int) -> InputImage,
    private val bitmapExtractor: (ImageProxy, Int) -> Bitmap,
    private val inferenceExecutor: Executor = Executor { it.run() },
    private val ownsInferenceExecutor: Boolean = false,
    private val callbackExecutor: Executor = Executor { it.run() },
    private val onFrameAnalyzed: (FaceFrameAnalysis) -> Unit
) : ImageAnalysis.Analyzer, Closeable {

    constructor(
        embedder: FaceEmbedder,
        livenessDetector: FaceLivenessDetector? = null,
        livenessThresholdProvider: () -> Float = { FaceTemplateStore.DEFAULT_LIVENESS_THRESHOLD },
        callbackExecutor: Executor = MainThreadExecutor,
        onFrameAnalyzed: (FaceFrameAnalysis) -> Unit
    ) : this(
        embedder = embedder,
        livenessDetector = livenessDetector,
        livenessThresholdProvider = livenessThresholdProvider,
        detector = FaceDetection.getClient(
            FaceDetectorOptions.Builder()
                .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
                .setClassificationMode(FaceDetectorOptions.CLASSIFICATION_MODE_ALL)
                .setMinFaceSize(0.18f)
                .build()
        ),
        inputImageFactory = { mediaImage, rotation -> InputImage.fromMediaImage(mediaImage, rotation) },
        bitmapExtractor = { proxy, rotation -> rotateBitmap(proxy.toBitmap(), rotation) },
        inferenceExecutor = Executors.newSingleThreadExecutor(),
        ownsInferenceExecutor = true,
        callbackExecutor = callbackExecutor,
        onFrameAnalyzed = onFrameAnalyzed
    )

    private val isProcessing = AtomicBoolean(false)
    private val isClosed = AtomicBoolean(false)
    private val detectorLock = Any()

    // Ensure late ML Kit task completions still close ImageProxy if inferenceExecutor has shut down.
    private val taskListenerExecutor = Executor { command ->
        if (isClosed.get()) {
            command.run()
        } else {
            try {
                inferenceExecutor.execute(command)
            } catch (_: RejectedExecutionException) {
                command.run()
            }
        }
    }

    @OptIn(ExperimentalGetImage::class)
    override fun analyze(imageProxy: ImageProxy) {
        if (isClosed.get()) {
            imageProxy.close()
            return
        }

        val mediaImage = imageProxy.image
        if (mediaImage == null || !isProcessing.compareAndSet(false, true)) {
            imageProxy.close()
            return
        }

        val rotationDegrees = imageProxy.imageInfo.rotationDegrees
        val rotatedWidth = if (rotationDegrees == 90 || rotationDegrees == 270) imageProxy.height else imageProxy.width
        val rotatedHeight = if (rotationDegrees == 90 || rotationDegrees == 270) imageProxy.width else imageProxy.height

        val task = try {
            val inputImage = inputImageFactory(mediaImage, rotationDegrees)
            synchronized(detectorLock) {
                if (isClosed.get()) null else detector.process(inputImage)
            }
        } catch (_: Throwable) {
            null
        }

        if (task == null) {
            isProcessing.set(false)
            imageProxy.close()
            return
        }

        task.addOnCompleteListener(taskListenerExecutor) { completedTask ->
            var resultToEmit: FaceFrameAnalysis? = null
            try {
                if (!isClosed.get()) {
                    if (completedTask.isSuccessful) {
                        val faces = completedTask.result ?: emptyList()
                        resultToEmit = buildAnalysisResult(
                            imageProxy = imageProxy,
                            rotationDegrees = rotationDegrees,
                            frameWidth = rotatedWidth,
                            frameHeight = rotatedHeight,
                            faces = faces
                        )
                    } else if (!completedTask.isCanceled) {
                        resultToEmit = FaceFrameAnalysis(
                            faceCount = 0,
                            sample = null,
                            mirroredNormalizedBox = null
                        )
                    }
                }
            } catch (_: Throwable) {
                if (!isClosed.get()) {
                    resultToEmit = FaceFrameAnalysis(
                        faceCount = 0,
                        sample = null,
                        mirroredNormalizedBox = null
                    )
                }
            } finally {
                isProcessing.set(false)
                imageProxy.close()
            }

            val pendingResult = resultToEmit
            if (pendingResult != null && !isClosed.get()) {
                try {
                    callbackExecutor.execute {
                        if (!isClosed.get()) {
                            onFrameAnalyzed(pendingResult)
                        }
                    }
                } catch (_: RejectedExecutionException) {
                    // Ignore late UI emission if caller executor was already shut down.
                }
            }
        }
    }

    private fun buildAnalysisResult(
        imageProxy: ImageProxy,
        rotationDegrees: Int,
        frameWidth: Int,
        frameHeight: Int,
        faces: List<Face>
    ): FaceFrameAnalysis {
        if (isClosed.get() || faces.isEmpty()) {
            return FaceFrameAnalysis(faceCount = 0, sample = null, mirroredNormalizedBox = null)
        }

        val primaryFace = faces.maxByOrNull { it.boundingBox.width() * it.boundingBox.height() }
            ?: return FaceFrameAnalysis(faceCount = 0, sample = null, mirroredNormalizedBox = null)

        val box = primaryFace.boundingBox
        val safeW = frameWidth.coerceAtLeast(1).toFloat()
        val safeH = frameHeight.coerceAtLeast(1).toFloat()

        // Preview camera trước hiển thị dạng gương (mirror theo trục X)
        val mirroredBox = NormalizedFaceBox(
            left = (1f - box.right / safeW).coerceIn(0f, 1f),
            top = (box.top / safeH).coerceIn(0f, 1f),
            right = (1f - box.left / safeW).coerceIn(0f, 1f),
            bottom = (box.bottom / safeH).coerceIn(0f, 1f)
        )

        if (isClosed.get()) {
            return FaceFrameAnalysis(faceCount = 0, sample = null, mirroredNormalizedBox = null)
        }

        val rotatedBitmap = bitmapExtractor(imageProxy, rotationDegrees)
        var livenessScore: Float? = null
        val embedding = try {
            if (isClosed.get()) {
                null
            } else if (livenessDetector != null) {
                livenessScore = livenessDetector.extractLivenessScore(rotatedBitmap, box)
                if (!isClosed.get() && livenessScore != null && livenessScore >= livenessThresholdProvider()) {
                    embedder.extractEmbedding(rotatedBitmap, box)
                } else {
                    null
                }
            } else {
                embedder.extractEmbedding(rotatedBitmap, box)
            }
        } finally {
            rotatedBitmap.recycle()
        }

        val sample = DetectedFaceSample(
            boundingBoxWidthRatio = box.width() / safeW,
            leftEyeOpenProbability = primaryFace.leftEyeOpenProbability,
            rightEyeOpenProbability = primaryFace.rightEyeOpenProbability,
            headEulerAngleX = primaryFace.headEulerAngleX,
            headEulerAngleY = primaryFace.headEulerAngleY,
            headEulerAngleZ = primaryFace.headEulerAngleZ,
            embedding = embedding,
            livenessScore = livenessScore
        )

        return FaceFrameAnalysis(
            faceCount = faces.size,
            sample = sample,
            mirroredNormalizedBox = mirroredBox
        )
    }

    override fun close() {
        if (!isClosed.compareAndSet(false, true)) return
        synchronized(detectorLock) {
            runCatching { detector.close() }
        }
        if (ownsInferenceExecutor && inferenceExecutor is ExecutorService) {
            inferenceExecutor.shutdown()
        }
    }

    private object MainThreadExecutor : Executor {
        private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

        override fun execute(command: Runnable) {
            if (Looper.myLooper() == Looper.getMainLooper()) {
                command.run()
            } else {
                mainHandler.post(command)
            }
        }
    }

    private companion object {
        fun rotateBitmap(source: Bitmap, rotationDegrees: Int): Bitmap {
            if (rotationDegrees == 0) return source
            val matrix = Matrix().apply { postRotate(rotationDegrees.toFloat()) }
            val rotated = Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
            if (rotated !== source) {
                source.recycle()
            }
            return rotated
        }
    }
}
