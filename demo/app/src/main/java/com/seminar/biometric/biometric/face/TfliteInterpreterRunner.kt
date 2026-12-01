package com.seminar.biometric.biometric.face

import android.content.Context
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.InterpreterApi
import java.io.Closeable
import java.io.FileInputStream
import java.nio.channels.FileChannel

/**
 * Shared thread-safe wrapper around [InterpreterApi] ensuring inference cannot run
 * after or concurrently with [close].
 */
internal class TfliteInterpreterRunner(
    private val interpreter: InterpreterApi
) : Closeable {

    private val lock = Any()

    @Volatile
    private var closed = false

    val isClosed: Boolean
        get() = closed

    fun <T> runIfOpen(block: (InterpreterApi) -> T): T? {
        if (closed) return null
        synchronized(lock) {
            if (closed) return null
            return block(interpreter)
        }
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            interpreter.close()
        }
    }

    companion object {
        fun openFromAssets(
            context: Context,
            assetName: String,
            numThreads: Int = 4
        ): Interpreter {
            val assetFileDescriptor = context.assets.openFd(assetName)
            val modelBuffer = assetFileDescriptor.use { afd ->
                FileInputStream(afd.fileDescriptor).use { inputStream ->
                    inputStream.channel.map(
                        FileChannel.MapMode.READ_ONLY,
                        afd.startOffset,
                        afd.declaredLength
                    )
                }
            }
            val options = Interpreter.Options().apply {
                setNumThreads(numThreads)
            }
            return Interpreter(modelBuffer, options)
        }
    }
}
