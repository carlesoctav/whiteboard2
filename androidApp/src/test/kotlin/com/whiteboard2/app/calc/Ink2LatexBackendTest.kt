package com.whiteboard2.app.calc

import java.io.File
import kotlin.system.measureTimeMillis
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class Ink2LatexBackendTest {
    private val cacheDir = File("/tmp/ink2latex-test-cache")

    /** Skips the test if the model (40 MB) is not cached. Never downloads it. */
    private fun backend(): Ink2LatexOcrBackend {
        val manager = OcrModelManager(cacheDir, Ink2LatexOcrBackend.MODEL)
        assumeTrue("The ink2latex model is not cached in $cacheDir", manager.isReady())
        return Ink2LatexOcrBackend(manager)
    }

    private fun path(vararg points: Pair<Float, Float>) =
        PenPath(FloatArray(points.size) { points[it].first }, FloatArray(points.size) { points[it].second })

    /** The expected numbers come from the original demo/features.js. */
    @Test
    fun featuresMatchTheOriginalImplementation() {
        val features = Ink2LatexFeatures.extract(
            listOf(
                path(10f to 20f, 14f to 28f, 14f to 28f, 25f to 31f),
                path(40f to 22f),
                path(30f to 60f, 34f to 18.5f),
            ),
        )
        val rows = features.toList().chunked(Ink2LatexFeatures.COLUMNS) { it.toFloatArray() }
        assertEquals(42, rows.size)
        val expected = mapOf(
            0 to floatArrayOf(0f, 0.04636785f, 0.02236068f, 0.04472136f, 1f, 0f, 0.2026023f, 0.2186787f),
            12 to floatArrayOf(0.4357637f, 0.3787856f, 0.02791481f, 0.00761313f, 0f, 0f, -0.2331614f, -0.113739f),
            13 to floatArrayOf(0.4636785f, 0.3863988f, 0f, 0f, 0f, 1f, -0.2610762f, -0.1213522f),
            14 to floatArrayOf(0.927357f, 0.1081917f, 0f, 0f, 1f, 1f, 0f, 0f),
            15 to floatArrayOf(0.618238f, 1.282844f, 0.004797046f, -0.04976935f, 1f, 0f, 0.06232176f, -0.6465883f),
            41 to floatArrayOf(0.7418856f, 0f, 0f, 0f, 0f, 1f, -0.06132584f, 0.6362556f),
        )
        for ((i, row) in expected) assertArrayEquals("row $i", row, rows[i], 1e-5f)
    }

    @Test
    fun longInkIsThinnedOutAndNoInkGivesNoFeatures() {
        val zigzag = path(*Array(400) { (it * 5f) to (if (it % 2 == 0) 0f else 50f) })
        assertEquals(Ink2LatexFeatures.MAX_POINTS * Ink2LatexFeatures.COLUMNS, Ink2LatexFeatures.extract(listOf(zigzag)).size)
        assertEquals(0, Ink2LatexFeatures.extract(emptyList()).size)
    }

    @Test
    fun tokensBecomeLatex() {
        fun latex(tokens: String) = Ink2LatexVocabulary.toLatex(tokens.split(" "))
        assertEquals("""\lim_{x\rightarrow0}\sin x""", latex("""l i m _ { x \rightarrow 0 } s i n x"""))
        assertEquals("""\sinh x+asin""", latex("s i n h x + a s i n"))
        assertEquals("""\alpha x\begin{matrix}1&2\\3""", latex("""\alpha x \begin { m a t r i x } 1 & 2 \\ 3"""))
    }

    @Test
    fun readsWrittenFormulas() = runBlocking {
        backend().use { backend ->
            val formulas = listOf("7", "15", "-1", "3x+25-14=7").associateWith(::writeLine) + mapOf(
                "2+3" to buildTwoPlusThreeStrokes(),
                """\frac{3}{2}""" to buildFracThreeHalvesStrokes(),
                "5-3" to buildFiveMinusThreeStrokes(),
            )
            val results = formulas.mapValues { (_, strokes) -> backend.recognize(strokes) }
            for ((formula, result) in results) println("ink2latex read '$formula' as '${result.latex}' in ${result.elapsedMs}ms")
            assertEquals(formulas.keys.toList(), results.values.map { it.latex })
        }
    }

    @Test
    fun cancellingStopsSoonAndClosingWaitsForTheRunningWork() = runBlocking {
        val backend = backend()
        val strokes = writeLine("3x+25-14x+72-31+5x=2x+7")
        backend.recognize(strokes)
        val expected = backend.recognize(strokes)

        val cancelled = launch(Dispatchers.Default) { backend.recognize(strokes) }
        delay(expected.elapsedMs / 4)
        cancelled.cancel()
        val stopMs = measureTimeMillis { cancelled.join() }
        assertTrue("Cancelling took $stopMs of ${expected.elapsedMs}ms", stopMs < expected.elapsedMs / 2)

        val running = async(Dispatchers.Default) { backend.recognize(strokes) }
        delay(expected.elapsedMs / 4)
        backend.close()
        assertEquals(expected.latex, running.await().latex)
        assertTrue(runCatching { backend.recognize(strokes) }.exceptionOrNull() is IllegalStateException)
    }
}
