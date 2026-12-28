package com.whiteboard2.app.calc

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.File
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reads math from the pen strokes themselves, not from a picture of them.
 *
 * Uses ink2latex by Kazi Abu Rousan (https://github.com/aburousan/ink2latex), trained on MathWriting
 * (Gervais et al., 2024, Google Research). The weights are CC BY-NC-SA 4.0: noncommercial use only.
 */
class Ink2LatexOcrBackend(
    private val modelDir: File,
    private val threads: Int = DEFAULT_THREADS,
) : MathOcrBackend, AutoCloseable {

    constructor(modelManager: OcrModelManager) : this(modelManager.modelDir)

    /** Guards the sessions: loading, inference and closing never overlap. */
    private val inferMutex = Mutex()
    private var loaded: Sessions? = null

    @Volatile
    private var closed = false

    private class Sessions(
        val env: OrtEnvironment,
        val encoder: OrtSession,
        val decoder: OrtSession,
        val vocabulary: Ink2LatexVocabulary,
    ) : AutoCloseable {
        override fun close() {
            encoder.close()
            decoder.close()
        }
    }

    // Call with inferMutex held.
    private fun ensureLoaded(): Sessions {
        check(!closed) { "OCR backend is closed" }
        loaded?.let { return it }
        val vocabulary = Ink2LatexVocabulary.fromFile(File(modelDir, VOCABULARY_FILENAME))
        val env = OrtEnvironment.getEnvironment()
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(threads)
            options.setInterOpNumThreads(1)
            val encoder = env.createSession(File(modelDir, ENCODER_FILENAME).path, options)
            val decoder = try {
                env.createSession(File(modelDir, DECODER_FILENAME).path, options)
            } catch (e: Throwable) {
                encoder.close()
                throw e
            }
            Sessions(env, encoder, decoder, vocabulary).also { loaded = it }
        }
    }

    override suspend fun recognize(strokes: List<WbStroke>): MathOcrResult = withContext(Dispatchers.Default) {
        inferMutex.withLock {
            val sessions = ensureLoaded()
            val startNanos = System.nanoTime()
            val paths = strokes.filter { it.tool != WbTool.ERASER }.mapNotNull { it.penPath() }
            val features = Ink2LatexFeatures.extract(paths)
            require(features.isNotEmpty()) { "Cannot recognize an empty stroke list" }
            val tokens = OrtSession.RunOptions().use { options ->
                terminateOnCancel(options) { infer(sessions, features, options) }
            }
            MathOcrResult(sessions.vocabulary.decode(tokens), (System.nanoTime() - startNanos) / 1_000_000L)
        }
    }

    /** Returns at once. The sessions are freed when the running inference, if any, has ended. */
    @OptIn(DelicateCoroutinesApi::class)
    override fun close() {
        closed = true
        GlobalScope.launch(Dispatchers.Default) {
            inferMutex.withLock {
                loaded?.close()
                loaded = null
            }
        }
    }

    private suspend fun infer(sessions: Sessions, features: FloatArray, options: OrtSession.RunOptions): List<Int> {
        val env = sessions.env
        val count = features.size / Ink2LatexFeatures.COLUMNS
        val shape = longArrayOf(1, count.toLong(), Ink2LatexFeatures.COLUMNS.toLong())
        return OnnxTensor.createTensor(env, FloatBuffer.wrap(features), shape).use { points ->
            val allValid = ByteBuffer.allocateDirect(count).apply { repeat(count) { put(1) } }.rewind() as ByteBuffer
            OnnxTensor.createTensor(env, allValid, longArrayOf(1, count.toLong()), OnnxJavaType.BOOL).use { mask ->
                sessions.encoder.run(mapOf("points" to points, "point_mask" to mask), options).use { encoded ->
                    decode(sessions, encoded, options)
                }
            }
        }
    }

    /** Writes the most likely token after the ones so far, until the model says that the formula ends. */
    private suspend fun decode(
        sessions: Sessions,
        encoded: OrtSession.Result,
        options: OrtSession.RunOptions,
    ): List<Int> {
        val memory = encoded.get("memory").get() as OnnxTensor
        val memoryMask = encoded.get("memory_mask").get() as OnnxTensor
        val tokens = arrayListOf(Ink2LatexVocabulary.START)
        while (tokens.size <= MAX_TOKENS) {
            currentCoroutineContext().ensureActive()
            val previous = LongBuffer.wrap(LongArray(tokens.size) { tokens[it].toLong() })
            val next = OnnxTensor.createTensor(sessions.env, previous, longArrayOf(1, tokens.size.toLong())).use {
                val inputs = mapOf("previous_tokens" to it, "memory" to memory, "memory_mask" to memoryMask)
                sessions.decoder.run(inputs, options).use { result ->
                    val scores = (result.get("logits").get() as OnnxTensor).floatBuffer
                    // The ids before END are padding and START, which are never an answer.
                    (Ink2LatexVocabulary.END until scores.limit()).maxBy { id -> scores.get(id) }
                }
            }
            if (next == Ink2LatexVocabulary.END) break
            tokens += next
        }
        return tokens.drop(1)
    }

    companion object {
        private const val DEFAULT_THREADS = 2
        private const val MAX_TOKENS = 160
        private const val REVISION = "9c7e01ecc67e8d3d8c52542e63f1ba4a99b4fdaa"
        private const val ENCODER_FILENAME = "encoder.onnx"
        private const val DECODER_FILENAME = "decoder.onnx"
        private const val VOCABULARY_FILENAME = "vocab.json"

        internal val MODEL = OcrModel(
            directory = "ink2latex-r3-photo",
            baseUrl = "https://raw.githubusercontent.com/aburousan/ink2latex/$REVISION/demo/models",
            files = listOf(
                ModelFileSpec(ENCODER_FILENAME, 22_130_786L, "6d1c9ecea0b16c166c4a5bcd6aa651d84e155de63269f2b723813f2cfe9befde"),
                ModelFileSpec(DECODER_FILENAME, 17_643_308L, "559be7d00c9256699eb9a9f9cafb7b0b497b02e9301998bdcc240b27b16af2f5"),
                ModelFileSpec(VOCABULARY_FILENAME, 3_103L, "5bb5b43c9c92bc72028a50f8f5a02aad637d0803ee21eec45b8f9e1820696577"),
            ),
        )
    }
}
