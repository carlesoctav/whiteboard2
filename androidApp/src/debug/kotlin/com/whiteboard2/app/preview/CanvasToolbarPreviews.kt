package com.whiteboard2.app.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncConnectionState
import com.whiteboard2.ui.canvas.CanvasToolbar
import com.whiteboard2.ui.theme.LocalWhiteboardColors
import com.whiteboard2.ui.theme.WhiteboardTheme

@Composable
private fun ToolbarSample(dark: Boolean, tool: WbTool = WbTool.PEN, connected: Boolean = true) {
    WhiteboardTheme(darkTheme = dark) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(120.dp)
                .background(Color(LocalWhiteboardColors.current.whiteboardCanvasBgArgb)),
        ) {
            CanvasToolbar(
                notebookSectionLabel = "Linear Algebra / Week 3",
                isVisible = true,
                activeTool = tool,
                activeSwatchIndex = 1,
                activeSizeIndex = 1,
                paperTemplate = WbPaperTemplate.RULED,
                activePageIndex = 1,
                pageCount = 12,
                canUndo = true,
                canRedo = false,
                isDark = dark,
                isExporting = false,
                syncState = if (connected) {
                    SyncConnectionState.Connected("ws://preview")
                } else {
                    SyncConnectionState.Disconnected()
                },
                onOpenNotebooks = {},
                onSelectTool = {},
                onSelectSwatch = {},
                onSelectSize = {},
                onUndo = {},
                onRedo = {},
                onCyclePaper = {},
                onPrevPage = {},
                onNextPage = {},
                onAddPage = {},
                onRequestDeletePage = {},
                onExportPdf = {},
                onOpenMirror = {},
                onOpenInternetSync = {},
                onToggleTheme = {},
                showStylusControls = true,
                penOnlyMode = true,
                internetSyncPaired = !connected,
                internetSyncConnected = connected,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp, start = 12.dp, end = 12.dp),
            )
        }
    }
}

@Preview(name = "Landscape dark", widthDp = 1280)
@Composable
fun ToolbarLandscapeDark() = ToolbarSample(dark = true)

@Preview(name = "Landscape light", widthDp = 1280)
@Composable
fun ToolbarLandscapeLight() = ToolbarSample(dark = false, tool = WbTool.HIGHLIGHTER, connected = false)

@Preview(name = "Portrait dark", widthDp = 800)
@Composable
fun ToolbarPortraitDark() = ToolbarSample(dark = true, tool = WbTool.ERASER)

@Preview(name = "Small tablet landscape", widthDp = 1000)
@Composable
fun ToolbarSmallTabletLandscape() = ToolbarSample(dark = true)

@Preview(name = "Small tablet portrait", widthDp = 600)
@Composable
fun ToolbarSmallTabletPortrait() = ToolbarSample(dark = false)
