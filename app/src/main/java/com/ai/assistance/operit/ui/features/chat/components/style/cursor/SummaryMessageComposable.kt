package com.ai.assistance.operit.ui.features.chat.components.style.cursor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.features.chat.components.SummaryDetailsSheet

/**
 * A composable function for rendering memory summarization messages as a compact divider. This
 * displays a slim divider with a summary indicator, which opens the summary's details when clicked.
 */
@Composable
fun SummaryMessageComposable(
    message: ChatMessage,
    backgroundColor: Color,
    textColor: Color,
    // Null when the transcript is read-only: the summary can be read but not removed.
    onDelete: (() -> Unit)?,
    enableDialog: Boolean = true,  // 新增参数：是否启用弹窗功能，默认启用
    onEdit: ((ChatMessage) -> Unit)? = null
) {
    val context = LocalContext.current
    var showDetails by remember { mutableStateOf(false) }

    // 创建一个不占空间的分隔符
    Box(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            modifier =
                Modifier.fillMaxWidth()
                    .clickable(enabled = enableDialog) {
                        // 仅在启用弹窗时才允许点击
                        if (enableDialog) showDetails = true
                    }
                    .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                thickness = 1.dp
            )

            Box(
                modifier =
                    Modifier.background(
                        color =
                            MaterialTheme.colorScheme.primary
                                .copy(alpha = 0.1f),
                        shape = RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 8.dp, vertical = 2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Info,
                        contentDescription = context.getString(R.string.history_dialog_summary),
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                    Text(
                        text = context.getString(R.string.history_dialog_summary),
                        color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium
                    )
                }
            }

            HorizontalDivider(
                modifier = Modifier.weight(1f),
                color = MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                thickness = 1.dp
            )
        }
    }

    if (showDetails && enableDialog) {
        SummaryDetailsSheet(
            message = message,
            onDismiss = { showDetails = false },
            onEdit = onEdit?.let { edit -> { showDetails = false; edit(message) } },
            onDelete = onDelete?.let { delete -> { showDetails = false; delete() } },
        )
    }
}
