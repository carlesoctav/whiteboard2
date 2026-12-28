package com.whiteboard2.app.calc

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtException
import ai.onnxruntime.OrtSession
import com.whiteboard2.calc.MathOcrBackend
import com.whiteboard2.calc.MathOcrResult
import com.whiteboard2.model.WbStroke
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class Pix2TextOcrBackend(
    private val modelDir: File,
    private val intraOpNumThreads: Int = DEFAULT_INTRA_OP_THREADS,
    private val maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
) : MathOcrBackend, AutoCloseable {

    constructor(
        modelManager: Pix2TextModelManager,
        intraOpNumThreads: Int = DEFAULT_INTRA_OP_THREADS,
        maxNewTokens: Int = DEFAULT_MAX_NEW_TOKENS,
    ) : this(modelManager.modelDir, intraOpNumThreads, maxNewTokens)

    /** Guards the sessions: loading, inference and closing never overlap. */
    private val inferMutex = Mutex()
    private var loaded: LoadedSessions? = null

    @Volatile
    private var closed = false

    private class LoadedSessions(
        val env: OrtEnvironment,
        val encoder: OrtSession,
        val decoder: OrtSession,
        val tokenizer: Pix2TextTokenizer,
    ) : AutoCloseable {
        override fun close() {
            encoder.close()
            decoder.close()
        }
    }

    // Call with inferMutex held.
    private fun ensureLoaded(): LoadedSessions {
        check(!closed) { "OCR backend is closed" }
        loaded?.let { return it }
        val encoderFile = File(modelDir, Pix2TextModelManager.ENCODER_FILENAME)
        val decoderFile = File(modelDir, Pix2TextModelManager.DECODER_FILENAME)
        val tokenizerFile = File(modelDir, Pix2TextModelManager.TOKENIZER_FILENAME)
        require(encoderFile.isFile) { "Missing encoder model: ${encoderFile.absolutePath}" }
        require(decoderFile.isFile) { "Missing decoder model: ${decoderFile.absolutePath}" }
        require(tokenizerFile.isFile) { "Missing tokenizer file: ${tokenizerFile.absolutePath}" }

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions().apply {
            setIntraOpNumThreads(intraOpNumThreads)
            setInterOpNumThreads(1)
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        }
        val sessions = try {
            val encoder = env.createSession(encoderFile.absolutePath, opts)
            val decoder = try {
                env.createSession(decoderFile.absolutePath, opts)
            } catch (e: Throwable) {
                encoder.close()
                throw e
            }
            val tokenizer = Pix2TextTokenizer.fromFile(tokenizerFile)
            LoadedSessions(env, encoder, decoder, tokenizer)
        } finally {
            opts.close()
        }
        loaded = sessions
        return sessions
    }

    override suspend fun recognize(strokes: List<WbStroke>): MathOcrResult =
        withContext(Dispatchers.Default) {
            inferMutex.withLock {
                val sessions = ensureLoaded()
                val startNanos = System.nanoTime()
                val pixelValues = preprocessImage(StrokeBitmapRenderer.renderToRgb(strokes))
                val tokenIds = OrtSession.RunOptions().use { runOptions ->
                    terminateOnCancel(runOptions) { runEncoderDecoder(sessions, pixelValues, runOptions) }
                }
                val latex = sessions.tokenizer.decode(tokenIds, postProcess = true)
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                MathOcrResult(latex = latex, elapsedMs = elapsedMs)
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

    /** Runs [block], and makes ONNX Runtime abort calls that use [runOptions] when the coroutine is cancelled. */
    private suspend fun <T> terminateOnCancel(
        runOptions: OrtSession.RunOptions,
        block: suspend () -> T,
    ): T = coroutineScope {
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                runOptions.setTerminate(true)
            }
        }
        try {
            block()
        } catch (e: OrtException) {
            ensureActive() // a terminated run is a cancellation, not an error
            throw e
        } finally {
            withContext(NonCancellable) { watcher.cancelAndJoin() }
        }
    }

    private suspend fun runEncoderDecoder(
        sessions: LoadedSessions,
        pixelValues: FloatArray,
        runOptions: OrtSession.RunOptions,
    ): IntArray {
        val env = sessions.env
        val pixelTensor = OnnxTensor.createTensor(
            env,
            FloatBuffer.wrap(pixelValues),
            longArrayOf(1L, 3L, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong()),
        )
        val useCacheFalse = OnnxTensor.createTensor(env, booleanArrayOf(false))
        val useCacheTrue = OnnxTensor.createTensor(env, booleanArrayOf(true))
        val emptyKv = OnnxTensor.createTensor(
            env,
            FloatBuffer.allocate(0),
            longArrayOf(1L, NUM_HEADS.toLong(), 0L, HEAD_DIM.toLong()),
        )

        var encoderResult: OrtSession.Result? = null
        var step0Result: OrtSession.Result? = null
        var prevResult: OrtSession.Result? = null

        try {
            encoderResult = sessions.encoder.run(mapOf("pixel_values" to pixelTensor), runOptions)
            val encoderHidden = encoderResult.get("last_hidden_state").get() as OnnxTensor

            val encoderKeyCache = arrayOfNulls<OnnxTensor>(NUM_DECODER_LAYERS)
            val encoderValCache = arrayOfNulls<OnnxTensor>(NUM_DECODER_LAYERS)
            val decoderKeyCache = arrayOfNulls<OnnxTensor>(NUM_DECODER_LAYERS)
            val decoderValCache = arrayOfNulls<OnnxTensor>(NUM_DECODER_LAYERS)

            val generated = IntArray(maxNewTokens)
            var count = 0
            var currentToken = sessions.tokenizer.bosTokenId
            val eosId = sessions.tokenizer.eosTokenId

            for (step in 0 until maxNewTokens) {
                currentCoroutineContext().ensureActive()
                val inputIdsTensor = OnnxTensor.createTensor(
                    env,
                    LongBuffer.wrap(longArrayOf(currentToken.toLong())),
                    longArrayOf(1L, 1L),
                )
                val nextResult = try {
                    val feeds = HashMap<String, OnnxTensor>(3 + NUM_DECODER_LAYERS * 4)
                    feeds["input_ids"] = inputIdsTensor
                    feeds["encoder_hidden_states"] = encoderHidden
                    feeds["use_cache_branch"] = if (step == 0) useCacheFalse else useCacheTrue
                    for (layer in 0 until NUM_DECODER_LAYERS) {
                        feeds[PAST_DEC_KEY[layer]] = if (step == 0) emptyKv else decoderKeyCache[layer]!!
                        feeds[PAST_DEC_VAL[layer]] = if (step == 0) emptyKv else decoderValCache[layer]!!
                        feeds[PAST_ENC_KEY[layer]] = if (step == 0) emptyKv else encoderKeyCache[layer]!!
                        feeds[PAST_ENC_VAL[layer]] = if (step == 0) emptyKv else encoderValCache[layer]!!
                    }
                    sessions.decoder.run(feeds, runOptions)
                } finally {
                    inputIdsTensor.close()
                }

                val logitsTensor = nextResult.get("logits").get() as OnnxTensor
                val nextToken = argmax(logitsTensor.floatBuffer)

                if (step == 0) {
                    step0Result = nextResult
                    for (layer in 0 until NUM_DECODER_LAYERS) {
                        encoderKeyCache[layer] = nextResult.get(PRESENT_ENC_KEY[layer]).get() as OnnxTensor
                        encoderValCache[layer] = nextResult.get(PRESENT_ENC_VAL[layer]).get() as OnnxTensor
                    }
                } else {
                    if (prevResult !== step0Result) {
                        prevResult?.close()
                    }
                }
                prevResult = nextResult

                if (nextToken == eosId) break

                generated[count++] = nextToken
                currentToken = nextToken
                for (layer in 0 until NUM_DECODER_LAYERS) {
                    decoderKeyCache[layer] = nextResult.get(PRESENT_DEC_KEY[layer]).get() as OnnxTensor
                    decoderValCache[layer] = nextResult.get(PRESENT_DEC_VAL[layer]).get() as OnnxTensor
                }
            }

            return generated.copyOf(count)
        } finally {
            if (prevResult !== step0Result) {
                prevResult?.close()
            }
            step0Result?.close()
            encoderResult?.close()
            emptyKv.close()
            useCacheTrue.close()
            useCacheFalse.close()
            pixelTensor.close()
        }
    }

    private fun argmax(buf: FloatBuffer): Int {
        val dup = buf.duplicate()
        dup.rewind()
        var bestIdx = 0
        var bestVal = Float.NEGATIVE_INFINITY
        var i = 0
        while (dup.hasRemaining()) {
            val v = dup.get()
            if (v > bestVal) {
                bestVal = v
                bestIdx = i
            }
            i++
        }
        return bestIdx
    }

    companion object {
        const val IMAGE_SIZE = 384
        const val DEFAULT_INTRA_OP_THREADS = 2
        const val DEFAULT_MAX_NEW_TOKENS = 256
        private const val NUM_DECODER_LAYERS = 6
        private const val NUM_HEADS = 8
        private const val HEAD_DIM = 32

        private val PAST_DEC_KEY = Array(NUM_DECODER_LAYERS) { "past_key_values.$it.decoder.key" }
        private val PAST_DEC_VAL = Array(NUM_DECODER_LAYERS) { "past_key_values.$it.decoder.value" }
        private val PAST_ENC_KEY = Array(NUM_DECODER_LAYERS) { "past_key_values.$it.encoder.key" }
        private val PAST_ENC_VAL = Array(NUM_DECODER_LAYERS) { "past_key_values.$it.encoder.value" }
        private val PRESENT_DEC_KEY = Array(NUM_DECODER_LAYERS) { "present.$it.decoder.key" }
        private val PRESENT_DEC_VAL = Array(NUM_DECODER_LAYERS) { "present.$it.decoder.value" }
        private val PRESENT_ENC_KEY = Array(NUM_DECODER_LAYERS) { "present.$it.encoder.key" }
        private val PRESENT_ENC_VAL = Array(NUM_DECODER_LAYERS) { "present.$it.encoder.value" }

        /**
         * Resizes RGB image to 384x384 with Pillow-compatible bicubic filtering (a = -0.5)
         * and normalizes to NCHW float32 with mean=0.5, std=0.5.
         */
        internal fun preprocessImage(image: RgbImage): FloatArray {
            val srcW = image.width
            val srcH = image.height
            val dstW = IMAGE_SIZE
            val dstH = IMAGE_SIZE

            // Pass 1: horizontal bicubic resize (srcW x srcH -> dstW x srcH)
            val horiz = FloatArray(srcH * dstW * 3)
            val scaleX = srcW.toFloat() / dstW
            val filterScaleX = max(1f, scaleX)
            val supportX = 2f * filterScaleX

            for (dx in 0 until dstW) {
                val center = (dx + 0.5f) * scaleX - 0.5f
                val left = max(0, ceil(center - supportX).toInt())
                val right = kotlin.math.min(srcW - 1, floor(center + supportX).toInt())
                val count = right - left + 1
                val weights = FloatArray(count)
                var wSum = 0f
                for (k in 0 until count) {
                    val w = cubicWeight((left + k - center) / filterScaleX)
                    weights[k] = w
                    wSum += w
                }
                val invSum = 1f / wSum
                for (k in 0 until count) weights[k] *= invSum

                for (sy in 0 until srcH) {
                    val srcRow = sy * srcW * 3
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    for (k in 0 until count) {
                        val sIdx = srcRow + (left + k) * 3
                        val w = weights[k]
                        r += (image.rgb[sIdx].toInt() and 0xFF) * w
                        g += (image.rgb[sIdx + 1].toInt() and 0xFF) * w
                        b += (image.rgb[sIdx + 2].toInt() and 0xFF) * w
                    }
                    val dIdx = (sy * dstW + dx) * 3
                    horiz[dIdx] = r
                    horiz[dIdx + 1] = g
                    horiz[dIdx + 2] = b
                }
            }

            // Pass 2: vertical bicubic resize (dstW x srcH -> dstW x dstH) + NCHW normalization
            val planeSize = dstW * dstH
            val out = FloatArray(3 * planeSize)
            val scaleY = srcH.toFloat() / dstH
            val filterScaleY = max(1f, scaleY)
            val supportY = 2f * filterScaleY

            for (dy in 0 until dstH) {
                val center = (dy + 0.5f) * scaleY - 0.5f
                val top = max(0, ceil(center - supportY).toInt())
                val bottom = kotlin.math.min(srcH - 1, floor(center + supportY).toInt())
                val count = bottom - top + 1
                val weights = FloatArray(count)
                var wSum = 0f
                for (k in 0 until count) {
                    val w = cubicWeight((top + k - center) / filterScaleY)
                    weights[k] = w
                    wSum += w
                }
                val invSum = 1f / wSum
                for (k in 0 until count) weights[k] *= invSum

                val outRow = dy * dstW
                for (dx in 0 until dstW) {
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    for (k in 0 until count) {
                        val hIdx = ((top + k) * dstW + dx) * 3
                        val w = weights[k]
                        r += horiz[hIdx] * w
                        g += horiz[hIdx + 1] * w
                        b += horiz[hIdx + 2] * w
                    }
                    val px = outRow + dx
                    out[px] = (r.coerceIn(0f, 255f) / 127.5f) - 1f
                    out[planeSize + px] = (g.coerceIn(0f, 255f) / 127.5f) - 1f
                    out[2 * planeSize + px] = (b.coerceIn(0f, 255f) / 127.5f) - 1f
                }
            }
            return out
        }

        private fun cubicWeight(x: Float): Float {
            val ax = abs(x)
            return when {
                ax < 1f -> ((1.5f * ax - 2.5f) * ax) * ax + 1f
                ax < 2f -> ((-0.5f * ax + 2.5f) * ax - 4f) * ax + 2f
                else -> 0f
            }
        }
    }
}
