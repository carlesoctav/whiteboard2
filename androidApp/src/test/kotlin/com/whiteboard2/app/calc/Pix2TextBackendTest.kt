package com.whiteboard2.app.calc

import com.whiteboard2.model.WbPoint
import com.whiteboard2.model.WbStroke
import com.whiteboard2.model.WbTool
import java.io.File
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Pix2TextBackendTest {
    private val cacheDir = File("/tmp/pix2text-test-cache")

    private suspend fun ensureModelsCached(): Pix2TextModelManager {
        val manager = Pix2TextModelManager(cacheDir)
        if (!manager.isReady()) {
            val ok = manager.download()
            assertTrue("Model download failed: ${manager.state.value}", ok)
        }
        assertEquals(Pix2TextModelState.Ready, manager.state.value)
        return manager
    }

    @Test
    fun tokenizerDecodesByteLevelBpeAndPostProcessesLatex() = runBlocking {
        val manager = ensureModelsCached()
        val tokenizer = Pix2TextTokenizer.fromFile(manager.tokenizerFile)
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
            val manager = Pix2TextModelManager(emptyDir)
            assertFalse(manager.isReady())
            assertEquals(Pix2TextModelState.NotDownloaded, manager.state.value)
        } finally {
            emptyDir.deleteRecursively()
        }
    }

    @Test
    fun endToEndOnnxKvCachedRecognitionOnRenderedFormulas() = runBlocking {
        val manager = ensureModelsCached()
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
        Pix2TextOcrBackend(ensureModelsCached()).use { backend ->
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
        val backend = Pix2TextOcrBackend(ensureModelsCached())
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
        Pix2TextOcrBackend(ensureModelsCached()).use { backend ->
            for (text in listOf("7", "15", "-1", "3x+25-14=7", "3x+25-14x+72-31+5x=2x+7")) {
                val latex = backend.recognize(writeLine(text)).latex
                println("Pix2Text rendered '$text' -> '$latex'")
                assertEquals(text, latex.replace(styling, ""))
            }
        }
    }

    private fun stroke(id: String, vararg coords: Pair<Float, Float>): WbStroke = WbStroke(
        id = id,
        color = "#1a1a2e",
        size = 6f,
        tool = WbTool.PEN,
        points = coords.map { (x, y) -> WbPoint(x, y) },
    )

    private fun digitTwo(id: String, x0: Float, y0: Float, w: Float, h: Float): WbStroke {
        val pts = mutableListOf<Pair<Float, Float>>()
        for (i in 0..12) {
            val angle = Math.PI * 1.05 + Math.PI * 1.1 * (i / 12.0)
            val x = x0 + w * 0.5f + (w * 0.45f) * cos(angle).toFloat()
            val y = y0 + h * 0.28f + (h * 0.26f) * sin(angle).toFloat()
            pts.add(x to y)
        }
        pts.add((x0 + w * 0.65f) to (y0 + h * 0.60f))
        pts.add((x0 + w * 0.05f) to (y0 + h))
        pts.add((x0 + w) to (y0 + h))
        return stroke(id, *pts.toTypedArray())
    }

    private fun digitThree(id: String, x0: Float, y0: Float, w: Float, h: Float): WbStroke {
        val pts = mutableListOf<Pair<Float, Float>>()
        for (i in 0..10) {
            val angle = -Math.PI * 0.75 + Math.PI * 1.25 * (i / 10.0)
            val x = x0 + w * 0.45f + (w * 0.45f) * cos(angle).toFloat()
            val y = y0 + h * 0.26f + (h * 0.24f) * sin(angle).toFloat()
            pts.add(x to y)
        }
        for (i in 0..10) {
            val angle = -Math.PI * 0.5 + Math.PI * 1.25 * (i / 10.0)
            val x = x0 + w * 0.45f + (w * 0.48f) * cos(angle).toFloat()
            val y = y0 + h * 0.74f + (h * 0.26f) * sin(angle).toFloat()
            pts.add(x to y)
        }
        return stroke(id, *pts.toTypedArray())
    }

    private fun digitFive(id: String, x0: Float, y0: Float, w: Float, h: Float): List<WbStroke> {
        val body = mutableListOf<Pair<Float, Float>>(
            (x0 + w * 0.15f) to y0,
            (x0 + w * 0.10f) to (y0 + h * 0.45f),
        )
        for (i in 0..12) {
            val angle = -Math.PI * 0.6 + Math.PI * 1.35 * (i / 12.0)
            val x = x0 + w * 0.45f + (w * 0.48f) * cos(angle).toFloat()
            val y = y0 + h * 0.70f + (h * 0.30f) * sin(angle).toFloat()
            body.add(x to y)
        }
        return listOf(
            stroke("${id}_top", (x0 + w * 0.15f) to y0, (x0 + w * 0.90f) to y0),
            stroke("${id}_body", *body.toTypedArray()),
        )
    }

    private fun buildTwoPlusThreeStrokes(): List<WbStroke> = listOf(
        digitTwo("two", 20f, 30f, 55f, 90f),
        stroke("plus_v", 130f to 50f, 130f to 105f),
        stroke("plus_h", 102f to 77f, 158f to 77f),
        digitThree("three", 190f, 30f, 55f, 90f),
    )

    private fun buildFracThreeHalvesStrokes(): List<WbStroke> = listOf(
        digitThree("num", 70f, 15f, 55f, 75f),
        stroke("bar", 35f to 112f, 160f to 112f),
        digitTwo("den", 70f, 132f, 55f, 75f),
    )

    private fun buildFiveMinusThreeStrokes(): List<WbStroke> =
        digitFive("five", 20f, 30f, 55f, 90f) + listOf(
            stroke("minus", 105f to 77f, 160f to 77f),
            digitThree("three", 190f, 30f, 55f, 90f),
        )

    /** Writes [text] on one line, with the size of the thinnest pen. */
    private fun writeLine(text: String): List<WbStroke> {
        val h = 90f
        val w = h * 0.6f
        val y = 30f
        var x = 20f
        val out = mutableListOf<WbStroke>()
        text.forEachIndexed { i, c ->
            fun add(vararg points: Pair<Float, Float>) {
                out += stroke("g$i-${out.size}", *points.map { (px, py) -> (x + px * w) to (y + py * h) }.toTypedArray())
            }
            when (c) {
                '1' -> add(0.3f to 0.15f, 0.5f to 0f, 0.5f to 1f)
                '2' -> out += digitTwo("g$i", x, y, w, h)
                '3' -> out += digitThree("g$i", x, y, w, h)
                '4' -> {
                    add(0.6f to 0f, 0f to 0.65f, 1f to 0.65f)
                    add(0.7f to 0.3f, 0.7f to 1f)
                }
                '5' -> out += digitFive("g$i", x, y, w, h)
                '7' -> add(0f to 0f, 1f to 0f, 0.35f to 1f)
                '+' -> {
                    add(0.5f to 0.25f, 0.5f to 0.8f)
                    add(0f to 0.52f, 1f to 0.52f)
                }
                '-' -> add(0f to 0.52f, 1f to 0.52f)
                '=' -> {
                    add(0f to 0.4f, 1f to 0.4f)
                    add(0f to 0.65f, 1f to 0.65f)
                }
                'x' -> {
                    add(0f to 0.4f, 0.9f to 1f)
                    add(0.9f to 0.4f, 0f to 1f)
                }
                else -> error("No shape for $c")
            }
            x += w + h * 0.22f
        }
        return out.map { it.copy(size = 3f) }
    }
}
