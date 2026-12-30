package com.whiteboard2.app.export

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.ShareCompat
import androidx.core.content.FileProvider
import com.whiteboard2.model.Notebook
import java.io.File

const val DEFAULT_STALE_EXPORT_MAX_AGE_MS = 3_600_000L
private const val PDF_MIME_TYPE = "application/pdf"
private const val CLIPBOARD_LABEL = "Whiteboard Context"

fun buildWhiteboardShareContext(notebook: Notebook): String? {
    val activeSource = notebook.activeSource ?: return null
    return buildList {
        add("context:")
        val recent = if (activeSource.recentPages.isNotEmpty()) {
            "; recent: p. ${activeSource.recentPages.joinToString(", ") { (it + 1).toString() }}"
        } else {
            ""
        }
        add("Active Source: ${activeSource.name} (p. ${activeSource.lastPage + 1} / ${activeSource.pageCount}$recent)")
        val otherSources = notebook.pdfSources.filter { it.sha256 != activeSource.sha256 }
        if (otherSources.isNotEmpty()) {
            val summary = otherSources.joinToString(", ") {
                "${it.name} (p. ${it.lastPage + 1} / ${it.pageCount})"
            }
            add("Other Sources: $summary")
        }
    }.joinToString("\n")
}

fun copyWhiteboardContextToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java)!!
    clipboard.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, text))
}

fun getExportFileUri(context: Context, file: File): Uri =
    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)

fun shareWhiteboardPdf(context: Context, pdfFile: File, title: String) {
    val uri = getExportFileUri(context, pdfFile)
    val chooser = ShareCompat.IntentBuilder(context)
        .setType(PDF_MIME_TYPE)
        .setSubject(title)
        .setChooserTitle("Export Whiteboard PDF")
        .addStream(uri)
        .createChooserIntent()
    if (context !is Activity) {
        chooser.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(chooser)
}

fun cleanupStaleExports(
    context: Context,
    maxAgeMs: Long = DEFAULT_STALE_EXPORT_MAX_AGE_MS,
): Int = cleanupStaleExportsInDir(
    exportsDir = File(context.cacheDir, EXPORTS_DIR_NAME),
    maxAgeMs = maxAgeMs,
)

internal fun cleanupStaleExportsInDir(
    exportsDir: File,
    maxAgeMs: Long = DEFAULT_STALE_EXPORT_MAX_AGE_MS,
    nowMs: Long = System.currentTimeMillis(),
): Int {
    if (!exportsDir.isDirectory) return 0
    val files = exportsDir.listFiles() ?: return 0
    var deleted = 0
    for (file in files) {
        if (!file.isFile) continue
        val ageMs = nowMs - file.lastModified()
        if (maxAgeMs <= 0L || ageMs >= maxAgeMs) {
            if (file.delete()) {
                deleted++
            }
        }
    }
    return deleted
}
