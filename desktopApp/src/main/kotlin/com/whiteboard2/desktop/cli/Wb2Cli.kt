package com.whiteboard2.desktop.cli

import androidx.ink.geometry.MutableVec
import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.ReadOnlyWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.sync.InternetSyncClient
import com.whiteboard2.desktop.sync.QalcLauncher
import com.whiteboard2.ink.buildWbInkStroke
import com.whiteboard2.ink.resolveWbBrushColorArgb
import com.whiteboard2.model.ItemMeta
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.NotebookManifest
import com.whiteboard2.model.PORTRAIT_SHEET_WIDTH
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbPage
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.ui.theme.DarkWhiteboardExtendedColors
import com.whiteboard2.ui.theme.LightWhiteboardExtendedColors
import com.whiteboard2.ui.theme.WhiteboardExtendedColors
import java.awt.BasicStroke
import java.awt.Color
import java.awt.Graphics2D
import java.awt.RenderingHints
import java.awt.geom.Ellipse2D
import java.awt.geom.Line2D
import java.awt.geom.Path2D
import java.awt.geom.Rectangle2D
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import javax.imageio.ImageIO
import kotlin.io.encoding.Base64
import kotlin.math.roundToInt
import kotlin.system.exitProcess

private const val RENDER_SCALE = 2.0
private const val PAPER_STEP = 32f
private const val DEFAULT_OUTPUT = "/tmp/wb2-page.png"

private val USAGE = """
Usage:
  wb ls [--source android|local]
  wb context [--source android|local]
  wb render [--source android|local] [--notebook <name|id>] [--note <name|id>] [--problem <title|id>] [--page <N|start-end|a,b-c|all>] [--theme dark|light] [-o <path.png>]
  wb mcp
  wb sync status
  wb sync join <WB2:...|wb2-setup:...> [--name <device-name>]
  wb sync pull
  wb sync devices
  wb sync revoke <device-id>
  wb sync promote <device-id> [--force]
  wb sync reset
  wb skill [--install]

  wb help [command]                       list the commands of the server, or show one
  wb <group> <verb> [text] [--name value] run one, such as: wb problem add "Analysis" --title "Limits" --body @limit.typ --solution -

A value '@file' is read from the file and '-' from stdin. A text that starts with '@' is written '@@...'.
Pictures are saved to '--out <folder>', or to a new temporary folder. Their paths are printed.
The server commands need WB2_MCP_TOKEN, and WB2_SERVER_URL unless this computer is paired.
""".trimIndent()

private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
    .withZone(ZoneId.systemDefault())

fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    if (args.isEmpty()) die(USAGE)
    when (args[0]) {
        "-h", "--help" -> println(USAGE)
        "help" -> {
            if (args.size == 1) println("$USAGE\n")
            exitProcess(runHubCommand(args.toList()))
        }
        "ls" -> runLs(args.drop(1))
        "context" -> runContext(args.drop(1))
        "render" -> runRender(args.drop(1))
        "mcp" -> runStdioMcp()
        "sync" -> runSync(args.drop(1))
        "skill" -> runSkill(args.drop(1))
        else -> exitProcess(runHubCommand(args.toList()))
    }
}

private fun openReadOnlyStore(): ReadOnlyWhiteboardStore {
    val cfg = InternetSyncClient.loadConfig()
    return DesktopWhiteboardStore.openReadOnly(
        preferredMirrorId = cfg?.vaultId,
        preferredMirrorLabel = cfg?.writerDeviceName?.ifBlank { cfg.writerDeviceId },
    )
}

private fun runLs(args: List<String>) {
    var sourceFilter: String? = null
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> { println(USAGE); return }
            "--source" -> { sourceFilter = requireArg(args, ++i, "--source"); i++ }
            else -> die("Unknown option: $a\n\n$USAGE")
        }
    }

    openReadOnlyStore().use { store ->
        val sources = when (sourceFilter) {
            null -> buildList {
                store.device?.let { add("android" to it) }
                store.local?.let { add("local" to it) }
            }
            "android" -> listOf("android" to (store.device ?: die("No synced android device database found.")))
            "local" -> listOf("local" to (store.local ?: die("No local 2Sigma database found.")))
            else -> die("Invalid --source: $sourceFilter (expected android or local)")
        }

        if (sources.isEmpty()) die("No 2Sigma databases found.")

        for ((name, db) in sources) {
            val header = if (name == "android") {
                val label = store.deviceLabel
                val details = listOfNotNull(
                    label.takeIf { it.isNotBlank() },
                    store.deviceId?.let { "id=$it" },
                ).joinToString(", ")
                if (details.isNotEmpty()) "android ($details)" else "android"
            } else {
                "local"
            }
            println(header)
            printManifest(db)
        }
    }
}

private fun printManifest(db: WorkspaceDb) {
    val manifest = db.manifest()
    for (nb in manifest.notebooks) {
        val nbMark = if (nb.id == manifest.activeNotebookId) "*" else " "
        val nlmTag = if (nb.origin == "notebooklm" || nb.externalNotebookId.isNotBlank()) " [NotebookLM]" else ""
        println("  $nbMark ${nb.name} [${nb.id}]$nlmTag")
        for (note in nb.notes) {
            val isActive = note.id == manifest.activeNoteId
            val type = if (note.type == NoteType.NOTE) "" else "${note.type.dbValue}, "
            val active = if (isActive) db.document(note.id)?.let { ", active: *${it.activePage + 1}" }.orEmpty() else ""
            println("    ${if (isActive) "*" else " "} ${note.name} [${note.id}] ($type${plural(note.pageCount, "page")}$active)")
            for (problem in note.items.filter { it.type == ItemType.PROBLEM }) printProblem(problem)
        }
        val withoutNote = nb.problems.filter { nb.notesWith(it.id).isEmpty() }
        if (withoutNote.isNotEmpty()) println("      Problems in no note")
        withoutNote.forEach(::printProblem)
    }
}

private fun printProblem(problem: ItemMeta) =
    println("        problem: ${problem.title} [${problem.id}] (${problem.status.label.lowercase()})")

private fun plural(count: Int, noun: String) = if (count == 1) "1 $noun" else "$count ${noun}s"

private fun runContext(args: List<String>) {
    var sourceOpt: String? = null
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> { println(USAGE); return }
            "--source" -> { sourceOpt = requireArg(args, ++i, "--source"); i++ }
            else -> die("Unknown option: $a\n\n$USAGE")
        }
    }

    openReadOnlyStore().use { store ->
        val (sourceName, db) = when (sourceOpt) {
            null -> when {
                store.device != null -> "android" to store.device
                store.local != null -> "local" to store.local
                else -> die("No 2Sigma databases found.")
            }
            "android" -> "android" to (store.device ?: die("No synced android device database found."))
            "local" -> "local" to (store.local ?: die("No local 2Sigma database found."))
            else -> die("Invalid --source: $sourceOpt (expected android or local)")
        }

        val header = if (sourceName == "android") {
            val details = listOfNotNull(
                store.deviceLabel.takeIf { it.isNotBlank() },
                store.deviceId?.let { "id=$it" },
            ).joinToString(", ")
            if (details.isNotEmpty()) "android ($details)" else "android"
        } else {
            "local"
        }
        println("source: $header")

        println("last 5 pages:")
        val pages = db.recentPages(5)
        if (pages.isEmpty()) {
            println("  (empty)")
        } else {
            for (p in pages) {
                val mark = if (p.isActive) "*" else " "
                val target = p.problemId?.let { "--problem ${quoteArg(it)}" } ?: "--note ${quoteArg(p.noteId!!)}"
                val place = listOfNotNull(p.notebookName, p.noteName, p.problemTitle).joinToString(" / ")
                println(
                    "  $mark $place p${p.pageNumber} (${plural(p.strokeCount, "stroke")})" +
                        "  -> wb render --source $sourceName $target --page ${p.pageNumber}",
                )
            }
        }

        val manifest = db.manifest()
        val pdfsDir = File(System.getProperty("user.home"), ".local/share/whiteboard2/pdfs")
        val activeNb = manifest.notebooks.firstOrNull { it.id == manifest.activeNotebookId }
        val activeSource = activeNb?.activeSource
        println("active source:")
        if (activeNb != null && activeSource != null) {
            printSourceEntry(activeNb, activeSource, pdfsDir, isActive = true)
        } else {
            println("  (none)")
        }
        val otherSources = manifest.notebooks
            .sortedByDescending { it.id == manifest.activeNotebookId }
            .flatMap { nb -> nb.sources.map { src -> nb to src } }
            .filter { (nb, src) -> !(nb.id == activeNb?.id && src.sha256 == activeSource?.sha256) }
        if (otherSources.isNotEmpty()) {
            println("other sources:")
            for ((nb, src) in otherSources) {
                printSourceEntry(nb, src, pdfsDir, isActive = false)
            }
        }

        val qalcDirs = manifest.notebooks
            .map { it.workDir.trim() }
            .filter { it.isNotEmpty() }
            .map { File(File(File(QalcLauncher.expandHome(it)), "wb2"), "qalc") }
            .distinctBy { it.absolutePath }
        println("other folder: ${qalcDirs.joinToString(", ") { it.absolutePath }.ifEmpty { "(none)" }}")
        val qalcFiles = qalcDirs
            .filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "qalc" } }
            .sortedByDescending { it.lastModified() }
            .take(10)
            .toList()
        if (qalcFiles.isEmpty()) {
            println("  (empty)")
        } else {
            for (f in qalcFiles) println("  ${f.absolutePath}")
        }

        println("tips:")
        println("  multi-page: wb render --page 10-13  (or --page 2,5-7,12)")
    }
}

private fun printSourceEntry(nb: Notebook, src: Source, pdfsDir: File, isActive: Boolean) {
    val mark = if (isActive) "*" else " "
    val pageWord = if (src.pageCount == 1) "page" else "pages"
    val nlmTag = if (src.origin == "notebooklm" || src.externalSourceId.isNotBlank()) " [NLM]" else ""
    println("  $mark ${nb.name}: ${src.name} [${src.kind}]$nlmTag (${src.pageCount} $pageWord, last: p${src.lastPage + 1})")
    val recent = src.recentPages.take(5).joinToString(", ") { "p${it + 1}" }.ifEmpty { "(none)" }
    println("    last 5 source pages: $recent")
    val sourceFile = File(pdfsDir, "${src.sha256}.pdf")
    val status = if (src.sha256.isNotBlank() && sourceFile.exists()) "synced" else "not synced yet"
    println("    file: ${sourceFile.absolutePath} ($status)")
}

private fun quoteArg(value: String): String =
    if (value.isNotEmpty() && value.all { it.isLetterOrDigit() || it in "._-/" }) {
        value
    } else {
        "'${value.replace("'", "'\\''")}'"
    }

// -----------------------------------------------------------------------------
// wb sync subcommands
// -----------------------------------------------------------------------------

private fun runSync(args: List<String>) {
    if (args.isEmpty()) die(USAGE)
    when (args[0]) {
        "-h", "--help" -> println(USAGE)
        "status" -> runSyncStatus()
        "join" -> runSyncJoin(args.drop(1))
        "pull" -> runSyncPull()
        "devices" -> runSyncDevices()
        "revoke" -> runSyncRevoke(args.drop(1))
        "promote" -> runSyncPromote(args.drop(1))
        "reset" -> runSyncReset()
        else -> die("Unknown sync command: ${args[0]}\n\n$USAGE")
    }
}

private fun runSyncReset() {
    val cfg = InternetSyncClient.loadConfig()
    if (cfg == null) {
        println("status: not paired")
        return
    }
    InternetSyncClient().use { client ->
        client.unpair()
    }
    println("unbound: ${cfg.serverOrigin} (vault ${cfg.vaultId}; local databases preserved)")
}

private fun runSyncStatus() {
    val cfg = InternetSyncClient.loadConfig()
    if (cfg == null) {
        println("status: not paired")
        println("hint: wb sync join <WB2:...>")
        return
    }
    InternetSyncClient().use { client ->
        val remote = runCatching { client.listDevices() }.getOrNull()
        val updated = client.config ?: cfg
        val writer = remote?.devices?.firstOrNull { it.deviceId == remote.activeWriterDeviceId }
        val writerText = when {
            writer != null -> "${writer.deviceName} (${writer.deviceId})"
            updated.writerDeviceName.isNotBlank() -> "${updated.writerDeviceName} (${updated.writerDeviceId})"
            updated.writerDeviceId.isNotBlank() -> updated.writerDeviceId
            else -> "(none)"
        }
        println("server:     ${updated.serverOrigin}")
        println("vault:      ${updated.vaultId}")
        println("device:     ${updated.deviceName} (${updated.deviceId})")
        println("role:       ${updated.role.name}")
        println("writer:     $writerText")
        println("epoch:      ${remote?.writerEpoch ?: updated.writerEpoch}")
        println("head_seq:   local=${updated.lastSeq}" + (remote?.let { " remote=${it.headSeq}" } ?: ""))
        println("source_seq: local=${updated.lastSourceSeq}" + (remote?.let { " remote=${it.sourceSeq}" } ?: ""))
    }
}

private fun runSyncJoin(args: List<String>) {
    var token: String? = null
    var deviceName = InternetSyncClient.defaultDeviceName()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> { println(USAGE); return }
            "--name" -> { deviceName = requireArg(args, ++i, "--name"); i++ }
            else -> {
                if (token == null && !a.startsWith("-")) {
                    token = a
                    i++
                } else {
                    die("Unknown option: $a\n\n$USAGE")
                }
            }
        }
    }
    val rawToken = token ?: die("Missing invite token.\n\nUsage: wb sync join <WB2:...>")
    val store = DesktopWhiteboardStore()
    try {
        InternetSyncClient(store = store).use { client ->
            val cfg = client.pairWithToken(rawToken, deviceName)
            println("paired:     ${cfg.deviceName} (${cfg.deviceId})")
            println("server:     ${cfg.serverOrigin}")
            println("vault:      ${cfg.vaultId}")
            println("role:       ${cfg.role.name}")
            println("epoch:      ${cfg.writerEpoch}")
            println("head_seq:   ${cfg.lastSeq}")
            println("source_seq: ${cfg.lastSourceSeq}")
        }
    } finally {
        store.device?.close()
        store.local.close()
    }
}

private fun runSyncPull() {
    val store = DesktopWhiteboardStore()
    try {
        InternetSyncClient(store = store).use { client ->
            val cfg = client.pullOnce(downloadBaselineIfMissing = true)
            val nbCount = store.device?.manifest()?.notebooks?.size ?: 0
            println("synced:     ${cfg.serverOrigin} (vault ${cfg.vaultId})")
            println("role:       ${cfg.role.name}")
            println("epoch:      ${cfg.writerEpoch}")
            println("head_seq:   ${cfg.lastSeq}")
            println("source_seq: ${cfg.lastSourceSeq}")
            println("notebooks:  $nbCount")
        }
    } finally {
        store.device?.close()
        store.local.close()
    }
}

private fun runSyncDevices() {
    InternetSyncClient().use { client ->
        val resp = client.listDevices()
        val selfId = client.config?.deviceId
        println("vault: ${resp.vaultId}  epoch: ${resp.writerEpoch}  head_seq: ${resp.headSeq}  source_seq: ${resp.sourceSeq}")
        for (d in resp.devices) {
            val writerMark = if (d.deviceId == resp.activeWriterDeviceId) "*" else " "
            val selfTag = if (d.deviceId == selfId) " (self)" else ""
            val revokedTag = if (d.revokedAt > 0L) " [REVOKED]" else ""
            val seen = if (d.lastSeenAt > 0L) TIME_FMT.format(Instant.ofEpochMilli(d.lastSeenAt)) else "never"
            println("  $writerMark ${d.deviceId}  ${d.role.name.padEnd(14)}  ${d.deviceName}$selfTag$revokedTag  last_seen=$seen")
        }
    }
}

private fun runSyncRevoke(args: List<String>) {
    val deviceId = args.firstOrNull()?.takeIf { !it.startsWith("-") }
        ?: die("Missing device-id.\n\nUsage: wb sync revoke <device-id>")
    InternetSyncClient().use { client ->
        client.revokeDevice(deviceId)
        println("revoked: $deviceId")
    }
}

private fun runSyncPromote(args: List<String>) {
    var targetDeviceId: String? = null
    var force = false
    for (a in args) {
        when (a) {
            "-h", "--help" -> { println(USAGE); return }
            "--force" -> force = true
            else -> {
                if (targetDeviceId == null && !a.startsWith("-")) {
                    targetDeviceId = a
                } else {
                    die("Unknown option: $a\n\n$USAGE")
                }
            }
        }
    }
    val deviceId = targetDeviceId ?: die("Missing device-id.\n\nUsage: wb sync promote <device-id> [--force]")
    InternetSyncClient().use { client ->
        val cfg = client.config ?: die("Not paired with an Internet Sync server.")
        val resp = if (force) {
            client.promoteWriter(deviceId, force = true)
        } else if (cfg.role == DeviceRole.WRITER) {
            client.handoffWriter(deviceId)
        } else {
            client.promoteWriter(deviceId, force = false)
        }
        println("active_writer: ${resp.activeWriterDeviceId}")
        println("writer_epoch:  ${resp.writerEpoch}")
        println("head_seq:      ${resp.headSeq}")
    }
}

private fun runSkill(args: List<String>) {
    var install = false
    for (a in args) {
        when (a) {
            "-h", "--help" -> { println(USAGE); return }
            "--install", "install" -> install = true
            else -> die("Unknown option: $a\n\n$USAGE")
        }
    }
    if (install) {
        println(installSkill(File(System.getProperty("user.home"))).absolutePath)
    } else {
        print(skillText())
    }
}

/** Writes the bundled skill under `<home>/.agents/skills` and returns the file. */
internal fun installSkill(home: File): File = File(home, ".agents/skills/whiteboard2/SKILL.md").apply {
    parentFile.mkdirs()
    writeText(skillText())
}

private fun skillText(): String = DesktopWhiteboardStore::class.java
    .getResourceAsStream("/whiteboard2/SKILL.md")!!
    .bufferedReader()
    .use { it.readText() }

private fun runRender(args: List<String>) {
    var sourceOpt: String? = null
    var notebookOpt: String? = null
    var noteOpt: String? = null
    var problemOpt: String? = null
    var pageSpec: String? = null
    var themeOpt = "dark"
    var outPath = DEFAULT_OUTPUT

    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "-h", "--help" -> { println(USAGE); return }
            "--source" -> { sourceOpt = requireArg(args, ++i, "--source"); i++ }
            "--notebook" -> { notebookOpt = requireArg(args, ++i, "--notebook"); i++ }
            "--note" -> { noteOpt = requireArg(args, ++i, "--note"); i++ }
            "--problem" -> { problemOpt = requireArg(args, ++i, "--problem"); i++ }
            "--page" -> { pageSpec = requireArg(args, ++i, "--page"); i++ }
            "--theme" -> { themeOpt = requireArg(args, ++i, "--theme"); i++ }
            "-o", "--output" -> { outPath = requireArg(args, ++i, a); i++ }
            else -> die("Unknown option: $a\n\n$USAGE")
        }
    }

    val ext = when (themeOpt.lowercase()) {
        "dark" -> DarkWhiteboardExtendedColors
        "light" -> LightWhiteboardExtendedColors
        else -> die("Invalid --theme: $themeOpt (expected dark or light)")
    }

    openReadOnlyStore().use { store ->
        val db = when (sourceOpt) {
            null -> store.device ?: store.local ?: die("No 2Sigma databases found.")
            "android" -> store.device ?: die("No synced android device database found.")
            "local" -> store.local ?: die("No local 2Sigma database found.")
            else -> die("Invalid --source: $sourceOpt (expected android or local)")
        }

        val docId = try {
            findDocument(db.manifest(), notebookOpt, noteOpt, problemOpt)
        } catch (e: CliException) {
            die(e.message!!)
        }
        val doc = db.document(docId) ?: die("There are no pages yet")
        val pages = if (pageSpec != null) {
            parsePageSpec(pageSpec, doc.pages.size)
        } else {
            listOf(doc.activePage + 1)
        }
        val multi = pages.size > 1
        for (p in pages) {
            val image = renderPage(doc.pages[p - 1], doc.canvasHeight, ext)
            val outFile = pageOutFile(outPath, p, multi)
            outFile.parentFile?.mkdirs()
            ImageIO.write(image, "png", outFile)
            println(outFile.absolutePath)
        }
    }
}

/** The id of the problem or note to render. Without names it is the note that is open. */
internal fun findDocument(manifest: NotebookManifest, notebookOpt: String?, noteOpt: String?, problemOpt: String?): String {
    fun <T> pick(all: List<T>, wanted: String, what: String, id: (T) -> String, name: (T) -> String): T {
        all.firstOrNull { id(it) == wanted }?.let { return it }
        val named = all.filter { name(it).equals(wanted, ignoreCase = true) }
        if (named.size > 1) fail("There are ${named.size} of this $what. Use an id: ${named.joinToString { id(it) }}")
        return named.singleOrNull() ?: fail("${what.replaceFirstChar(Char::uppercase)} not found: $wanted")
    }

    val notebooks = if (notebookOpt == null) {
        manifest.notebooks
    } else {
        listOf(pick(manifest.notebooks, notebookOpt, "notebook", { it.id }, { it.name }))
    }
    val notes = notebooks.flatMap { it.notes }
    // The name of a note, such as Quick Notes, can be in every notebook. The open notebook goes first.
    val note = noteOpt?.let { wanted ->
        val open = notes.filter { it.notebookId == manifest.activeNotebookId }
        val near = open.filter { it.id == wanted || it.name.equals(wanted, ignoreCase = true) }
        pick(near.ifEmpty { notes }, wanted, "note", { it.id }, { it.name })
    }
    if (problemOpt != null) {
        val problems = note?.items?.filter { it.type == ItemType.PROBLEM } ?: notebooks.flatMap { it.problems }
        return pick(problems, problemOpt, "problem", { it.id }, { it.title }).id
    }
    return (note ?: notes.firstOrNull { it.id == manifest.activeNoteId } ?: notes.firstOrNull())?.id
        ?: fail("There are no notes yet")
}

internal fun parsePageSpec(spec: String, maxPage: Int): List<Int> {
    if (spec.trim().equals("all", ignoreCase = true)) {
        if (maxPage < 1) die("There are no pages yet")
        return (1..maxPage).toList()
    }
    val result = LinkedHashSet<Int>()
    for (part in spec.split(",")) {
        val token = part.trim()
        if (token.isEmpty()) die("Invalid --page: $spec")
        val dash = token.indexOf('-')
        if (dash >= 0) {
            val start = token.substring(0, dash).toIntOrNull() ?: die("Invalid --page range: $token")
            val end = token.substring(dash + 1).toIntOrNull() ?: die("Invalid --page range: $token")
            if (start < 1 || end < start || end > maxPage) {
                die("Page range $start-$end out of range (1..$maxPage)")
            }
            for (p in start..end) result.add(p)
        } else {
            val p = token.toIntOrNull() ?: die("Invalid --page: $token")
            if (p !in 1..maxPage) die("Page $p out of range (1..$maxPage)")
            result.add(p)
        }
    }
    return result.toList()
}

private fun pageOutFile(outPath: String, pageNum: Int, multi: Boolean): File {
    if (!multi) return File(outPath)
    val f = File(outPath)
    val ext = f.extension
    val stem = f.nameWithoutExtension
    val name = if (ext.isNotEmpty()) "$stem-p$pageNum.$ext" else "$stem-p$pageNum"
    return if (f.parentFile != null) File(f.parentFile, name) else File(name)
}

private fun renderPage(page: WbPage, canvasHeight: Float, ext: WhiteboardExtendedColors): BufferedImage {
    val w = PORTRAIT_SHEET_WIDTH
    val h = canvasHeight
    val img = BufferedImage((w * RENDER_SCALE).toInt(), (h * RENDER_SCALE).toInt(), BufferedImage.TYPE_INT_ARGB)
    val g2 = img.createGraphics()
    try {
        g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON)
        g2.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY)
        g2.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
        g2.scale(RENDER_SCALE, RENDER_SCALE)

        g2.color = Color(ext.whiteboardCanvasBgArgb, true)
        g2.fill(Rectangle2D.Float(0f, 0f, w, h))

        drawPaper(g2, page.background, w, h, ext.whiteboardGridArgb)

        for (pageImg in page.images) {
            if (pageImg.pngBase64.isBlank()) continue
            val decoded = ImageIO.read(ByteArrayInputStream(Base64.decode(pageImg.pngBase64)))
            g2.drawImage(
                decoded,
                pageImg.x.roundToInt(),
                pageImg.y.roundToInt(),
                pageImg.width.roundToInt(),
                pageImg.height.roundToInt(),
                null,
            )
        }

        val isLight = !ext.isDark
        val vec = MutableVec()
        for (stroke in page.strokes) {
            val ink = buildWbInkStroke(stroke, isLightSurface = isLight, defaultInkArgb = ext.whiteboardDefaultInkArgb) ?: continue
            val shape = ink.shape
            g2.color = Color(resolveWbBrushColorArgb(stroke.tool, stroke.color, isLight, ext.whiteboardDefaultInkArgb), true)
            for (g in 0 until shape.getRenderGroupCount()) {
                val path = Path2D.Float(Path2D.WIND_NON_ZERO)
                for (o in 0 until shape.getOutlineCount(g)) {
                    val n = shape.getOutlineVertexCount(g, o)
                    if (n < 3) continue
                    shape.populateOutlinePosition(g, o, 0, vec)
                    path.moveTo(vec.x, vec.y)
                    for (v in 1 until n) {
                        shape.populateOutlinePosition(g, o, v, vec)
                        path.lineTo(vec.x, vec.y)
                    }
                    path.closePath()
                }
                g2.fill(path)
            }
        }
    } finally {
        g2.dispose()
    }
    return img
}

private fun drawPaper(g2: Graphics2D, template: WbPaperTemplate, w: Float, h: Float, gridArgb: Int) {
    val gridColor = Color(gridArgb, true)
    when (template) {
        WbPaperTemplate.BLANK -> Unit
        WbPaperTemplate.DOTS -> {
            g2.color = gridColor
            val r = 1.6f
            var y = PAPER_STEP
            while (y < h) {
                var x = PAPER_STEP
                while (x < w) {
                    g2.fill(Ellipse2D.Float(x - r, y - r, r * 2f, r * 2f))
                    x += PAPER_STEP
                }
                y += PAPER_STEP
            }
        }
        WbPaperTemplate.GRID -> {
            g2.color = gridColor
            g2.stroke = BasicStroke(1f)
            var x = PAPER_STEP
            while (x < w) { g2.draw(Line2D.Float(x, 0f, x, h)); x += PAPER_STEP }
            var y = PAPER_STEP
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += PAPER_STEP }
        }
        WbPaperTemplate.RULED -> {
            g2.color = gridColor
            g2.stroke = BasicStroke(1.2f)
            var y = 64f
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += 40f }
        }
        WbPaperTemplate.AXES -> {
            val cx = w / 2f
            val cy = h / 2f
            val faintAlpha = (((gridArgb ushr 24) and 0xFF) * 0.4f).toInt()
            g2.color = Color((faintAlpha shl 24) or (gridArgb and 0x00FFFFFF), true)
            g2.stroke = BasicStroke(1f)
            var x = cx % PAPER_STEP
            while (x < w) { g2.draw(Line2D.Float(x, 0f, x, h)); x += PAPER_STEP }
            var y = cy % PAPER_STEP
            while (y < h) { g2.draw(Line2D.Float(0f, y, w, y)); y += PAPER_STEP }
            g2.color = gridColor
            g2.stroke = BasicStroke(2.4f)
            g2.draw(Line2D.Float(0f, cy, w, cy))
            g2.draw(Line2D.Float(cx, 0f, cx, h))
        }
    }
}

private fun requireArg(args: List<String>, index: Int, flag: String): String =
    args.getOrNull(index) ?: die("Missing value for $flag\n\n$USAGE")

private fun die(message: String): Nothing {
    System.err.println(message)
    exitProcess(1)
}
