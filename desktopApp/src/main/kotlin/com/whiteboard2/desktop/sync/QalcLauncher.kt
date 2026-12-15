package com.whiteboard2.desktop.sync

import java.io.File
import java.nio.file.Files
import kotlin.concurrent.thread

object QalcLauncher {
    private const val QDBUS = "/usr/bin/qdbus-qt6"
    private const val KWIN_SCRIPT_NAME = "wb2_focus"
    private val UNSAFE_CHARS = Regex("[^a-zA-Z0-9._-]+")
    private val lock = Any()

    fun sanitize(raw: String): String =
        raw.replace(UNSAFE_CHARS, "_").trim('_').ifBlank { "default" }

    internal fun legacySessionName(dir: File): String =
        dir.absolutePath.trimEnd('/').split('/').takeLast(2).joinToString("_").replace('.', '_')

    fun sessionNameFor(dir: File): String {
        var ancestor: File? = dir.absoluteFile.normalize()
        while (ancestor != null && ancestor.parentFile != null) {
            val parent = ancestor.parentFile
            if (parent.name.endsWith("__worktrees")) {
                val project = parent.name.removeSuffix("__worktrees")
                val projectRoot = File(parent.parentFile, project)
                if (projectRoot.isDirectory) {
                    return "${legacySessionName(projectRoot)}_${ancestor.name}"
                }
                break
            }
            ancestor = parent
        }
        return legacySessionName(dir.absoluteFile.normalize())
    }

    fun expandHome(path: String): String {
        val trimmed = path.trim()
        val home = System.getProperty("user.home")
        return when {
            trimmed == "~" -> home
            trimmed.startsWith("~/") -> home + trimmed.substring(1)
            else -> trimmed
        }
    }

    fun open(
        deviceName: String,
        notebookName: String,
        sectionName: String,
        pageIndex: Int,
        notebookPath: String = "",
    ): String? {
        if (notebookPath.isBlank()) {
            return "No folder set for notebook '$notebookName' — set it in Desktop sidebar"
        }
        val rootDir = File(expandHome(notebookPath))
        if (!rootDir.isDirectory) {
            return "Folder not found on Desktop: ${rootDir.path}"
        }

        thread(isDaemon = true, name = "qalc-launcher") {
            synchronized(lock) {
                val session = sessionNameFor(rootDir)
                val target = "=$session"
                val section = sanitize(sectionName)
                val pageNumber = pageIndex + 1

                val parentDir = File(File(rootDir, "wb2"), "qalc")
                parentDir.mkdirs()
                val targetFile = File(parentDir, "$pageNumber.qalc")
                val winName = "qalc_${section}_p$pageNumber"

                val hasSession = runProcess("tmux", "has-session", "-t", target).exitCode == 0
                if (!hasSession) {
                    runProcess(
                        "tmux", "new-session", "-d",
                        "-s", session,
                        "-n", winName,
                        "-c", rootDir.absolutePath,
                        "nvim", targetFile.absolutePath,
                    )
                } else {
                    val windows = runProcess("tmux", "list-windows", "-t", target, "-F", "#{window_name}")
                        .stdout.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
                    if (winName in windows) {
                        runProcess("tmux", "select-window", "-t", "$target:$winName")
                    } else {
                        runProcess(
                            "tmux", "new-window",
                            "-t", target,
                            "-n", winName,
                            "-c", rootDir.absolutePath,
                            "nvim", targetFile.absolutePath,
                        )
                    }
                }

                val sessionClients = runProcess("tmux", "list-clients", "-t", target).stdout
                if (sessionClients.isBlank()) {
                    val firstClientTty = runProcess("tmux", "list-clients", "-F", "#{client_tty}")
                        .stdout.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)
                    if (firstClientTty != null) {
                        runProcess("tmux", "switch-client", "-c", firstClientTty, "-t", target)
                    } else {
                        ProcessBuilder("ghostty", "--title=wb2-$session", "-e", "tmux", "attach-session", "-t", target).start()
                        Thread.sleep(250)
                    }
                }
                focusGhosttyWindow(session)
            }
        }
        return null
    }

    private fun focusGhosttyWindow(session: String) {
        runCatching {
            val tmpJs = Files.createTempFile("wb2-focus-", ".js")
            try {
                Files.writeString(
                    tmpJs,
                    """
                    var wins = workspace.windowList();
                    var fallback = null;
                    var preferred = null;
                    for (var i = 0; i < wins.length; i++) {
                        var w = wins[i];
                        var cls = String(w.resourceClass || "").toLowerCase();
                        if (cls.indexOf("ghostty") === -1) continue;
                        if (!fallback) fallback = w;
                        var cap = String(w.caption || "");
                        if (cap.indexOf("$session") !== -1 || cap.indexOf("wb2") !== -1) {
                            preferred = w;
                            break;
                        }
                    }
                    var target = preferred || fallback;
                    if (target) {
                        if (target.minimized) target.minimized = false;
                        workspace.activeWindow = target;
                    }
                    """.trimIndent(),
                )
                runProcess(QDBUS, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.unloadScript", KWIN_SCRIPT_NAME)
                runProcess(QDBUS, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.loadScript", tmpJs.toAbsolutePath().toString(), KWIN_SCRIPT_NAME)
                runProcess(QDBUS, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.start")
                runProcess(QDBUS, "org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting.unloadScript", KWIN_SCRIPT_NAME)
            } finally {
                Files.deleteIfExists(tmpJs)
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
