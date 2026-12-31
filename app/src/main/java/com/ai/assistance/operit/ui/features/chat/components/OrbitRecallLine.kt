package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.features.orbit.OrbitRecall

/** Taking back the user's messages of the Orbit chat [chatId], and editing one taken back again. */
internal class OrbitRecallActions(
    val chatId: String,
    val recall: (ChatMessage) -> Unit,
    val editAgain: (Long) -> Unit,
)

/** Set where the user talks with Orbit; null everywhere else, where nothing can be taken back. */
internal val LocalOrbitRecall = compositionLocalOf<OrbitRecallActions?> { null }

/** The line in the place of a message taken back. While its words are still known they can be edited again. */
@Composable
internal fun OrbitRecallLine(message: ChatMessage, canEdit: Boolean = true) {
    val actions = LocalOrbitRecall.current?.takeIf { canEdit }
    val recalled by OrbitRecall.recalled.collectAsState()
    val known = actions != null && recalled[actions.chatId].orEmpty().any { it.timestamp == message.timestamp }
    Row(
        // As high with the button as without: several taken back in a row stay close together.
        Modifier.fillMaxWidth().padding(vertical = ORBIT_BUBBLE_EDGE).heightIn(min = 20.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.orbit_recalled_message),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (known) Text(
            stringResource(R.string.orbit_recall_edit_again),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.clip(RoundedCornerShape(12.dp))
                // A touch a little above or below it still counts, without the line taking that room.
                .clickable(role = Role.Button) { actions?.editAgain?.invoke(message.timestamp) }
                .padding(horizontal = 10.dp, vertical = 1.dp),
        )
    }
}
