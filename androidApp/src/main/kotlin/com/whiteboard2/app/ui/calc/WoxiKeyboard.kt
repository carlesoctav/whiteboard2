package com.whiteboard2.app.ui.calc

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whiteboard2.app.calc.WoxiLanguageServer
import com.whiteboard2.calc.EMPTY_BOX
import com.whiteboard2.calc.WoxiCall
import com.whiteboard2.calc.WoxiEdit
import com.whiteboard2.calc.WoxiForm
import com.whiteboard2.calc.WoxiFunctionHelp
import com.whiteboard2.calc.WoxiOption
import com.whiteboard2.calc.rankSuggestions
import com.whiteboard2.calc.setOption
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val QUICK_FUNCTIONS = listOf(
    "Integrate", "D", "Limit", "Sum", "Solve", "DSolve", "Simplify", "Expand", "Factor", "N", "Series", "Table", "Det", "Inverse",
)
private const val MATRIX = "{{$EMPTY_BOX, $EMPTY_BOX}, {$EMPTY_BOX, $EMPTY_BOX}}"
private const val MIN_WORD_LENGTH = 2
private const val MAX_SUGGESTIONS = 30
private const val REPEAT_DELAY_MS = 400L
private const val REPEAT_INTERVAL_MS = 50L

/** A function around the caret, and what Woxi knows about it. */
private data class KnownCall(val call: WoxiCall, val help: WoxiFunctionHelp)

/**
 * A keyboard for Woxi expressions. While a name is typed it suggests functions, and inside a function it
 * shows the parameters. Tapping a parameter goes to its value, which the keys then change.
 */
@Composable
internal fun WoxiKeyboard(
    editor: WoxiEditorState,
    ownNames: Collection<String>,
    languageServer: WoxiLanguageServer,
    onRun: () -> Unit,
    onNextCell: () -> Unit,
    onSwitchToPen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scope = rememberCoroutineScope()
    val edit = editor.edit
    var suggestions by remember { mutableStateOf(emptyList<String>()) }
    var calls by remember { mutableStateOf(emptyList<KnownCall>()) }
    var showOptions by remember { mutableStateOf(false) }

    LaunchedEffect(edit.word, ownNames) {
        val word = edit.word
        suggestions = if (word.length < MIN_WORD_LENGTH) {
            emptyList()
        } else {
            rankSuggestions(word, languageServer.complete(word), ownNames).take(MAX_SUGGESTIONS)
        }
    }
    LaunchedEffect(edit) {
        calls = WoxiCall.around(edit.text, edit.end).mapNotNull { call ->
            languageServer.help(call.name)?.takeIf { it.forms.any { form -> form.params.isNotEmpty() } }?.let { KnownCall(call, it) }
        }
        if (calls.isEmpty()) showOptions = false
    }

    fun insertFunction(name: String) {
        scope.launch {
            val form = languageServer.help(name)?.forms?.firstOrNull()
            editor.update(if (name in ownNames && form == null) editor.edit.completeName(name) else editor.edit.complete(name, form))
        }
    }

    Column(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ChipRow(Modifier.weight(1f)) {
                if (suggestions.isNotEmpty()) {
                    suggestions.forEachIndexed { i, name -> Chip(name, selected = i == 0) { insertFunction(name) } }
                } else {
                    for (name in QUICK_FUNCTIONS) Chip(name) { insertFunction(name) }
                    Chip("Matrix") { editor.update(editor.edit.insert(MATRIX)) }
                }
            }
            Chip("✎ Pen", onClick = onSwitchToPen)
            Chip("+ Cell", onClick = onNextCell)
            Chip("▶ Run", selected = true) {
                // An empty box would only give an error, so go there first.
                if (EMPTY_BOX in editor.edit.text) editor.update(editor.edit.next()) else onRun()
            }
        }

        // Shown calls can be those of the previous text for a moment.
        val shown = calls.filter { it.call in WoxiCall.around(edit.text, edit.end) }
        ParameterPanel(
            editor = editor,
            calls = shown,
            showOptions = showOptions,
            onToggleOptions = { showOptions = !showOptions },
        )

        val innermost = shown.lastOrNull()
        if (showOptions && innermost != null) {
            OptionKeys(innermost.help, Modifier.weight(1f)) { option ->
                editor.update(editor.edit.setOption(innermost.call, option))
                showOptions = false
            }
        } else {
            Keys(onEdit = { change -> editor.update(editor.edit.change()) }, modifier = Modifier.weight(1f))
        }
    }
}

private fun WoxiEdit.completeName(name: String) = WoxiEdit(text, start - word.length, end).insert(name)

@Composable
private fun ParameterPanel(
    editor: WoxiEditorState,
    calls: List<KnownCall>,
    showOptions: Boolean,
    onToggleOptions: () -> Unit,
) {
    val edit = editor.edit
    val current = calls.lastOrNull()
    // The height stays the same with and without a function, so that the keys do not move while typing.
    Column(Modifier.fillMaxWidth().height(92.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (current == null) {
            Text(
                text = "Type a function name, or pick one above. Its parameters appear here.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(8.dp),
            )
            return@Column
        }
        val (call, help) = current
        val form = WoxiForm.bestFor(edit.text, call, help.forms)
        ChipRow {
            for ((i, outer) in calls.withIndex()) {
                if (i > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Chip(outer.call.name, selected = outer === current) { editor.update(WoxiEdit(edit.text, outer.call.close)) }
            }
            Spacer(Modifier.width(10.dp))
            if (help.forms.size > 1) {
                for (other in help.forms) {
                    Chip("[${other.label}]", selected = other == form) {
                        editor.update((form ?: other).switchTo(other, edit, call))
                    }
                }
            }
            if (help.options.isNotEmpty()) {
                Chip(if (showOptions) "◀ Keys" else "Options (${help.options.size})", selected = showOptions, onClick = onToggleOptions)
            }
        }
        ChipRow {
            for (slot in form?.slots(edit.text, call).orEmpty()) {
                val value = slot.value ?: continue
                SlotKey(
                    name = slot.name,
                    value = edit.text.substring(value.start, value.end).ifEmpty { EMPTY_BOX.toString() },
                    selected = edit.start >= value.start && edit.end <= value.end,
                    onClick = { editor.update(edit.goTo(value)) },
                )
            }
        }
    }
}

@Composable
private fun SlotKey(name: String, value: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) colors.primaryContainer else colors.surfaceContainerHighest,
        border = BorderStroke(if (selected) 2.dp else 1.dp, if (selected) colors.primary else colors.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(name, fontSize = 11.sp, lineHeight = 13.sp, color = colors.onSurfaceVariant)
            Text(
                text = if (value.length > 24) value.take(23) + "…" else value,
                fontFamily = FontFamily.Monospace,
                fontSize = 16.sp,
                lineHeight = 20.sp,
                maxLines = 1,
                color = if (value == EMPTY_BOX.toString()) colors.primary else colors.onSurface,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OptionKeys(help: WoxiFunctionHelp, modifier: Modifier, onSelect: (WoxiOption) -> Unit) {
    FlowRow(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for (option in help.options) Chip("${option.name} → ${option.default}") { onSelect(option) }
    }
}

@Composable
private fun Keys(onEdit: (WoxiEdit.() -> WoxiEdit) -> Unit, modifier: Modifier) {
    var shift by remember { mutableStateOf(false) }

    @Composable
    fun RowScope.char(c: Char, weight: Float = 1f) = Key(c.toString(), weight) { onEdit { type(c) } }

    @Composable
    fun RowScope.text(label: String, text: String = label, weight: Float = 1f) = Key(label, weight) { onEdit { insert(text) } }

    @Composable
    fun RowScope.letters(letters: String) {
        for (letter in letters) {
            val c = if (shift) letter.uppercaseChar() else letter
            Key(c.toString()) {
                onEdit { type(c) }
                shift = false
            }
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        KeyRow {
            text("π", "Pi")
            text("∞", "Infinity")
            text("e", "E")
            text("i", "I")
            text("√", "Sqrt[$EMPTY_BOX]")
            text("x²", "^2")
            text("==", " == ")
            text("->", " -> ")
            text(":=", " := ")
            for (c in "<>!_;\"") char(c)
        }
        KeyRow {
            letters("qwertyuiop")
            Gap()
            for (c in "789/^") char(c)
        }
        KeyRow {
            letters("asdfghjkl")
            char('\'')
            Gap()
            for (c in "456*(") char(c)
        }
        KeyRow {
            Key("⇧", highlighted = shift) { shift = !shift }
            letters("zxcvbnm")
            Key("⌫", weight = 2f, repeats = true) { onEdit { backspace() } }
            Gap()
            for (c in "123-)") char(c)
        }
        KeyRow {
            for (c in "[]{}") char(c)
            Key("space", weight = 2f) { onEdit { type(' ') } }
            Key("◀", repeats = true) { onEdit { moveLeft() } }
            Key("▶", repeats = true) { onEdit { moveRight() } }
            Key("Next $EMPTY_BOX", weight = 2f, highlighted = true) { onEdit { next() } }
            Gap()
            for (c in "0.,+=") char(c)
        }
    }
}

@Composable
private fun ColumnScope.KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().weight(1f),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        content = content,
    )
}

/** Between the letters and the numbers. */
@Composable
private fun RowScope.Gap() = Spacer(Modifier.weight(0.25f))

/** Acts when the finger comes down, so that fast typing loses nothing. */
@Composable
private fun RowScope.Key(
    label: String,
    weight: Float = 1f,
    highlighted: Boolean = false,
    repeats: Boolean = false,
    onPress: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val press by rememberUpdatedState(onPress)
    val scope = rememberCoroutineScope()
    var isDown by remember { mutableStateOf(false) }
    val background: Color = when {
        isDown -> colors.primary.copy(alpha = 0.45f)
        highlighted -> colors.primaryContainer
        else -> colors.surfaceContainerHighest
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .weight(weight)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(background)
            .pointerInput(repeats) {
                awaitEachGesture {
                    awaitFirstDown().consume()
                    isDown = true
                    press()
                    val repeating: Job? = if (!repeats) null else scope.launch {
                        delay(REPEAT_DELAY_MS)
                        while (true) {
                            press()
                            delay(REPEAT_INTERVAL_MS)
                        }
                    }
                    try {
                        waitForUpOrCancellation()
                    } finally {
                        repeating?.cancel()
                        isDown = false
                    }
                }
            },
    ) {
        Text(
            text = label,
            fontSize = if (label.length > 2) 14.sp else 19.sp,
            maxLines = 1,
            overflow = TextOverflow.Clip,
            color = if (highlighted) colors.onPrimaryContainer else colors.onSurface,
        )
    }
}

@Composable
private fun ChipRow(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = modifier.horizontalScroll(rememberScrollState()),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        content = content,
    )
}

@Composable
private fun Chip(label: String, selected: Boolean = false, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) colors.primaryContainer else colors.surfaceContainerHighest)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
            color = if (selected) colors.onPrimaryContainer else colors.onSurface,
        )
    }
}
