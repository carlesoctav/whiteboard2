package com.whiteboard2.desktop

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

class SingleInstanceTest {
    @TempDir
    lateinit var root: Path

    /** The lock is between programs, so the first one here has to be another program. */
    private fun startOther(): Process = ProcessBuilder(
        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
        "-cp", System.getProperty("java.class.path"), "com.whiteboard2.desktop.SingleInstanceTestKt", root.toString(),
    ).redirectErrorStream(true).start()

    @Test
    fun `a second start calls the first and doesn't open`() {
        val called = CountDownLatch(1)
        assertNotNull(SingleInstance.start(root)).use { first ->
            first.onStartedAgain { called.countDown() }
            val other = startOther()
            assertTrue(other.waitFor(30, TimeUnit.SECONDS))
            assertTrue("already runs" in other.inputStream.bufferedReader().readText())
            assertTrue(called.await(5, TimeUnit.SECONDS))
        }
    }

    @Test
    fun `it opens again after the first was killed`() {
        val other = startOther()
        assertTrue("opened" in other.inputStream.bufferedReader().readLine())
        other.destroyForcibly().waitFor()
        assertTrue(Files.exists(root.resolve("desktop.sock")))
        assertNotNull(SingleInstance.start(root)).close()
    }
}

fun main(args: Array<String>) {
    if (SingleInstance.start(Path.of(args.single())) == null) {
        println("already runs")
    } else {
        println("opened")
        Thread.sleep(60_000)
    }
}
