package com.whiteboard2.app.export

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.app.ShareCompat
import androidx.core.content.FileProvider
import java.io.File

const val DEFAULT_STALE_EXPORT_MAX_AGE_MS = 3_600_000L
private const val PDF_MIME_TYPE = "application/pdf"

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
