package com.whiteboard2.app.agent

import android.content.Context
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Installs and starts agy, Google's Antigravity CLI for arm64 Linux.
 *
 * Android has no glibc and lets an app start programs only from its native library folder. So the app
 * starts glibc's loader from there, and the loader loads agy as a normal file. scripts/build-agent-libs.sh
 * makes the loader and the libraries.
 *
 * Everything is in the folder that Android does not back up, because it holds the user's Google login.
 */
internal class AgyRuntime(private val context: Context) {
    private val root = File(context.noBackupFilesDir, "agent")
    private val libs = File(root, "lib")
    private val home = File(root, "home")
    private val program = File(root, "agy-$VERSION")
    private val loader = File(context.applicationInfo.nativeLibraryDir, "libldlinux.so")

    /** An empty folder: agy sees nothing of the app's data in it. */
    val workFolder = File(root, "work")

    val isSupported: Boolean get() = loader.isFile

    val isInstalled: Boolean get() = program.length() == PROGRAM_BYTES

    suspend fun install(onProgress: (Float) -> Unit) = withContext(Dispatchers.IO) {
        if (isInstalled) return@withContext
        root.mkdirs()
        root.listFiles { file -> file.name.startsWith("agy-") }?.forEach { it.delete() } // other versions
        if (root.usableSpace < PROGRAM_BYTES * 2) throw IOException("Not enough free storage")
        val partial = File(root, "agy-partial")
        val client = OkHttpClient.Builder().readTimeout(60, TimeUnit.SECONDS).build()
        try {
            client.newCall(Request.Builder().url(URL).build()).execute().use { response ->
                if (!response.isSuccessful) throw IOException("The download failed (HTTP ${response.code})")
                val digest = MessageDigest.getInstance("SHA-256")
                val archive = DigestInputStream(response.body!!.byteStream(), digest)
                val job = coroutineContext
                unpackProgram(GZIPInputStream(archive, 1 shl 16), partial) { written ->
                    job.ensureActive()
                    onProgress(written.toFloat() / PROGRAM_BYTES)
                }
                val rest = ByteArray(1 shl 16)
                while (archive.read(rest) >= 0) Unit // the hash covers the whole file
                val sha256 = digest.digest().joinToString("") { "%02x".format(it) }
                if (sha256 != ARCHIVE_SHA256) throw IOException("The download is damaged or not the expected version")
            }
            if (!partial.renameTo(program)) throw IOException("Could not store the program")
        } finally {
            partial.delete()
        }
    }

    private fun prepare() {
        for (folder in listOf(libs, home, workFolder)) folder.mkdirs()
        for (name in context.assets.list(LIBS_ASSET).orEmpty()) {
            context.assets.open("$LIBS_ASSET/$name").use { input ->
                File(libs, name).outputStream().use { input.copyTo(it) }
            }
        }
        // agy's own tools are already left out in the agent file. This is for the case that it ignores the file.
        val settings = buildJsonObject {
            putJsonObject("permissions") {
                putJsonArray("deny") {
                    for (action in listOf("command", "read_file", "write_file", "read_url", "execute_url")) add("$action(*)")
                }
            }
        }
        File(home, ".gemini/antigravity-cli").apply { mkdirs() }.resolve("settings.json").writeText(settings.toString())
    }

    /** Starts the agent. [instructions] is the only thing it knows about the app. */
    fun startAgent(instructions: String, proxyUrl: String): Process {
        prepare()
        File(workFolder, ".agents/agents").apply { mkdirs() }.resolve("$AGENT.md").writeText(
            """
            |---
            |name: $AGENT
            |description: Helps with math in the Whiteboard2 calculator.
            |mainAgent: true
            |subagent: false
            |excludeDefaultComponents: true
            |tools: []
            |---
            |$instructions
            """.trimMargin(),
        )
        return start(proxyUrl, "acp", "--agent", AGENT)
    }

    /** Prints a sign-in link, reads the code from stdin and ends with 0 if it was right. */
    fun startLogin(proxyUrl: String): Process {
        prepare()
        return start(proxyUrl, "acp", "--login")
    }

    private fun start(proxyUrl: String, vararg args: String): Process {
        val command = listOf(
            loader.path, "--preload", File(libs, "libshim.so").path, "--library-path", libs.path, program.path,
        ) + args
        return ProcessBuilder(command).directory(workFolder).redirectErrorStream(true).apply {
            environment().clear()
            environment() += mapOf(
                "HOME" to home.path,
                "TMPDIR" to context.cacheDir.path,
                "PATH" to "/system/bin",
                "SSL_CERT_DIR" to "/system/etc/security/cacerts",
                "HTTPS_PROXY" to proxyUrl,
            )
        }.start()
    }

    private companion object {
        const val AGENT = "whiteboard"
        const val LIBS_ASSET = "agent-libs"
        const val VERSION = "1.6.2"
        const val URL = "https://storage.googleapis.com/antigravity-public/antigravity-cli/" +
            "1.6.2-5702762789470208/linux-arm/cli_linux_arm64.tar.gz"
        const val ARCHIVE_SHA256 = "857296f25ea145a2f435690a67bb9b5ffabcf1d6d9841be3d03a3a0cd0b25a69"
        const val PROGRAM_BYTES = 352_539_624L
    }
}

/** Writes the first file of a tar archive to [target]. */
internal fun unpackProgram(tar: InputStream, target: File, onWritten: (Long) -> Unit) {
    val header = ByteArray(512)
    var filled = 0
    while (filled < header.size) {
        val read = tar.read(header, filled, header.size - filled)
        if (read < 0) throw IOException("The archive is incomplete")
        filled += read
    }
    val size = String(header, 124, 12, Charsets.US_ASCII).trim('\u0000', ' ').toLongOrNull(8)
        ?: throw IOException("The archive is damaged")
    target.outputStream().use { output ->
        val buffer = ByteArray(1 shl 16)
        var written = 0L
        while (written < size) {
            val read = tar.read(buffer, 0, minOf(buffer.size.toLong(), size - written).toInt())
            if (read < 0) throw IOException("The archive is incomplete")
            output.write(buffer, 0, read)
            written += read
            onWritten(written)
        }
    }
}
