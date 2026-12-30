package com.whiteboard2.app

import com.whiteboard2.app.data.AndroidWhiteboardStore
import com.whiteboard2.app.data.JdbcDatabase
import com.whiteboard2.app.data.line
import com.whiteboard2.app.ink.InkDocument
import com.whiteboard2.model.Item
import com.whiteboard2.model.ItemType
import com.whiteboard2.model.firstPageId
import com.whiteboard2.sync.wire.SourceOpEnvelope
import com.whiteboard2.sync.wire.SourceOpType
import com.whiteboard2.sync.wire.WbOpPayload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** A canvas that, like the real one, holds the last strokes back for a moment. */
class DocSwitcherTest {
    @get:Rule
    val folder = TemporaryFolder()
    private lateinit var store: AndroidWhiteboardStore

    private var document: InkDocument? = null
    private val wet = mutableListOf<Pair<String, String>>()

    /** While a document waits here, loading it takes long. */
    private val slow = mutableMapOf<String, CompletableDeferred<Unit>>()

    private val switcher = DocSwitcher(commitInk = ::commit) { docId ->
        store.document(docId)?.toInk().also { slow[docId]?.await() }
    }

    private val note = DocKey("nb", "note")
    private val other = DocKey("nb", "other")
    private val problem = DocKey("nb", "note", "p")

    @Before
    fun open() {
        store = AndroidWhiteboardStore(JdbcDatabase(folder.newFile("whiteboard.db")).apply { prepare() })
        store.createNotebook("Analysis", id = "nb", initialNoteId = "note")
        store.createNote("nb", "Other", id = "other")
        val item = Item("p", "note", ItemType.PROBLEM, "Title", "Body")
        store.applyHub(SourceOpEnvelope(1, "o", SourceOpType.CHANGE, "nb", createdAt = 1, change = WbOpPayload.UpsertItem(item)))
    }

    private fun write(id: String) {
        wet += document!!.pages.first().id to id
    }

    private fun commit() {
        wet.forEach { (pageId, id) -> store.addStrokes(pageId, listOf(line(id))) }
        wet.clear()
    }

    private fun take(): Boolean {
        val load = switcher.next.value ?: return false
        return switcher.take(load) {
            commit()
            document = it
        }
    }

    private fun ink(docId: String) = store.document(docId)!!.pages.flatMap { page -> page.strokes.map { it.id } }

    private fun CoroutineScope.start(block: suspend () -> Unit) = launch(start = CoroutineStart.UNDISPATCHED) { block() }

    @Test
    fun inkWrittenUntilTheLastMomentStaysWithItsOwnDocument() = runBlocking {
        switcher.open(note)
        assertTrue(take())
        assertEquals(firstPageId("note"), document!!.pages.single().id)
        write("before")
        slow["p"] = CompletableDeferred()
        val opening = start { switcher.open(problem) }
        write("while loading")
        slow.getValue("p").complete(Unit)
        opening.join()
        assertEquals(note, switcher.shown)
        write("while waiting for the canvas")
        assertTrue(take())
        assertEquals(problem, switcher.shown)
        write("on the problem")
        switcher.open(note)
        assertTrue(take())
        assertEquals(listOf("before", "while loading", "while waiting for the canvas"), ink("note"))
        assertEquals(listOf("on the problem"), ink("p"))
        assertEquals(ink("note"), document!!.pages.flatMap { page -> page.strokes.map { it.id } })
    }

    @Test
    fun aSlowLoadDoesNotReplaceWhatWasOpenedLater() = runBlocking {
        switcher.open(note)
        take()
        slow["p"] = CompletableDeferred()
        val first = start { switcher.open(problem) }
        switcher.open(other)
        slow.getValue("p").complete(Unit)
        first.join()
        assertEquals("other", switcher.next.value!!.key.docId)
        assertTrue(take())
        assertEquals(other, switcher.shown)
    }

    @Test
    fun goingBackBeforeTheLoadKeepsTheCanvasAsItIs() = runBlocking {
        switcher.open(note)
        take()
        switcher.open(problem)
        val stale = switcher.next.value!!
        write("newer than any load")
        switcher.open(note)
        assertNull(switcher.next.value)
        assertFalse(switcher.take(stale) { error("the canvas must not change") })
        assertEquals(note, switcher.shown)
        assertEquals(listOf("newer than any load"), ink("note"))
    }

    @Test
    fun aNewCanvasGetsTheNewestInk() = runBlocking {
        switcher.open(note)
        take()
        write("a")
        commit()
        switcher.canvasClosed()
        document = null
        switcher.reload()
        assertTrue(take())
        assertEquals(listOf("a"), document!!.pages.flatMap { page -> page.strokes.map { it.id } })
        switcher.reload()
        assertNull("a load can be older than the canvas", switcher.next.value)
    }

    @Test
    fun aProblemThatIsGoneLeavesTheCanvasAlone() = runBlocking {
        switcher.open(note)
        take()
        assertFalse(switcher.open(DocKey("nb", "note", "gone")))
        assertEquals(note, switcher.wanted)
        assertEquals(note, switcher.shown)
    }
}
