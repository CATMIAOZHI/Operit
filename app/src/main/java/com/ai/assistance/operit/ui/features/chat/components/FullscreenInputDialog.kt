package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.ui.features.orbit.OrbitAwareDialog
import androidx.compose.ui.window.DialogProperties
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.AcceptPastedAttachments
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.AddingAttachmentBar
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ComposerPredictionTextField
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.rememberComposerPredictionTransformation
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.rememberMentionVisualTransformation

@Composable
fun FullscreenInputDialog(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    composerPrediction: String? = null,
    onAcceptPrediction: (String) -> TextFieldValue? = { null },
    /** Takes pictures and files pasted into the editor as attachments; null leaves it text only. */
    onAttach: ((String) -> Unit)? = null,
    /** The chat being written, so a paste that finishes after a switch is dropped. */
    chatId: () -> String? = { null },
) {
    val mentionVisualTransformation =
        rememberMentionVisualTransformation(MaterialTheme.typography.bodyLarge)
    var editorValue by remember(value) { mutableStateOf(value) }
    val composerTransformation = rememberComposerPredictionTransformation(
        editorValue, composerPrediction,
        mentionVisualTransformation,
    )

    fun finishEditing() {
        onValueChange(editorValue)
        onDismiss()
    }

    OrbitAwareDialog(
        onDismissRequest = { finishEditing() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .systemBarsPadding()
                    .imePadding()
            ) {
                // Header
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    IconButton(onClick = { finishEditing() }) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.close)
                        )
                    }

                    Text(
                        text = stringResource(R.string.chat_fullscreen_input),
                        style = MaterialTheme.typography.titleMedium
                    )

                    IconButton(
                        onClick = {
                            onValueChange(editorValue)
                            onConfirm()
                        }
                    ) {
                        Icon(
                            imageVector = Icons.Default.Check,
                            contentDescription = stringResource(R.string.save)
                        )
                    }
                }

                HorizontalDivider()

                // This editor covers the chat, where a file still coming in would show.
                if (onAttach != null) AddingAttachmentBar(chatId(), Modifier.padding(horizontal = 16.dp, vertical = 4.dp))

                // Input Area
                AcceptPastedAttachments(
                    enabled = onAttach != null,
                    chatId = chatId,
                    onAttach = { onAttach?.invoke(it) },
                ) { pasteModifier ->
                ComposerPredictionTextField(
                    value = editorValue,
                    prediction = composerPrediction,
                    outlined = false,
                    onAcceptPrediction = { expected ->
                        val adopted = onAcceptPrediction(expected)
                        if (adopted != null) editorValue = adopted
                        adopted != null
                    },
                    // A long paste stays text here: this editor is for long text, and covers the
                    // chat where an attachment would show.
                    onValueChange = {
                        editorValue = it
                        // Keep the shared draft current for prediction validation and speech input.
                        onValueChange(it)
                    },
                    visualTransformation = composerTransformation,
                    modifier = Modifier
                        .fillMaxSize()
                        .weight(1f)
                        .then(pasteModifier),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        disabledContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent
                    ),
                    textStyle = MaterialTheme.typography.bodyLarge
                )
                }
            }
        }
    }
}
