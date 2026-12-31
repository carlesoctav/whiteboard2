package com.whiteboard2.desktop.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import com.whiteboard2.ui.items.ItemPage
import javafx.application.Platform
import javafx.concurrent.Worker
import javafx.embed.swing.JFXPanel
import javafx.embed.swing.SwingFXUtils
import javafx.scene.Scene
import javafx.scene.input.KeyCode
import javafx.scene.input.KeyEvent
import javafx.scene.paint.Color
import javafx.scene.text.Font
import javafx.scene.web.WebView
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.events.EventTarget
import java.awt.Graphics
import javax.swing.SwingUtilities

/** A key that the page has the focus for, but that belongs to the panel. */
enum class PanelKey { ITEMS, BOOK, FULL, CLOSE, PREVIOUS, NEXT }

/** A script that keeps the page busy this long never ends, or might as well not. */
private const val LONGEST_SILENCE_S = 5

/**
 * The one web view, see [ItemPage]. JavaFX has its own thread, on which the scripts of the page run too, so a script
 * that never ends stops this but not the rest of the app. All functions are for the Swing thread.
 */
class ItemBrowser {
    val component: JFXPanel = object : JFXPanel() {
        /** Until JavaFX has started, which takes a second, it draws nothing, and that is a white flash. */
        override fun paintComponent(g: Graphics) {
            g.color = background
            g.fillRect(0, 0, width, height)
            super.paintComponent(g)
        }
    }
    var onStatementClicked: () -> Unit = {}
    var onKey: (PanelKey) -> Unit = {}

    /** What the AI wrote for the explanation whose script doesn't end. Nothing else can be shown while it runs. */
    var stuckBody by mutableStateOf<String?>(null)
        private set

    private var shown: Pair<ItemPage, Int>? = null

    // Only for the thread of JavaFX.
    private lateinit var web: WebView
    private var loaded = ""
    private var isLoading = false
    private var loadedId = ""
    private var scrollBackTo = 0

    private val watch = AnswerWatch(LONGEST_SILENCE_S)

    init {
        started = true
        // In a Swing window, JavaFX draws the text of a page for flat screens as nothing at all.
        System.setProperty("prism.lcdtext", "false")
        Platform.setImplicitExit(false)
        Platform.runLater {
            FONTS.forEach { name -> checkNotNull(Font.loadFont(ItemBrowser::class.java.getResourceAsStream(name), 12.0)) { "$name can't be read" } }
            web = WebView().apply {
                isContextMenuEnabled = false
                engine.setCreatePopupHandler { null }
                engine.loadWorker.stateProperty().addListener { _, _, state -> onState(state) }
            }
            component.scene = Scene(web).apply { addEventFilter(KeyEvent.KEY_PRESSED, ::onKeyPressed) }
        }
    }

    /** [background] as 0xRRGGBB, for the moment before the page is there. */
    fun show(page: ItemPage, background: Int) {
        if (shown == page to background || stuckBody != null) return
        shown = page to background
        component.background = java.awt.Color(background)
        val html = page.forDesktop()
        Platform.runLater {
            val fill = Color.rgb(background shr 16 and 0xFF, background shr 8 and 0xFF, background and 0xFF)
            web.scene.fill = fill
            web.pageFill = fill
            scrollBackTo = if (loadedId == page.itemId) script("window.scrollY").toString().toDoubleOrNull()?.toInt() ?: 0 else 0
            loadedId = page.itemId
            loaded = html
            load()
        }
    }

    private fun load() {
        isLoading = true
        web.engine.loadContent(loaded)
    }

    private fun onState(state: Worker.State) {
        when (state) {
            // A page of its own that a script or a link asks for.
            Worker.State.SCHEDULED -> if (!isLoading) Platform.runLater {
                web.engine.loadWorker.cancel()
                load()
            }
            Worker.State.SUCCEEDED -> {
                isLoading = false
                val document = web.engine.document ?: return
                (document as EventTarget).addEventListener("click", { event ->
                    val link = generateSequence(event.target as? Node) { it.parentNode }.filterIsInstance<Element>().firstOrNull { it.tagName.equals("a", ignoreCase = true) }
                    if (link != null) {
                        event.preventDefault()
                        if (link.getAttribute("class") == "statement") SwingUtilities.invokeLater { onStatementClicked() }
                    }
                }, true)
                if (scrollBackTo > 0) script("window.scrollTo(0, $scrollBackTo)")
            }
            else -> Unit
        }
    }

    private fun script(text: String): Any? = runCatching { web.engine.executeScript(text) }.getOrNull()

    private fun onKeyPressed(event: KeyEvent) {
        if (event.isControlDown || event.isAltDown || event.isMetaDown || event.isShiftDown) return
        val runsScripts = shown?.first?.runsScripts == true
        val key = when (event.code) {
            KeyCode.ESCAPE -> PanelKey.CLOSE
            KeyCode.Q -> PanelKey.ITEMS
            KeyCode.B -> PanelKey.BOOK
            KeyCode.F -> PanelKey.FULL
            // A game may want the arrows.
            KeyCode.LEFT -> PanelKey.PREVIOUS.takeIf { !runsScripts }
            KeyCode.RIGHT -> PanelKey.NEXT.takeIf { !runsScripts }
            else -> null
        } ?: return
        if (key != PanelKey.CLOSE && script("/^(INPUT|TEXTAREA|SELECT)$/.test(document.activeElement?.tagName)") == true) return
        event.consume()
        SwingUtilities.invokeLater { onKey(key) }
    }

    /** Call it every second while an explanation is on the screen. */
    fun checkAnswers() {
        val page = shown?.first ?: return
        if (stuckBody != null || !page.runsScripts) return
        val isStuck = watch.tick {
            Platform.runLater {
                watch.answered()
                SwingUtilities.invokeLater { stuckBody = null }
            }
        }
        if (isStuck) stuckBody = page.body
    }

    /** What the page looks like now. [onReady] isn't called when the page doesn't answer. */
    fun takePicture(onReady: (ImageBitmap) -> Unit) = Platform.runLater {
        if (web.width < 1 || web.height < 1) return@runLater
        val picture = SwingFXUtils.fromFXImage(web.snapshot(null, null), null).toComposeImageBitmap()
        SwingUtilities.invokeLater { onReady(picture) }
    }

    companion object {
        private val FONTS = listOf("/items/fonts/NewCMMath-Regular.otf", "/items/fonts/NewCMMath-Bold.otf", "/fonts/2SigmaMathLetters.otf")

        /** The thread of JavaFX keeps the app running, so the app must end itself. */
        @Volatile
        var started = false
            private set
    }
}
