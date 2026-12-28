package com.whiteboard2.app.calc

import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.File
import java.nio.file.Files
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class Pix2TextBackendTest {
    private val cacheDir = File("/tmp/pix2text-test-cache")

    /** Skips the test if the model (76 MB) is not cached. Never downloads it. */
    private fun cachedModels(): OcrModelManager {
        val manager = OcrModelManager(cacheDir, Pix2TextOcrBackend.MODEL)
        assumeTrue("Pix2Text model is not cached in $cacheDir", manager.isReady())
        return manager
    }

    @Test
    fun tokenizerDecodesByteLevelBpeAndPostProcessesLatex() = runBlocking {
        val manager = cachedModels()
        val tokenizer = Pix2TextTokenizer.fromFile(File(cacheDir, Pix2TextOcrBackend.TOKENIZER_FILENAME))
        assertEquals(0, tokenizer.padTokenId)
        assertEquals(1, tokenizer.bosTokenId)
        assertEquals(2, tokenizer.eosTokenId)

        val processed = Pix2TextTokenizer.postProcessLatex(
            """S _ { 2 } - S _ { 1 } = \int _ { t _ { 1 } } ^ { t _ { 2 } } v d t \quad""",
        )
        assertEquals("""S_{2}-S_{1}=\int_{t_{1}}^{t_{2}} v d t""", processed)

        val cleanedEmpty = Pix2TextTokenizer.postProcessLatex("""x ^ { } + y \hat { }""")
        assertEquals("""x+y""", cleanedEmpty)
    }

    @Test
    fun strokeRendererProducesAntiAliasedImageAndSkipsEraser() {
        val penPts = listOf(
            WbPoint(10f, 10f),
            WbPoint(90f, 10f),
            WbPoint(90f, 60f),
        )
        val strokes = listOf(
            WbStroke(id = "s1", color = "#eceef2", size = 6f, tool = WbTool.PEN, points = penPts),
            WbStroke(
                id = "e1",
                color = "#000000",
                size = 12f,
                tool = WbTool.ERASER,
                points = listOf(WbPoint(0f, 0f), WbPoint(500f, 500f)),
            ),
        )
        val decoded = StrokeBitmapRenderer.renderToRgb(strokes)
        assertEquals(384, minOf(decoded.width, decoded.height))
        assertTrue(decoded.width in 384..1536)
        // Top-left corner in padding must be pure white (255), and stroke pixels must be dark (< 50).
        assertEquals(255, decoded.rgb[0].toInt() and 0xFF)
        var darkCount = 0
        for (i in decoded.rgb.indices step 3) {
            if ((decoded.rgb[i].toInt() and 0xFF) < 50) darkCount++
        }
        assertTrue("Expected crisp dark stroke pixels, found $darkCount", darkCount > 100)
    }

    @Test
    fun modelManagerTracksEmptyDirState() {
        val emptyDir = Files.createTempDirectory("pix2text-empty").toFile()
        try {
            val manager = OcrModelManager(emptyDir, Pix2TextOcrBackend.MODEL)
            assertFalse(manager.isReady())
            assertEquals(OcrModelState.NotDownloaded, manager.state.value)
        } finally {
            emptyDir.deleteRecursively()
        }
    }

    @Test
    fun endToEndOnnxKvCachedRecognitionOnRenderedFormulas() = runBlocking {
        val manager = cachedModels()
        Pix2TextOcrBackend(manager, intraOpNumThreads = 2).use { backend ->
            // 1. Rendered handwritten strokes: "2 + 3"
            val resAdd = backend.recognize(buildTwoPlusThreeStrokes())
            println("Pix2Text rendered '2+3' -> '${resAdd.latex}' in ${resAdd.elapsedMs}ms")
            assertEquals("2+3", resAdd.latex.replace(" ", ""))

            // 2. Rendered handwritten strokes: "\frac{3}{2}"
            val resFrac = backend.recognize(buildFracThreeHalvesStrokes())
            println("Pix2Text rendered '\\frac{3}{2}' -> '${resFrac.latex}' in ${resFrac.elapsedMs}ms")
            assertEquals("""\frac{3}{2}""", resFrac.latex.replace(" ", ""))

            // 3. Rendered handwritten strokes: "a = 5"
            val resAssign = backend.recognize(buildFiveMinusThreeStrokes())
            println("Pix2Text rendered '5-3' -> '${resAssign.latex}' in ${resAssign.elapsedMs}ms")
            assertEquals("5-3", resAssign.latex.replace(" ", ""))
        }
    }

    @Test
    fun cancelledRecognitionStopsAndFreesTheModel() = runBlocking {
        Pix2TextOcrBackend(cachedModels()).use { backend ->
            val strokes = buildTwoPlusThreeStrokes()
            val fullMs = (1..3).minOf { backend.recognize(strokes).elapsedMs }
            // Cancel at different points: in the encoder and in the decoder loop.
            for (fraction in listOf(0.1, 0.25, 0.4)) {
                val job = launch(Dispatchers.Default) { backend.recognize(strokes) }
                delay((fullMs * fraction).toLong())
                job.cancel()
                val stopMs = measureTimeMillis { job.join() }
                println("Pix2Text cancel at $fraction of ${fullMs}ms took ${stopMs}ms")
                assertTrue("Cancelling took ${stopMs}ms", job.isCancelled && stopMs < fullMs / 3)
            }
            assertEquals("2+3", backend.recognize(strokes).latex.replace(" ", ""))
        }
    }

    @Test
    fun closingDuringInferenceWaitsForItAndRejectsNewWork() = runBlocking {
        val backend = Pix2TextOcrBackend(cachedModels())
        val strokes = buildTwoPlusThreeStrokes()
        val fullMs = backend.recognize(strokes).elapsedMs
        val running = async(Dispatchers.Default) { backend.recognize(strokes) }
        delay(fullMs / 3)
        backend.close()
        assertEquals("2+3", running.await().latex.replace(" ", ""))
        assertTrue(runCatching { backend.recognize(strokes) }.exceptionOrNull() is IllegalStateException)
        backend.close()
    }

    @Test
    fun singleCharactersAndLongFormulasAreRecognized() = runBlocking {
        val styling = Regex("""\\(mathrm|mathbf|bf|[!,:; ])|[ {}]""")
        Pix2TextOcrBackend(cachedModels()).use { backend ->
            for (text in listOf("7", "15", "-1", "3x+25-14=7", "3x+25-14x+72-31+5x=2x+7")) {
                val latex = backend.recognize(writeLine(text)).latex
                println("Pix2Text rendered '$text' -> '$latex'")
                assertEquals(text, latex.replace(styling, ""))
            }
        }
    }
}
