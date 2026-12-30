package com.whiteboard2.app.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.ui.pdf.PdfColorMode
import com.whiteboard2.app.ui.pdf.PdfPageBar
import com.whiteboard2.app.ui.pdf.PdfStackPopover
import com.whiteboard2.app.ui.pdf.PdfTocRow
import com.whiteboard2.app.ui.pdf.PdfTopBar
import com.whiteboard2.app.ui.pdf.TocNode
import com.whiteboard2.model.NoteTag
import com.whiteboard2.model.Notebook
import com.whiteboard2.model.SectionMeta
import com.whiteboard2.model.Source
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.canvas.InkStylePanel
import com.whiteboard2.ui.canvas.ToolbarMenuContent
import com.whiteboard2.ui.notebook.DeleteNotebookDialog
import com.whiteboard2.ui.notebook.LibraryChapter
import com.whiteboard2.ui.notebook.NotebookLibrary
import com.whiteboard2.ui.theme.WhiteboardTheme

private val samplePdfs = listOf(
    Source("a", "Introduction to Linear Algebra.pdf", pageCount = 584, lastPage = 212),
    Source("b", "Problem set 3.pdf", pageCount = 6, lastPage = 1),
)

private fun sections(notebookId: String, vararg names: Pair<String, Int>) = names.mapIndexed { i, (name, pages) ->
    SectionMeta("$notebookId-$i", notebookId, name, pages)
}

private val sampleNotebooks = listOf(
    Notebook(
        id = "la",
        name = "Linear Algebra",
        color = "#7AA2CC",
        sections = sections(
            "la", "Week 1: Vectors" to 8, "Week 2: Matrices" to 14, "Week 3: Eigenvalues and eigenvectors" to 5,
            "Exam prep" to 1,
        ) + SectionMeta("la-ch", "la", "Vector spaces", 6, tag = NoteTag.CHAPTER, courseRef = "course/la/spaces"),
        sources = samplePdfs,
    ),
    Notebook("ml", "Machine Learning", "#34D399", sections = sections("ml", "Quick Notes" to 3)),
    Notebook("res", "Research ideas", "#F0C966", sections = sections("res", "Quick Notes" to 1, "Papers" to 22)),
    Notebook("gen", "General", "#E85D75", sections = sections("gen", "Quick Notes" to 1)),
)

@Composable
private fun LibrarySample(dark: Boolean, activeId: String = "la") = WhiteboardTheme(darkTheme = dark) {
    NotebookLibrary(
        notebooks = sampleNotebooks,
        activeNotebookId = activeId,
        activeSectionId = "la-2",
        syncState = SyncConnectionState.Connected("ws://preview", "desktop"),
        onSelectSection = { _, _ -> },
        onCreateNotebook = { _, _, _ -> },
        onSetNotebookPath = { _, _ -> },
        onDeleteNotebook = {},
        onCreateSection = { _, _ -> },
        onDeleteSection = { _, _ -> },
        onDismiss = {},
        onRenameNotebook = { _, _ -> },
        onRenameSection = { _, _, _ -> },
        onAddSource = {},
        onOpenSource = { _, _ -> },
        onRemoveSource = { _, _ -> },
        chapters = mapOf(
            "la" to listOf(LibraryChapter("course/la/spaces", "Vector spaces"), LibraryChapter("course/la/maps", "Linear maps")),
        ),
        onOpenChapter = { _, _ -> },
    )
}

@Preview(widthDp = 1280, heightDp = 800)
@Composable
fun LibraryLandscapeDark() = LibrarySample(dark = true)

@Preview(widthDp = 1280, heightDp = 800)
@Composable
fun LibraryLandscapeLight() = LibrarySample(dark = false)

@Preview(widthDp = 600, heightDp = 900)
@Composable
fun LibraryNarrowDark() = LibrarySample(dark = true)

@Preview(widthDp = 800, heightDp = 500)
@Composable
fun DeleteNotebookPreview() = WhiteboardTheme(darkTheme = true) {
    Surface(Modifier.fillMaxSize()) { DeleteNotebookDialog(sampleNotebooks.first(), {}, {}) }
}

/** The contents of the two toolbar popups; popups themselves are not drawn in static previews. */
@Composable
private fun MenusSample(dark: Boolean) = WhiteboardTheme(darkTheme = dark) {
    Row(
        modifier = Modifier.background(MaterialTheme.colorScheme.surface).padding(16.dp),
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.large) {
            InkStylePanel(1, 1, dark, {}, {})
        }
        Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = MaterialTheme.shapes.medium) {
            Column(Modifier.width(270.dp).padding(vertical = 8.dp)) {
                ToolbarMenuContent(
                    paperTemplate = WbPaperTemplate.RULED,
                    isDark = dark,
                    isExporting = false,
                    canDeletePage = true,
                    syncEntries = emptyList(),
                    showStylusControls = true,
                    penOnlyMode = true,
                    onCyclePaper = {},
                    onTogglePenOnly = {},
                    onOpenPenConfig = {},
                    onExportPdf = {},
                    onExportPng = null,
                    onToggleTheme = {},
                    onRequestDeletePage = {},
                    onClose = {},
                )
            }
        }
    }
}

@Preview(widthDp = 560)
@Composable
fun MenusDark() = MenusSample(dark = true)

@Preview(widthDp = 560)
@Composable
fun MenusLight() = MenusSample(dark = false)

@Composable
private fun PdfSample(stackOpen: Boolean, dark: Boolean) = WhiteboardTheme(darkTheme = dark) {
    Box(Modifier.fillMaxSize().background(PdfColorMode.NIGHT.bgColor)) {
        PdfTopBar(
            title = "Introduction to Linear Algebra",
            pdfPosition = 1,
            pdfCount = 2,
            colorMode = PdfColorMode.NIGHT,
            stackOpen = stackOpen,
            onClose = {},
            onToggleStack = {},
            onOpenContents = {},
            onCrop = {},
            onOpenColorMenu = {},
            onSelectColorMode = {},
        )
        if (stackOpen) {
            PdfStackPopover(samplePdfs, "a", false, {}, {}, {}, {})
        } else {
            PdfPageBar(212, 584, {}, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Preview(widthDp = 800, heightDp = 500)
@Composable
fun PdfReaderDark() = PdfSample(stackOpen = false, dark = true)

@Preview(widthDp = 800, heightDp = 500)
@Composable
fun PdfStackDark() = PdfSample(stackOpen = true, dark = true)

@Preview(widthDp = 800, heightDp = 500)
@Composable
fun PdfStackLight() = PdfSample(stackOpen = true, dark = false)

@Preview(widthDp = 600)
@Composable
fun PdfContentsDark() = WhiteboardTheme(darkTheme = true) {
    Surface {
        Column(Modifier.padding(16.dp)) {
            val child = TocNode("1.1", "Vectors and linear combinations", 11, 1, emptyList())
            PdfTocRow(TocNode("1", "Introduction to vectors", 10, 0, listOf(child)), true, {}, {})
            PdfTocRow(child, false, {}, {})
            PdfTocRow(TocNode("2", "Solving linear equations", 40, 0, listOf(child)), false, {}, {})
        }
    }
}
