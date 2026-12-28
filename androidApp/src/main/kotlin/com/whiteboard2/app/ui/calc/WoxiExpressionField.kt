package com.whiteboard2.app.ui.calc

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.whiteboard2.calc.EMPTY_BOX
import com.whiteboard2.calc.WoxiEdit

/**
 * Shows an expression with its caret and selection. It is no text field, because the keys of
 * [WoxiKeyboard] change the text and the Android keyboard must stay away.
 */
@Composable
internal fun WoxiExpressionField(edit: WoxiEdit, onPlaceCaret: (Int) -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val placeCaret by rememberUpdatedState(onPlaceCaret)
    Text(
        text = remember(edit.text, colors.primary) { withColoredBoxes(edit.text, SpanStyle(color = colors.primary)) },
        style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 17.sp, color = colors.onSurface),
        onTextLayout = { layout = it },
        modifier = modifier
            .fillMaxWidth()
            .pointerInput(Unit) {
                detectTapGestures { position -> layout?.let { placeCaret(it.getOffsetForPosition(position)) } }
            }
            .drawBehind {
                // The layout can still be that of the previous text.
                val shown = layout?.takeIf { it.layoutInput.text.text == edit.text } ?: return@drawBehind
                if (edit.start != edit.end) {
                    drawPath(shown.getPathForRange(edit.start, edit.end), colors.primary.copy(alpha = 0.3f))
                } else {
                    val caret = shown.getCursorRect(edit.start)
                    val x = caret.left.coerceIn(1.dp.toPx(), size.width - 1.dp.toPx())
                    drawLine(colors.primary, Offset(x, caret.top), Offset(x, caret.bottom), 2.dp.toPx())
                }
            },
    )
}

private fun withColoredBoxes(text: String, style: SpanStyle): AnnotatedString = buildAnnotatedString {
    append(text)
    text.forEachIndexed { i, c -> if (c == EMPTY_BOX) addStyle(style, i, i + 1) }
}
