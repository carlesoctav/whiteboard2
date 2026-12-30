package com.whiteboard2.app.preview

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.ui.course.CourseLabel
import com.whiteboard2.app.ui.course.CoursePanelFrame
import com.whiteboard2.app.ui.course.StepPosition
import com.whiteboard2.app.ui.course.coursePanelSize
import com.whiteboard2.ui.theme.WhiteboardTheme

/** The page itself is a web view, which static previews can't draw. */
@Composable
private fun PanelSample(screen: DpSize, dark: Boolean, expanded: Boolean = false) = WhiteboardTheme(darkTheme = dark) {
    val size = coursePanelSize(screen, expanded)
    val sideways = screen.width > screen.height
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (!expanded) {
            CourseLabel(
                text = "Problem 2 · scratch 1",
                onClick = {},
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(bottom = if (sideways) 0.dp else size.height)
                    .padding(12.dp),
            )
        }
        CoursePanelFrame(
            title = "Itô calculus",
            expanded = expanded,
            sideways = sideways,
            position = StepPosition(index = 2, count = 8, canGoBack = true, canGoOn = true),
            onGoToStep = {},
            onToggleContents = {},
            onToggleExpanded = {},
            onClose = {},
            modifier = Modifier.align(Alignment.BottomEnd).size(size),
        ) { modifier ->
            Text("Course page", modifier.padding(20.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Preview(widthDp = 1280, heightDp = 800)
@Composable
fun CoursePanelLandscapeDark() = PanelSample(DpSize(1280.dp, 800.dp), dark = true)

@Preview(widthDp = 800, heightDp = 1280)
@Composable
fun CoursePanelPortraitLight() = PanelSample(DpSize(800.dp, 1280.dp), dark = false)

@Preview(widthDp = 800, heightDp = 600)
@Composable
fun CoursePanelFullDark() = PanelSample(DpSize(800.dp, 600.dp), dark = true, expanded = true)
