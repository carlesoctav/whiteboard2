package com.whiteboard2.desktop

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.data.problemChanges
import com.whiteboard2.desktop.data.stroke
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.model.WbTool
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncPoint
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.TabletScreen
import com.whiteboard2.sync.wire.WbOpPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** The network isn't started here: the messages of the tablet are given to the view model directly. */
class DesktopWhiteboardViewModelTest {
    @TempDir
    lateinit var root: Path

    /** The mirror of a tablet with a quiz and one problem in it. */
    private fun withMirror(): DesktopWhiteboardViewModel {
        val store = DesktopWhiteboardStore(root)
        val file = root.resolve("tablet.db")
        val mirror = WorkspaceDb(file)
        mirror.createNotebook("nb", "Analysis", "#000000")
        mirror.createNote("quiz", "nb", "Quiz 1", NoteType.QUIZ)
        mirror.createNote("plain", "nb", "Limits")
        mirror.applySourceOps(problemChanges(1, "p1", "quiz"))
        mirror.apply(WbOpPayload.SetActiveState(activeNotebookId = "nb", activeNoteId = "quiz"))
        mirror.close()
        store.replaceMirror("Pad", Files.readAllBytes(file))
        store.mirror!!.close()
        store.local.close()
        return DesktopWhiteboardViewModel(root).apply {
            this.store.openMirror()
            show(NotebookSource.MIRROR)
        }
    }

    private fun DesktopWhiteboardViewModel.shown() = document.pages.map { page -> page.strokes.map { it.id } }
    private fun WorkspaceDb.ink(docId: String) = document(docId)!!.pages.map { page -> page.strokes.map { it.id } }
    private fun problem(vm: DesktopWhiteboardViewModel) = vm.manifest.notebooks.single().notes.flatMap { it.items }.single()
    private fun add(docId: String, id: String, page: Int = 0) =
        SyncMessage.AddStrokes(docId, page, listOf(SyncStroke.fromWbStroke(stroke(id))))

    @Test
    fun `a problem of the mirror is shown read-only while the tablet writes on it`() {
        val vm = withMirror()
        vm.selectProblem("nb", problem(vm))
        assertEquals("Analysis / Problem p1", vm.title)
        assertTrue(vm.isReadOnly)

        vm.onRemoteMessage(add("p1", "a"))
        vm.onRemoteMessage(SyncMessage.AddPage("p1", "p1/second", WbPaperTemplate.DOTS))
        vm.onRemoteMessage(add("p1", "b", page = 1))
        vm.onRemoteMessage(SyncMessage.SetBackground("p1", 0, WbPaperTemplate.GRID))
        assertEquals(listOf(WbPaperTemplate.GRID, WbPaperTemplate.GRID), vm.document.pages.map { it.background })
        assertEquals(listOf(listOf("a"), listOf("b")), vm.shown())
        vm.setActivePage(1)
        vm.onRemoteMessage(add("quiz", "c"))
        vm.onRemoteMessage(SyncMessage.SelectPage("p1", 0))
        assertEquals(1, vm.activePageIndex, "the reader keeps their place")

        vm.commitStroke(0, stroke("mine"))
        vm.eraseStrokes(0, setOf("a"))
        vm.addPage()
        vm.deleteActivePage()
        vm.cyclePaper()
        val mirror = vm.store.mirror!!
        assertEquals(listOf(listOf("a"), listOf("b")), mirror.ink("p1"))
        assertEquals("quiz", mirror.manifest().activeNoteId)

        vm.selectNote("nb", "quiz")
        assertNull(vm.activeProblemId)
        assertEquals(listOf(listOf("c")), vm.shown())
        vm.commitStroke(0, stroke("mine"))
        assertEquals(listOf(listOf("c")), mirror.ink("quiz"), "only the tablet writes")
    }

    @Test
    fun `beside a note are all its items and beside a problem only that one`() {
        val vm = withMirror()
        assertEquals(listOf("p1"), vm.items.map { it.id })
        vm.selectNote("nb", "plain")
        assertEquals(emptyList(), vm.items)
        vm.selectNote("nb", "quiz")
        vm.store.mirror!!.applySourceOps(problemChanges(2, "p2", "quiz"))
        vm.selectNote("nb", "quiz")
        assertEquals(setOf("p1", "p2"), vm.items.map { it.id }.toSet())
        vm.selectProblem("nb", "p2")
        assertEquals(listOf("p2"), vm.items.map { it.id })
    }

    @Test
    fun `changes of notes that aren't here are ignored`() {
        val vm = withMirror()
        for (msg in listOf(
            add("made-later", "x"), add("quiz", "x", page = 7), SyncMessage.EraseStrokes("made-later", 0, listOf("x")),
            SyncMessage.AddPage("made-later", "pg", WbPaperTemplate.DOTS), SyncMessage.DeletePage("quiz", 7),
            SyncMessage.ClearPage("made-later", 0), SyncMessage.SelectPage("made-later", 2),
            SyncMessage.SetBackground("made-later", 0, WbPaperTemplate.DOTS), SyncMessage.DeleteImage("made-later", 0, "i"),
        )) {
            vm.onRemoteMessage(msg)
        }
        assertEquals(listOf(emptyList()), vm.shown())
        assertEquals(1, vm.store.mirror!!.manifest().notebooks.size)
    }

    @Test
    fun `the notes of the server are only read and are apart from the mirror`() {
        val vm = withMirror()
        val server = vm.store.ensureMirrorDatabase("vault", "Pad")
        server.createNotebook("nb", "Analysis", "#000000")
        server.createNote("quiz", "nb", "Quiz 1", NoteType.QUIZ)
        server.createNote("plain", "nb", "Limits")
        server.apply(WbOpPayload.SetActiveState(activeNotebookId = "nb", activeNoteId = "quiz"))
        vm.onRemoteMessage(add("quiz", "a"))
        assertEquals(listOf(emptyList()), server.ink("quiz"))

        vm.show(NotebookSource.INTERNET)
        vm.selectNote("nb", "plain")
        assertEquals("Analysis / Limits", vm.title)
        vm.commitStroke(0, stroke("mine"))
        vm.createNote("nb", "New", NoteType.NOTE)
        vm.deleteNote("nb", "plain")
        assertEquals("quiz", server.manifest().activeNoteId, "looking around isn't a change")
        assertEquals(2, server.manifest().notebooks.single().notes.size)
        assertEquals(listOf(emptyList()), server.ink("plain"))
        assertEquals(listOf(listOf("a")), vm.store.mirror!!.ink("quiz"))
    }

    @Test
    fun `the window goes where the tablet goes`() {
        val vm = withMirror()
        val place = SyncMessage.Place("nb", "quiz")
        vm.onRemoteMessage(SyncMessage.AddPage("quiz", "quiz/2", WbPaperTemplate.DOTS))
        vm.onRemoteMessage(place.copy(pageIndex = 1))
        assertEquals("Analysis / Quiz 1" to 1, vm.title to vm.activePageIndex)
        assertEquals(TabletScreen.PAGE, vm.moved?.screen)
        vm.onRemoteMessage(place.copy(problemId = "p1"))
        assertEquals("p1", vm.activeProblemId)
        vm.onRemoteMessage(place.copy(noteId = "plain"))
        assertEquals("Analysis / Limits" to null, vm.title to vm.activeProblemId)

        val over = vm.moved
        vm.onRemoteMessage(place)
        assertSame(over, vm.moved, "what is open beside the page here stays while the tablet only turns pages")
        vm.onRemoteMessage(place.copy(screen = TabletScreen.PDF, sourceSha256 = "x", sourcePage = 7))
        assertEquals(7, vm.moved?.sourcePage)
    }

    @Test
    fun `writing on the tablet brings back a reader who looked around`() {
        val vm = withMirror()
        vm.onRemoteMessage(SyncMessage.Place("nb", "quiz"))
        vm.selectNote("nb", "plain")
        assertEquals("plain", vm.activeNoteId)
        vm.onRemoteMessage(SyncMessage.StrokeBegin("quiz", 0, "s", WbTool.PEN, "#ffffff", 4f, SyncPoint(1f, 1f, 1f)))
        assertEquals("quiz", vm.activeNoteId)
    }

    @Test
    fun `a new database from the tablet keeps the place and the ink that crossed it on the way`() {
        val vm = withMirror()
        val bytes = Files.readAllBytes(root.resolve("tablet.db"))
        vm.onRemoteMessage(SyncMessage.Place("nb", "plain"))
        vm.onRemoteMessage(add("plain", "a"))
        vm.onRemoteMessage(add("plain", "b"))
        vm.onRemoteMessage(SyncMessage.EraseStrokes("plain", 0, listOf("a")))
        vm.store.replaceMirror("Pad", bytes)
        vm.onMirrorLoaded("Pad")
        assertEquals("plain", vm.activeNoteId)
        assertEquals(listOf(listOf("b")), vm.shown())
    }

    @Test
    fun `nothing runs before the user has chosen`() {
        val vm = DesktopWhiteboardViewModel(root)
        assertNull(vm.mode)
        assertFalse(vm.isShown)
        vm.choose(NotebookSource.INTERNET)
        assertEquals(NotebookSource.INTERNET, vm.mode)
        assertFalse(vm.isShown, "not paired, so there is nothing to show")
        vm.leave()
        assertNull(vm.mode)
    }

    @Test
    fun `a deleted page of an own note comes back with its ink`() {
        val vm = DesktopWhiteboardViewModel(root)
        vm.commitStroke(0, stroke("a"))
        vm.addPage()
        vm.commitStroke(1, stroke("b"))
        vm.deleteActivePage()
        assertEquals(listOf(listOf("a")), vm.shown())
        val deleted = vm.deletedPages(vm.activeNoteId).single()
        vm.restorePage(deleted.id)
        assertEquals(listOf(listOf("a"), listOf("b")), vm.shown())
        assertEquals(emptyList(), vm.deletedPages(vm.activeNoteId))
    }

    @Test
    fun `undo brings erased strokes back`() {
        val vm = DesktopWhiteboardViewModel(root)
        vm.commitStroke(0, stroke("a"))
        vm.eraseStrokes(0, setOf("a"))
        vm.undo()
        assertEquals(listOf(listOf("a")), vm.store.local.ink(vm.activeNoteId))
        vm.redo()
        assertEquals(listOf(emptyList()), vm.store.local.ink(vm.activeNoteId))
    }
}
