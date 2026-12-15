package com.whiteboard2.desktop.sync

import java.io.File
import kotlin.concurrent.thread

object QalcLauncher {
    val ROOT_DIR = File("/home/carlesoctav/personal/wb2")
    private val UNSAFE_CHARS = Regex("[^a-zA-Z0-9._-]+")
    private val lock = Any()

    fun sanitize(raw: String): String =
        raw.replace(UNSAFE_CHARS, "_").trim('_').ifBlank { "default" }

    fun open(deviceName: String, notebookName: String, sectionName: String, pageIndex: Int) {
        thread(isDaemon = true, name = "qalc-launcher") {
            synchronized(lock) {
                val session = sanitize(deviceName)
                val notebook = sanitize(notebookName)
                val section = sanitize(sectionName)
                val pageNumber = pageIndex + 1

                val parentDir = File(File(File(ROOT_DIR, session), notebook), section)
                parentDir.mkdirs()
                val targetFile = File(parentDir, "$pageNumber.qalc")
                val winName = "${notebook}_${section}_p$pageNumber"

                val hasSession = runProcess("tmux", "has-session", "-t", session).exitCode == 0
                if (!hasSession) {
                    runProcess(
                        "tmux", "new-session", "-d",
                        "-s", session,
                        "-n", winName,
                        "-c", parentDir.absolutePath,
                        "nvim", targetFile.absolutePath,
                    )
                } else {
                    val windows = runProcess("tmux", "list-windows", "-t", session, "-F", "#{window_name}")
                        .stdout.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
                    if (winName in windows) {
                        runProcess("tmux", "select-window", "-t", "$session:$winName")
                    } else {
                        runProcess(
                            "tmux", "new-window",
                            "-t", session,
                            "-n", winName,
                            "-c", parentDir.absolutePath,
                            "nvim", targetFile.absolutePath,
                        )
                    }
                }

                val clients = runProcess("tmux", "list-clients", "-t", session).stdout
                if (clients.isBlank()) {
                    ProcessBuilder("ghostty", "-e", "tmux", "attach-session", "-t", session).start()
                }
            }
        }
    }

    private data class ProcessResult(val exitCode: Int, val stdout: String)

    private fun runProcess(vararg cmd: String): ProcessResult {
        val process = ProcessBuilder(*cmd)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        val stdout = process.inputStream.bufferedReader().readText()
        return ProcessResult(process.waitFor(), stdout)
    }
}
