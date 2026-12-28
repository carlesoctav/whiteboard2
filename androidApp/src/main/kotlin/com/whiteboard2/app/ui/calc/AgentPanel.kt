package com.whiteboard2.app.ui.calc

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.whiteboard2.app.agent.AgentApproval
import com.whiteboard2.app.agent.AgentMessage
import com.whiteboard2.app.agent.AgentRole
import com.whiteboard2.app.agent.AgentStatus
import com.whiteboard2.app.agent.AgentUiState

/** What the user can do in [AgentPanel]. */
class AgentActions(
    val open: () -> Unit,
    val install: () -> Unit,
    val signIn: () -> Unit,
    val submitCode: (String) -> Unit,
    val cancelSignIn: () -> Unit,
    val send: (String) -> Unit,
    val interrupt: () -> Unit,
    val answerApproval: (Boolean) -> Unit,
)

@Composable
internal fun AgentPanel(state: AgentUiState, actions: AgentActions, onClose: () -> Unit, modifier: Modifier = Modifier) {
    LaunchedEffect(Unit) { actions.open() }
    Column(
        modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainer).padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "agy" + when (state.status) {
                    AgentStatus.Starting -> " · starting…"
                    AgentStatus.Working -> if (state.approval == null) " · working…" else " · waiting for you"
                    else -> ""
                },
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f),
            )
            if (state.status == AgentStatus.Working) TextButton(onClick = actions.interrupt) { Text("Stop") }
            TextButton(onClick = onClose) { Text("Close") }
        }
        Messages(state.messages, Modifier.weight(1f))
        state.approval?.let { Approval(it, actions.answerApproval) }
        when (val status = state.status) {
            AgentStatus.NotSupported -> Hint("This build of the app has no agent libraries. Run scripts/build-agent-libs.sh.")
            AgentStatus.NotInstalled -> {
                Hint(
                    "agy is Google's AI agent. It runs on this tablet, and its AI model on Google's servers: your " +
                        "questions and the Calc cells it reads are sent to Google. It cannot open your notes or files.",
                )
                Button(onClick = actions.install) { Text("Download agy (121 MB)") }
            }
            is AgentStatus.Installing -> {
                Hint("Downloading agy… ${(status.progress * 100).toInt()} %")
                LinearProgressIndicator(progress = { status.progress }, modifier = Modifier.fillMaxWidth())
            }
            AgentStatus.SignedOut -> Button(onClick = actions.signIn) { Text("Sign in with Google") }
            is AgentStatus.SigningIn -> SignIn(status, actions)
            AgentStatus.Stopped, AgentStatus.Starting, AgentStatus.Ready, AgentStatus.Working ->
                Question(canSend = status == AgentStatus.Ready || status == AgentStatus.Stopped, onSend = actions.send)
        }
    }
}

@Composable
private fun Hint(text: String) =
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Messages(messages: List<AgentMessage>, modifier: Modifier) {
    val list = rememberLazyListState()
    LaunchedEffect(messages) { if (messages.isNotEmpty()) list.scrollToItem(messages.lastIndex, Int.MAX_VALUE) }
    val colors = MaterialTheme.colorScheme
    LazyColumn(modifier.fillMaxWidth(), list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        items(messages) { message ->
            val isUser = message.role == AgentRole.USER
            Box(Modifier.fillMaxWidth(), if (isUser) Alignment.CenterEnd else Alignment.CenterStart) {
                if (message.role == AgentRole.TOOL) {
                    Text("⚙ ${message.text}", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                    return@Box
                }
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = when (message.role) {
                        AgentRole.USER -> colors.primaryContainer
                        AgentRole.ERROR -> colors.errorContainer
                        else -> colors.surfaceContainerHighest
                    },
                    modifier = Modifier.widthIn(max = 560.dp),
                ) {
                    SelectionContainer { Text(message.text.trimEnd(), Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) }
                }
            }
        }
    }
}

@Composable
private fun Approval(approval: AgentApproval, onAnswer: (Boolean) -> Unit) {
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
        Row(Modifier.fillMaxWidth().padding(12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(approval.question, style = MaterialTheme.typography.titleSmall)
                Text(approval.detail, fontFamily = FontFamily.Monospace, maxLines = 6)
            }
            OutlinedButton(onClick = { onAnswer(false) }) { Text("Deny") }
            Button(onClick = { onAnswer(true) }) { Text("Allow") }
        }
    }
}

@Composable
private fun ColumnScope.SignIn(status: AgentStatus.SigningIn, actions: AgentActions) {
    val browser = LocalUriHandler.current
    var code by remember { mutableStateOf("") }
    val url = status.url
    if (url == null || status.isChecking) {
        Hint(if (status.isChecking) "Checking the code…" else "Preparing the sign-in…")
    } else {
        Hint("1. Open the page and sign in.   2. Copy the code it shows.   3. Paste the code here.")
        OutlinedTextField(code, { code = it }, Modifier.fillMaxWidth(), label = { Text("Code") }, singleLine = true)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (url != null && !status.isChecking) {
            OutlinedButton(onClick = { browser.openUri(url) }) { Text("Open Google") }
            Button(onClick = { actions.submitCode(code) }, enabled = code.isNotBlank()) { Text("Sign in") }
        }
        TextButton(onClick = actions.cancelSignIn) { Text("Cancel") }
    }
}

@Composable
private fun Question(canSend: Boolean, onSend: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var speechError by remember { mutableStateOf<String?>(null) }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val heard = result.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (result.resultCode == Activity.RESULT_OK && heard != null) text = "$text $heard".trim()
    }
    fun send() {
        if (!canSend || text.isBlank()) return
        onSend(text)
        text = ""
    }
    speechError?.let { Hint(it) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = { Text("Ask about your math") },
            maxLines = 3,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
            keyboardActions = KeyboardActions(onSend = { send() }),
            modifier = Modifier.weight(1f),
        )
        IconButton(
            onClick = {
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                    .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                speechError = try {
                    speech.launch(intent)
                    null
                } catch (_: ActivityNotFoundException) {
                    "This tablet has no speech recognition app"
                }
            },
        ) { Icon(Icons.Rounded.Mic, contentDescription = "Speak") }
        Button(onClick = ::send, enabled = canSend && text.isNotBlank()) { Text("Send") }
    }
}
