package com.ai.assistance.operit.ui.features.settings.sections

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.defaultCompactAtK
import com.ai.assistance.operit.ui.common.input.bringIntoViewOnImeFocus
import com.ai.assistance.operit.ui.features.chat.util.formatContextK
import com.ai.assistance.operit.ui.features.chat.util.parseContextK

/**
 * Where one model's chats compact on their own. [compactAtK] is what the user set, in K; null
 * leaves it to the model's default, or to the chat's budget when it has none.
 */
@Composable
internal fun ModelCompactEditor(
    modelName: String,
    compactAtK: Float?,
    onChange: (Float?) -> Unit,
) {
    var editing by remember(modelName) { mutableStateOf(false) }
    val default = remember(modelName) { defaultCompactAtK(modelName)?.let(::formatContextK) }
    val automatic = stringResource(R.string.model_compact_auto)
    SettingsSelectorRow(
        title = stringResource(R.string.model_compact_title),
        subtitle = stringResource(R.string.model_compact_desc),
        value = compactAtK?.let { formatContextK(it) + "K" }
            ?: default?.let { stringResource(R.string.model_compact_default, it) }
            ?: automatic,
        onClick = { editing = true },
    )
    if (editing) {
        var text by remember(modelName) { mutableStateOf(compactAtK?.let(::formatContextK).orEmpty()) }
        // The field already shows "K", so a typed one is optional.
        val typed = parseContextK(text.trim().removeSuffix("K").removeSuffix("k") + "K")
        val invalid = text.isNotBlank() && typed == null
        AlertDialog(
            onDismissRequest = { editing = false },
            title = { Text(stringResource(R.string.model_compact_title)) },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        if (default != null) stringResource(R.string.model_compact_hint_default, default)
                        else stringResource(R.string.model_compact_hint_auto)
                    )
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        label = { Text(stringResource(R.string.model_compact_title)) },
                        suffix = { Text("K") },
                        placeholder = { Text(default ?: automatic) },
                        isError = invalid,
                        supportingText = if (invalid) ({ Text(stringResource(R.string.model_compact_invalid)) }) else null,
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth().bringIntoViewOnImeFocus(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = !invalid,
                    onClick = {
                        onChange(typed)
                        editing = false
                    },
                ) { Text(stringResource(R.string.confirm_action)) }
            },
            dismissButton = {
                TextButton(onClick = { editing = false }) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}
