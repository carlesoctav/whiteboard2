package com.whiteboard2.app.calc

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OcrModelManagerTest {
    private val dir = Files.createTempDirectory("ocr-models").toFile()
    private val requested = mutableListOf<String>()
    private var served = mapOf("a" to "model a", "b" to "model b")

    private val specs = served.map { (name, content) ->
        val hash = MessageDigest.getInstance("SHA-256").digest(content.toByteArray())
        ModelFileSpec(name, content.length.toLong(), hash.joinToString("") { "%02x".format(it) })
    }

    private fun manager(): OcrModelManager {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val name = chain.request().url.pathSegments.last()
            requested += name
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(served.getValue(name).toResponseBody()).build()
        }.build()
        return OcrModelManager(dir, OcrModel("test", "https://example.invalid/models", specs), client)
    }

    @After
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun keepsValidFilesAndReplacesTruncatedOnes() = runBlocking {
        File(dir, "a").writeText("model a")
        File(dir, "b").writeText("mod")
        val manager = manager()
        assertFalse(manager.isReady())
        assertTrue(manager.download())
        assertEquals(listOf("b"), requested)
        assertEquals("model b", File(dir, "b").readText())
        assertEquals(OcrModelState.Ready, manager().state.value)
    }

    @Test
    fun rejectsADownloadWithTheWrongContent() = runBlocking {
        served = served + ("b" to "other b")
        val manager = manager()
        assertFalse(manager.download())
        assertTrue(manager.state.value is OcrModelState.Error)
        assertEquals(listOf("a"), dir.list()!!.toList())
    }
}
