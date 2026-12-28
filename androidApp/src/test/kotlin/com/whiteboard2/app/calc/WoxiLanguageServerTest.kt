package com.whiteboard2.app.calc

import com.whiteboard2.calc.rankSuggestions
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class WoxiLanguageServerTest {
    private fun woxi(): File {
        val file = System.getenv("PATH").orEmpty().split(File.pathSeparator).map { File(it, "woxi") }.firstOrNull { it.canExecute() }
        assumeTrue("woxi is not installed", file != null)
        return file!!
    }

    @Test
    fun suggestsFunctionsAndKnowsTheirParameters() = runBlocking {
        WoxiLanguageServer(woxi()).use { server ->
            assertEquals("Integrate", rankSuggestions("int", server.complete("int"), emptyList()).first())
            assertEquals(emptyList<String>(), server.complete("zzz"))
            val integrate = server.help("Integrate")!!
            assertEquals(listOf("f, x", "f, {x, xmin, xmax}"), integrate.forms.take(2).map { it.label })
            assertTrue(integrate.options.any { it.name == "PrincipalValue" && it.default == "False" })
            assertEquals("DSolve[□, □, □]", server.help("DSolve")!!.forms.first().template("DSolve"))
            assertEquals("Pi", server.help("Pi")!!.forms.first().template("Pi"))
            assertNull(server.help("Foo"))
        }
    }

    @Test
    fun startsAgainAfterItWasKilledAndSurvivesAMissingBinary() = runBlocking {
        val woxi = woxi()
        WoxiLanguageServer(woxi).use { server ->
            assertTrue(server.complete("Sol").contains("Solve"))
            ProcessHandle.current().children().filter { it.info().command().orElse("").endsWith("woxi") }
                .forEach { it.destroyForcibly() }
            assertTrue(server.complete("Sol").contains("Solve"))
        }
        WoxiLanguageServer(File("/nonexistent/woxi")).use { server ->
            assertEquals(emptyList<String>(), server.complete("Sol"))
            assertNull(server.help("Solve"))
        }
    }
}
