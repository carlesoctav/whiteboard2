package com.whiteboard2.desktop

import com.whiteboard2.desktop.data.DesktopWhiteboardStore
import com.whiteboard2.desktop.data.WorkspaceDb
import com.whiteboard2.desktop.data.problemChanges
import com.whiteboard2.desktop.data.stroke
import com.whiteboard2.desktop.sync.InternetSyncClient
import com.whiteboard2.desktop.sync.InternetSyncConfig
import com.whiteboard2.model.NoteType
import com.whiteboard2.model.NotebookSource
import com.whiteboard2.model.WbPaperTemplate
import com.whiteboard2.sync.SyncMessage
import com.whiteboard2.sync.SyncStroke
import com.whiteboard2.sync.wire.DeviceRole
import com.whiteboard2.sync.wire.InternetSyncJson
import com.whiteboard2.sync.wire.WbOpPayload
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The network isn't started here: the messages of the tablet are given to the view model directly. */
class DesktopWhiteboardViewModelTest {
    @TempDir
    lateinit var root: Path

    /** The mirror of a tablet with a quiz and one problem in it. */
    private fun withMirror(): DesktopWhiteboardViewModel {
        val store = DesktopWhiteboardStore(root)
        val mirror = store.ensureMirrorDatabase("tab", "Pad")
        mirror.createNotebook("nb", "Analysis", "#000000")
        mirror.createNote("quiz", "nb", "Quiz 1", NoteType.QUIZ)
        mirror.createNote("plain", "nb", "Limits")
        mirror.applySourceOps(problemChanges(1, "p1", "quiz"))
        mirror.apply(WbOpPayload.SetActiveState(activeNotebookId = "nb", activeNoteId = "quiz"))
        mirror.close()
        store.local.close()
        return DesktopWhiteboardViewModel(root).apply { selectSource(NotebookSource.ANDROID) }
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
        assertFalse(vm.isActiveSourceReadOnly)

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
        val mirror = vm.store.device!!
        assertEquals(listOf(listOf("a"), listOf("b")), mirror.ink("p1"))
        assertEquals("quiz", mirror.manifest().activeNoteId)

        vm.selectNote("nb", "quiz")
        assertNull(vm.activeProblemId)
        assertEquals(listOf(listOf("c")), vm.shown())
        vm.commitStroke(0, stroke("mine"))
        assertEquals(listOf(listOf("c", "mine")), mirror.ink("quiz"))
    }

    @Test
    fun `beside a note are all its items and beside a problem only that one`() {
        val vm = withMirror()
        assertEquals(listOf("p1"), vm.items.map { it.id })
        vm.selectNote("nb", "plain")
        assertEquals(emptyList(), vm.items)
        vm.selectNote("nb", "quiz")
        vm.store.device!!.applySourceOps(problemChanges(2, "p2", "quiz"))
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
        assertEquals(1, vm.store.device!!.manifest().notebooks.size)
    }

    @Test
    fun `a mirror from the server is only read`() {
        withMirror().store.apply { device!!.close(); local.close() }
        val config = InternetSyncConfig(
            serverOrigin = "http://127.0.0.1:1", vaultId = "tab", deviceId = "d", deviceToken = "t", deviceName = "PC", role = DeviceRole.READER,
        )
        Files.writeString(root.resolve(InternetSyncClient.CONFIG_FILE_NAME), InternetSyncJson.encodeToString(InternetSyncConfig.serializer(), config))
        val vm = DesktopWhiteboardViewModel(root).apply { selectSource(NotebookSource.ANDROID) }
        vm.selectNote("nb", "plain")
        assertEquals("Analysis / Limits", vm.title)
        vm.commitStroke(0, stroke("mine"))
        vm.createNote("nb", "New", NoteType.NOTE)
        vm.deleteNote("nb", "plain")
        assertEquals("quiz", vm.store.device!!.manifest().activeNoteId, "looking around isn't a change")
        assertEquals(2, vm.store.device!!.manifest().notebooks.single().notes.size)
        assertEquals(listOf(emptyList()), vm.store.device!!.ink("plain"))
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
