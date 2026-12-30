package com.whiteboard2.app.ui.course

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.AndroidWhiteboardViewModel
import com.whiteboard2.app.course.CourseAction
import com.whiteboard2.app.course.CourseNote
import com.whiteboard2.app.course.CoursePlace
import com.whiteboard2.app.course.ScratchTag
import com.whiteboard2.app.course.coursePage
import com.whiteboard2.app.course.nextScratchNumber
import com.whiteboard2.app.course.placeForPage
import com.whiteboard2.app.course.plainTitle
import com.whiteboard2.app.course.scratchToContinue
import com.whiteboard2.app.course.scratchesOf
import com.whiteboard2.app.course.stepAt
import com.whiteboard2.app.course.stepPageKey
import com.whiteboard2.app.course.turnPlace
import com.whiteboard2.app.ink.InkCanvasView
import com.whiteboard2.course.CourseFigure
import com.whiteboard2.ui.common.PlatformBackHandler
import com.whiteboard2.ui.notebook.noteTagLabel
import kotlinx.coroutines.delay

/** Whether the course is open, how, and where the student is in each note. */
@Stable
class CoursePanelState {
    var open by mutableStateOf(false)
        private set
    var expanded by mutableStateOf(false)
        private set

    /** The student's last choice between full screen and beside the page. Kept until the app closes. */
    private var besidePage = false

    /** The note that was just chosen, whose course opens as soon as it is on the canvas. */
    var noteToOpen by mutableStateOf<String?>(null)
        private set
    private var currentNote: String? = null
    private val places = mutableStateMapOf<String, CoursePlace>()

    /** How far each page is scrolled, by page key. Kept here because the web view doesn't live as long. */
    private val scrolls = HashMap<String, Int>()

    /** Figures that ended the web process. A corrected figure is another one, so it runs. */
    var stoppedFigures by mutableStateOf(emptySet<CourseFigure>())
        private set

    fun stopFigures(figures: Set<CourseFigure>) {
        stoppedFigures += figures
    }

    fun scrollOf(pageKey: String): Int = scrolls[pageKey] ?: 0

    fun onScrolled(pageKey: String, y: Int) {
        scrolls[pageKey] = y
    }

    fun place(sectionId: String): CoursePlace = places[sectionId] ?: CoursePlace()

    /** The note that the app starts with stays on its canvas page. One chosen later opens its course. */
    fun onNoteShown(sectionId: String) {
        if (sectionId.isBlank() || sectionId == currentNote) return
        noteToOpen = if (currentNote == null) null else sectionId
        currentNote = sectionId
        close()
    }

    /** Opens the course at the step that the visible page answers. */
    fun openAt(note: CourseNote, pageProblemId: String) {
        noteToOpen = null
        places[note.sectionId] = placeForPage(note, pageProblemId, place(note.sectionId))
        expanded = !besidePage
        open = true
    }

    /** Swiping up on the canvas: opens the course, or makes the panel beside the page full screen. */
    fun swipeUp(note: CourseNote, pageProblemId: String) {
        if (open) expanded = true else openAt(note, pageProblemId)
    }

    /** Opens a step at its start. */
    fun openStep(sectionId: String, stepId: String) {
        scrolls -= stepPageKey(sectionId, stepId)
        places[sectionId] = place(sectionId).copy(stepId = stepId, contents = false)
    }

    /** Turns one step on (1) or back (-1). False at the end of the chapter. */
    fun turn(note: CourseNote, direction: Int): Boolean {
        val target = turnPlace(note, place(note.sectionId), direction) ?: return false
        openStep(note.sectionId, target.stepId)
        return true
    }

    fun openContents(sectionId: String) {
        places[sectionId] = place(sectionId).copy(contents = true)
    }

    /** Leaves the contents for the step that was open. False when there is none. */
    fun closeContents(note: CourseNote): Boolean {
        val step = place(note.sectionId).copy(contents = false)
        if (note.stepAt(step) == null) return false
        places[note.sectionId] = step
        return true
    }

    fun toggleExample(sectionId: String, stepId: String) {
        val place = place(sectionId)
        val shown = place.shownExamples
        places[sectionId] = place.copy(shownExamples = if (stepId in shown) shown - stepId else shown + stepId)
    }

    fun toggleExpanded() {
        expanded = !expanded
        besidePage = !expanded
    }

    /** Makes room to write: the course closes, or goes back beside the page when that was chosen. */
    fun showCanvas() {
        if (besidePage) expanded = false else close()
    }

    fun close() {
        open = false
        expanded = false
    }

    /** The space the open course takes, or null. */
    fun size(note: CourseNote?, screen: DpSize): DpSize? =
        if (note != null && open) coursePanelSize(screen, expanded) else null
}

/** Everything the canvas screen shows for a course note: the page label and the panel. */
@Composable
fun CourseLayer(
    note: CourseNote,
    state: CoursePanelState,
    screen: DpSize,
    activePageIndex: Int,
    canvas: InkCanvasView?,
    viewModel: AndroidWhiteboardViewModel,
    /** False while a dialog or another full screen page is open. */
    enabled: Boolean,
) {
    val context = LocalContext.current
    val webView = rememberCourseWebView(state.open, state::stopFigures)

    // Choosing a course note opens its course.
    LaunchedEffect(note.sectionId, state.noteToOpen) {
        if (state.noteToOpen != note.sectionId) return@LaunchedEffect
        while (!viewModel.isOnCanvas(note.sectionId)) delay(16)
        state.openAt(note, canvas?.activeScratchTag()?.problemId.orEmpty())
    }

    val place = state.place(note.sectionId)
    val size = state.size(note, screen)
    val sideways = screen.width > screen.height

    val onAction: (CourseAction) -> Unit = { action ->
        when (action) {
            is CourseAction.OpenStep -> state.openStep(note.sectionId, action.stepId)
            is CourseAction.ToggleExample -> state.toggleExample(note.sectionId, action.stepId)
            CourseAction.StartQuiz -> viewModel.startQuiz()
            is CourseAction.Check -> viewModel.checkWithClaude(note, action.kpId) { shareText(context, it) }
            is CourseAction.Solve, is CourseAction.OpenScratch, is CourseAction.AddPage, is CourseAction.NewScratch ->
                if (canvas != null && viewModel.isOnCanvas(note.sectionId)) {
                    openScratch(canvas, action)
                    state.showCanvas()
                }
        }
    }

    PlatformBackHandler(enabled = enabled && state.open) { state.close() }

    Box(Modifier.fillMaxSize()) {
        if (!(state.open && state.expanded)) {
            CourseLabel(
                text = note.pageLabel(activePageIndex) ?: noteTagLabel(note.tag).orEmpty(),
                onClick = {
                    canvas?.commitPendingStrokes()
                    state.openAt(note, note.pages.getOrNull(activePageIndex)?.tag?.problemId.orEmpty())
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(bottom = if (size != null && !sideways) size.height else 0.dp)
                    .then(if (size == null || sideways) Modifier.navigationBarsPadding() else Modifier)
                    .padding(12.dp),
            )
        }
        if (size != null) {
            val stopped = state.stoppedFigures
            val page = remember(note, place, stopped) { coursePage(note, place, stopped) }
            val neighbours = remember(note, place, stopped) {
                listOf(1, -1).mapNotNull { turnPlace(note, place, it) }.map { coursePage(note, it, stopped) }
            }
            val ref = note.stepAt(place)
            CoursePanelFrame(
                title = if (note.isQuiz) "Quiz" else plainTitle(note.chapter?.title ?: note.name),
                expanded = state.expanded,
                sideways = sideways,
                position = ref?.let {
                    StepPosition(it.index, it.count, turnPlace(note, place, -1) != null, turnPlace(note, place, 1) != null)
                },
                onGoToStep = { index ->
                    if (ref != null) note.steps.getOrNull(note.steps.indexOf(ref) + index - ref.index)
                        ?.let { state.openStep(note.sectionId, it.step.id) }
                },
                onToggleContents = { if (ref != null) state.openContents(note.sectionId) else state.closeContents(note) },
                onToggleExpanded = state::toggleExpanded,
                onClose = state::close,
                modifier = Modifier.align(Alignment.BottomEnd).size(size),
            ) { modifier ->
                if (webView != null) {
                    CoursePageView(
                        webView = webView,
                        page = page,
                        neighbours = neighbours,
                        callbacks = CoursePageCallbacks(
                            onAction = onAction,
                            canTurn = { turnPlace(note, place, it) != null },
                            onTurn = { state.turn(note, it) },
                            onPullClose = { if (ref != null || !state.closeContents(note)) state.close() },
                            scrollOf = state::scrollOf,
                            onScrolled = state::onScrolled,
                        ),
                        pullTarget = if (ref == null && note.stepAt(place.copy(contents = false)) != null) "the course" else "your page",
                        modifier = modifier,
                    )
                }
            }
        }
    }
}

/**
 * Shows or adds the page that [action] asks for. The last stroke may still be wet, so it is committed
 * to its own page first. New pages use the same path as the toolbar, which saves and syncs them.
 */
private fun openScratch(canvas: InkCanvasView, action: CourseAction) {
    canvas.commitPendingStrokes()
    val pages = canvas.scratchPages()
    when (action) {
        is CourseAction.Solve -> {
            val latest = scratchesOf(pages, action.problemId).lastOrNull()
            if (latest != null) canvas.selectPage(latest.pageIndices.last()) else canvas.addPage(tag = ScratchTag(action.problemId, 1))
        }
        is CourseAction.OpenScratch ->
            scratchesOf(pages, action.problemId).firstOrNull { it.number == action.number }
                ?.let { canvas.selectPage(it.pageIndices.first()) }
        is CourseAction.AddPage -> {
            val number = scratchToContinue(pages, action.problemId, canvas.activeScratchTag())
            canvas.addPage(tag = ScratchTag(action.problemId, number))
        }
        is CourseAction.NewScratch -> {
            val latest = scratchesOf(pages, action.problemId).lastOrNull()
            if (latest != null && !latest.hasInk) {
                canvas.selectPage(latest.pageIndices.first(), toast = "Scratch ${latest.number} is still empty")
            } else {
                canvas.addPage(tag = ScratchTag(action.problemId, nextScratchNumber(pages, action.problemId)))
            }
        }
        else -> Unit
    }
}

private fun shareText(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    try {
        context.startActivity(Intent.createChooser(send, "Check with Claude"))
    } catch (_: ActivityNotFoundException) {
        // The prompt is on the clipboard already.
    }
}
