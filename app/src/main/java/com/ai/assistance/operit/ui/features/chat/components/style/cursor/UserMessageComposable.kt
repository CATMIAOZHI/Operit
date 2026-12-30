package com.ai.assistance.operit.ui.features.chat.components.style.cursor

import android.graphics.Bitmap
import android.util.Base64
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ScreenshotMonitor
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.automirrored.filled.Reply
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitQuoteOpener
import com.ai.assistance.operit.ui.features.chat.components.OrbitQuoted
import com.ai.assistance.operit.ui.features.chat.components.QuoteOpens
import com.ai.assistance.operit.ui.features.chat.components.opensQuote
import com.ai.assistance.operit.ui.features.chat.components.attachments.AttachmentViewerDialog
import com.ai.assistance.operit.ui.features.chat.components.attachments.ChatAttachment
import com.ai.assistance.operit.ui.features.chat.components.style.common.HiddenUserMessagePlaceholderContent
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser
import com.ai.assistance.operit.ui.theme.isLiquidGlassSupported
import com.ai.assistance.operit.ui.theme.isWaterGlassSupported
import com.ai.assistance.operit.ui.theme.liquidGlass
import com.ai.assistance.operit.ui.theme.waterGlass
import com.ai.assistance.operit.util.ChatImageBitmapCache
import com.ai.assistance.operit.util.ImageBitmapLimiter
import com.ai.assistance.operit.util.ImagePoolManager
import com.ai.assistance.operit.util.ChatMarkupRegex
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A composable function for rendering user messages in a Cursor IDE style. Supports text selection
 * and copy on long press.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun UserMessageComposable(
    message: ChatMessage,
    backgroundColor: Color,
    textColor: Color,
    enableLiquidGlass: Boolean = false,
    enableWaterGlass: Boolean = false,
    enableDialogs: Boolean = true,
) {
    val context = LocalContext.current
    val clipboardManager = LocalClipboardManager.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val isHiddenPlaceholder =
        message.sender == "user" &&
            message.displayMode == ChatMessageDisplayMode.HIDDEN_PLACEHOLDER

    // 添加状态控制内容预览
    val showContentPreview = remember { mutableStateOf(false) }
    val selectedChatAttachment = remember { mutableStateOf<ChatAttachment?>(null) }

    // 添加状态控制图片预览
    val showImagePreview = remember { mutableStateOf(false) }
    val selectedImageBitmap = remember { mutableStateOf<Bitmap?>(null) }

    // Parse message content to separate text and attachments
    val parsedState =
        remember(message.content, isHiddenPlaceholder) {
            mutableStateOf(if (isHiddenPlaceholder) {
                MessageParseResult(processedText = "", trailingAttachments = emptyList())
            } else {
                parseMessageContent(context, message.content).let { parsed ->
                    // Pictures already decoded show at once.
                    parsed.copy(imageLinks = parsed.imageLinks.map { image ->
                        ChatImageBitmapCache.get(image.id)?.let { image.copy(bitmap = it, loading = false) } ?: image
                    })
                }
            })
        }
    LaunchedEffect(parsedState) {
        val initial = parsedState.value
        if (initial.imageLinks.any { it.loading }) {
            val loaded = withContext(Dispatchers.IO) {
                initial.imageLinks.map { image ->
                    if (!image.loading) image
                    else image.copy(bitmap = ChatImageBitmapCache.load(image.id, image.sourcePath), loading = false)
                }
            }
            parsedState.value = initial.copy(imageLinks = loaded)
        }
    }
    val parseResult = parsedState.value
    // A chat picture waits for these pictures too.
    com.ai.assistance.operit.ui.common.markdown.MarkdownSnapshotWork(parseResult.imageLinks.any { it.loading })
    val textContent = parseResult.processedText
    val trailingAttachments = parseResult.trailingAttachments
    val replyInfo = parseResult.replyInfo
    val imageLinks = parseResult.imageLinks
    val proxySenderName = if (isHiddenPlaceholder) null else parseResult.proxySenderName
    val isProxySender = !proxySenderName.isNullOrBlank()
    val effectiveBackgroundColor =
        when {
            isHiddenPlaceholder -> Color.Transparent
            isProxySender -> MaterialTheme.colorScheme.secondaryContainer
            else -> backgroundColor
        }
    val effectiveTextColor =
        when {
            isHiddenPlaceholder -> textColor
            isProxySender -> MaterialTheme.colorScheme.onSecondaryContainer
            else -> textColor
        }

    // Orbit's developer view: the user's words in the same card as everyone else's, in their own color.
    val devView = com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows.current && !isHiddenPlaceholder
    // What came with the words: above the bubble, or inside the developer view's card, under its top.
    val cameWith: @Composable () -> Unit = {
        // Display reply info above attachments if present
        replyInfo?.let { reply ->
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = if (devView) 8.dp else 4.dp),
                color = if (devView) effectiveTextColor.copy(alpha = 0.08f) else MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(8.dp)
            ) {
                Row(
                    modifier = Modifier.opensQuote(enableDialogs) { OrbitQuoted(reply.sender, reply.timestamp, reply.content) }.padding(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.Reply,
                        // Read with the words of a quote that opens, it would take their place.
                        contentDescription = if (LocalOrbitQuoteOpener.current != null && enableDialogs) null else context.getString(R.string.reply),
                        tint = if (devView) effectiveTextColor else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(12.dp)
                    )

                    Spacer(modifier = Modifier.width(4.dp))

                    Text(
                        text = if (reply.sender.isBlank()) reply.content else "${reply.sender}: ${reply.content}",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (devView) effectiveTextColor.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    QuoteOpens(if (devView) effectiveTextColor.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant, enableDialogs)
                }
            }
        }

        // Display trailing attachments and image links together in one row above the message bubble
        if (trailingAttachments.isNotEmpty() || imageLinks.isNotEmpty()) {
            // The tag draws its color half see-through; in the card it needs to stand out a little.
            val tagColor = if (devView) effectiveTextColor.copy(alpha = 0.2f).compositeOver(effectiveBackgroundColor) else effectiveBackgroundColor
            val tags: @Composable () -> Unit = {
                // Display image links as tags
                imageLinks.forEach { imageLink ->
                    val displayText = context.getString(
                        when {
                            imageLink.loading -> R.string.chat_image_loading
                            imageLink.bitmap != null -> R.string.image
                            else -> R.string.image_expired
                        }
                    )
                    AttachmentTag(
                        attachment = AttachmentData(
                            id = imageLink.id,
                            filename = displayText,
                            type = "image/*",
                            size = 0L,
                            content = ""
                        ),
                        textColor = effectiveTextColor,
                        backgroundColor = tagColor,
                        enabled = enableDialogs,
                        onClick = { _ ->
                            // 当点击图片链接时，如果图片未过期则显示预览
                            if (imageLink.bitmap != null) {
                                selectedImageBitmap.value = imageLink.bitmap
                                showImagePreview.value = true
                            }
                        }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }

                // Display other trailing attachments
                trailingAttachments.forEach { attachment ->
                    AttachmentTag(
                        attachment = attachment,
                        textColor = effectiveTextColor,
                        backgroundColor = tagColor,
                        enabled = enableDialogs,
                        onClick = { attachmentData ->
                            selectedChatAttachment.value =
                                ChatAttachment(
                                    id = attachmentData.id,
                                    filename = attachmentData.filename,
                                    mimeType = attachmentData.type,
                                    size = attachmentData.size,
                                    content = attachmentData.content
                                )
                            showContentPreview.value = true
                        }
                    )
                    Spacer(modifier = Modifier.width(4.dp))
                }
            }
            // Display attachment row above the bubble
            if (devView) FlowRow(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { tags() }
            else Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 4.dp),
                horizontalArrangement = Arrangement.Start,
                verticalAlignment = Alignment.CenterVertically
            ) { tags() }
        }
    }

    Column(modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = 16.dp, vertical = if (isHiddenPlaceholder) 0.dp else 4.dp)) {
        if (!devView) cameWith()

        val shape = if (devView) com.ai.assistance.operit.ui.features.orbit.OrbitSaidShape else RoundedCornerShape(8.dp)
        val waterGlassEnabled = !isHiddenPlaceholder && enableWaterGlass && isWaterGlassSupported()
        val liquidGlassEnabled =
            !isHiddenPlaceholder && !waterGlassEnabled && enableLiquidGlass && isLiquidGlassSupported()

        // Message bubble
        Card(
            modifier =
            Modifier
                .then(
                    if (isHiddenPlaceholder) {
                        Modifier.widthIn(max = 320.dp)
                    } else {
                        Modifier.fillMaxWidth()
                    }
                )
                .waterGlass(
                    enabled = waterGlassEnabled,
                    shape = shape,
                    containerColor = effectiveBackgroundColor,
                    shadowElevation = 10.dp,
                    borderWidth = 0.7.dp,
                    overlayAlphaBoost = 0.08f,
                )
                .liquidGlass(
                    enabled = liquidGlassEnabled,
                    shape = shape,
                    containerColor = effectiveBackgroundColor,
                    shadowElevation = 10.dp,
                    borderWidth = 0.28.dp,
                    blurRadius = 28.dp,
                    overlayAlphaBoost = 0.10f,
                    enableLens = false,
                ),
            colors = CardDefaults.cardColors(
                containerColor =
                    if (liquidGlassEnabled || waterGlassEnabled) {
                        Color.Transparent
                    } else {
                        effectiveBackgroundColor
                    },
            ),
            shape = shape
        ) {
            Column(modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (devView) Modifier.padding(com.ai.assistance.operit.ui.features.orbit.OrbitSaidPadding)
                    else Modifier.padding(horizontal = 16.dp, vertical = if (isHiddenPlaceholder) 0.dp else 16.dp)
                )) {
                if (isHiddenPlaceholder) {
                    HiddenUserMessagePlaceholderContent(
                        titleColor = effectiveTextColor,
                        subtitleColor = effectiveTextColor.copy(alpha = 0.72f),
                    )
                } else {
                    // 用户消息标题
                    if (devView) com.ai.assistance.operit.ui.features.orbit.OrbitSaidHeader(
                        icon = if (isProxySender) "bot" else "user",
                        title = proxySenderName?.takeIf { isProxySender } ?: stringResource(R.string.orbit_process_you_said),
                        detail = remember(message.timestamp) { com.ai.assistance.operit.ui.features.orbit.orbitSaidTime(message.timestamp) },
                        modifier = Modifier.padding(bottom = 10.dp),
                        tint = effectiveTextColor,
                        color = effectiveTextColor,
                        detailColor = effectiveTextColor.copy(alpha = 0.7f),
                    ) else Text(
                        text = if (!proxySenderName.isNullOrBlank()) {
                            "Prompt by $proxySenderName"
                        } else {
                            "Prompt"
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = effectiveTextColor.copy(alpha = 0.7f),
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    if (devView) cameWith()

                    Text(
                        text = textContent,
                        color = effectiveTextColor,
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
        }
    }

    // 内容预览对话框
    if (enableDialogs && showContentPreview.value) {
        AttachmentViewerDialog(
            visible = true,
            attachment = selectedChatAttachment.value,
            onDismiss = { showContentPreview.value = false }
        )
    }

    // 图片预览对话框
    if (enableDialogs && showImagePreview.value && selectedImageBitmap.value != null) {
        Dialog(onDismissRequest = { showImagePreview.value = false }) {
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .wrapContentHeight(),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surface,
                tonalElevation = 4.dp
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    // 头部
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Image,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(R.string.image_preview),
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        IconButton(onClick = { showImagePreview.value = false }) {
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = stringResource(R.string.close),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                    // 图片显示区域
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 500.dp)
                            .clip(RoundedCornerShape(8.dp))
                    ) {
                        selectedImageBitmap.value?.let { bitmap ->
                            Image(
                                bitmap = bitmap.asImageBitmap(),
                                contentDescription = null,
                                modifier = Modifier.fillMaxWidth(),
                                contentScale = ContentScale.Fit
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Result of parsing message content, containing processed text and trailing attachments */
data class MessageParseResult(
    val processedText: String,
    val trailingAttachments: List<AttachmentData>,
    val replyInfo: ReplyInfo? = null, // 新增回复信息
    val imageLinks: List<ImageLinkData> = emptyList(), // 图片链接数据
    val proxySenderName: String? = null
)

/** Data class for reply information */
data class ReplyInfo(
    val sender: String,
    val timestamp: Long,
    val content: String
)

/** Data class for image link information */
data class ImageLinkData(
    val id: String,
    val bitmap: Bitmap?,
    val sourcePath: String? = null,
    val loading: Boolean = false
)

/**
 * Parses the message content to extract text and attachments Keeps inline attachments as @filename
 * in the text Extracts trailing attachments that appear at the end of the message
 */
private fun parseMessageContent(context: android.content.Context, content: String): MessageParseResult {
    // First, strip out any <memory> tags so they are not displayed in the UI.
    var cleanedContent =
        content.replace(ChatMarkupRegex.memoryTag, "").trim()

    val proxySenderMatch = ChatMarkupRegex.proxySenderTag.find(cleanedContent)
    val proxySenderName = proxySenderMatch?.groupValues?.getOrNull(1)
    if (proxySenderMatch != null) {
        cleanedContent = cleanedContent.replace(proxySenderMatch.value, "").trim()
    }

    // Parse immediately; disk access and legacy source recovery happen off the UI thread.
    val imageLinks = mutableListOf<ImageLinkData>()
    MediaLinkParser.extractImageLinkTags(cleanedContent).forEach { tag ->
        imageLinks.add(ImageLinkData(tag.id, null, tag.sourcePath, loading = true))
    }
    cleanedContent = MediaLinkParser.removeImageLinks(cleanedContent).trim()

    val mediaLinkAttachments = mutableListOf<AttachmentData>()
    MediaLinkParser.extractMediaLinkTags(cleanedContent).forEach { tag ->
        val filename = when (tag.type) {
            "audio" -> "Audio"
            "video" -> "Video"
            "file" -> tag.fileName.orEmpty()
            else -> tag.type
        }
        val mimeType = when (tag.type) {
            "audio" -> "audio/*"
            "video" -> "video/*"
            "file" -> "application/pdf"
            else -> "application/octet-stream"
        }
        mediaLinkAttachments.add(
            AttachmentData(
                id = "media_pool:${tag.id}",
                filename = filename,
                type = mimeType,
                size = 0L,
                content = ""
            )
        )
    }
    cleanedContent = MediaLinkParser.removeMediaLinks(cleanedContent).trim()

    // Extract reply information
    val replyMatch = ChatMarkupRegex.replyToTag.find(cleanedContent)
    val replyInfo = replyMatch?.let { match ->
        ReplyInfo(
            sender = match.groupValues[1],
            timestamp = match.groupValues[2].toLongOrNull() ?: 0L,
            content = com.ai.assistance.operit.util.QuoteExcerpt.wordsIn(match.groupValues[3])
        )
    }

    // Remove reply tag from content
    cleanedContent = replyMatch?.let {
        cleanedContent.replace(it.value, "").trim()
    } ?: cleanedContent

    val workspaceAttachments = mutableListOf<AttachmentData>()
    // Extract workspace context as a special attachment
    val workspaceMatch = ChatMarkupRegex.workspaceAttachmentTag.find(cleanedContent)
    if (workspaceMatch != null) {
        val workspaceContent = workspaceMatch.value
        workspaceAttachments.add(
            AttachmentData(
                id = "workspace_context",
                filename = context.getString(R.string.chat_workspace_status),
                type = "application/vnd.workspace-context+xml",
                size = workspaceContent.length.toLong(),
                content = workspaceContent
            )
        )
        cleanedContent = cleanedContent.replace(workspaceContent, "").trim()
    }

    val attachments = mutableListOf<AttachmentData>()
    val trailingAttachments = mutableListOf<AttachmentData>()
    val messageText = StringBuilder()

    // 先用简单的分割方式检测有没有附件标签
    if (!cleanedContent.contains("<attachment")) {
        return MessageParseResult(
            cleanedContent,
            workspaceAttachments + mediaLinkAttachments,
            replyInfo,
            imageLinks,
            proxySenderName
        )
    }

    try {
        // Enhanced regex pattern to find attachments in both formats:
        // 1. New format (paired tags): <attachment ...>content</attachment>
        // 2. Old format (self-closing): <attachment ... content="..." />
        // 注意：优先匹配新格式（配对标签），回退到旧格式（自闭合标签）
        val pairedTagPattern = ChatMarkupRegex.attachmentDataTag
        val selfClosingPattern = ChatMarkupRegex.attachmentDataSelfClosingTag

        // Try to find matches with both patterns
        val pairedMatches = pairedTagPattern.findAll(cleanedContent).toList()
        val selfClosingMatches = selfClosingPattern.findAll(cleanedContent).toList()

        // Combine and sort all matches by position
        val allMatches = (pairedMatches.map { it to true } + selfClosingMatches.map { it to false })
            .sortedBy { it.first.range.first }

        // Remove overlapping matches (prefer paired tag format)
        val matches = mutableListOf<Pair<MatchResult, Boolean>>()
        var lastEnd = -1
        allMatches.forEach { (match, isPaired) ->
            if (match.range.first > lastEnd) {
                matches.add(match to isPaired)
                lastEnd = match.range.last
            }
        }

        if (matches.isEmpty()) {
            return MessageParseResult(
                cleanedContent,
                workspaceAttachments + mediaLinkAttachments,
                replyInfo,
                imageLinks,
                proxySenderName
            )
        }

        // Determine which attachments form a contiguous block at the end
        val trailingAttachmentIndices = mutableSetOf<Int>()
        if (matches.isNotEmpty()) {
            val contentAfterLast = cleanedContent.substring(matches.last().first.range.last + 1)
            if (contentAfterLast.isBlank()) {
                trailingAttachmentIndices.add(matches.size - 1)
                for (i in matches.size - 2 downTo 0) {
                    val textBetween = cleanedContent.substring(
                        matches[i].first.range.last + 1,
                        matches[i + 1].first.range.first
                    )
                    if (textBetween.isBlank()) {
                        trailingAttachmentIndices.add(i)
                    } else {
                        break
                    }
                }
            }
        }

        // Process all attachments
        var lastIndex = 0
        matches.forEachIndexed { index, (matchResult, isPaired) ->
            // Add text before this attachment
            val startIndex = matchResult.range.first

            // Extract attachment data
            val id = matchResult.groupValues[1]
            val filename = matchResult.groupValues[2]
            val type = matchResult.groupValues[3]
            val size = matchResult.groupValues[4].toLongOrNull() ?: 0L
            // For paired tags, content is in group 5; for self-closing, it's also in group 5
            val attachmentContent = matchResult.groupValues[5]

            // Create attachment data object, including content if available
            val attachment =
                AttachmentData(
                    id = id,
                    filename = filename,
                    type = type,
                    size = size,
                    content = attachmentContent
                )

            val isTrailingAttachment = trailingAttachmentIndices.contains(index)

            // 特殊处理屏幕内容附件，始终将其作为trailing attachment
            val isScreenContent =
                (type == "text/json" && filename == "screen_content.json")

            val shouldBeTrailing = isTrailingAttachment || isScreenContent

            if (startIndex > lastIndex) {
                val textBefore = cleanedContent.substring(lastIndex, startIndex)
                // Only append text if it's before an inline attachment,
                // or if it's before the very first trailing attachment.
                if (!shouldBeTrailing || (trailingAttachmentIndices.isNotEmpty() && index == trailingAttachmentIndices.minOrNull())) {
                    messageText.append(textBefore)
                }
            }

            if (shouldBeTrailing) {
                // This is a trailing attachment, extract it
                trailingAttachments.add(attachment)
            } else {
                // This is an inline attachment, keep it in the text as @filename
                messageText.append("@${filename}")
                // Also add to general attachments list for reference
                attachments.add(attachment)
            }

            lastIndex = matchResult.range.last + 1
        }

        // Add any remaining text if the last part of the message was not a trailing attachment
        if (lastIndex < cleanedContent.length) {
            messageText.append(cleanedContent.substring(lastIndex))
        }

        trailingAttachments.addAll(0, mediaLinkAttachments)
        trailingAttachments.addAll(0, workspaceAttachments)
        return MessageParseResult(
            messageText.toString(),
            trailingAttachments,
            replyInfo,
            imageLinks,
            proxySenderName
        )
    } catch (e: Exception) {
        // 如果解析失败，返回原始内容
        com.ai.assistance.operit.util.AppLogger.e("UserMessageComposable", "Failed to parse message content", e)
        return MessageParseResult(
            cleanedContent,
            workspaceAttachments + mediaLinkAttachments,
            replyInfo,
            imageLinks,
            proxySenderName
        )
    }
}

/** Data class for attachment information */
data class AttachmentData(
    val id: String,
    val filename: String,
    val type: String,
    val size: Long = 0,
    val content: String = "" // Added content field
)

/** Compact attachment tag component for displaying in user messages */
@Composable
private fun AttachmentTag(
    attachment: AttachmentData,
    textColor: Color,
    backgroundColor: Color,
    enabled: Boolean = true,
    onClick: (AttachmentData) -> Unit = {}
) {
    val context = LocalContext.current
    // 根据附件类型选择图标
    val icon: ImageVector =
        when {
            attachment.type.startsWith("image/") -> Icons.Default.Image
            attachment.type.startsWith("audio/") -> Icons.Default.VolumeUp
            attachment.type.startsWith("video/") -> Icons.Default.PlayArrow
            attachment.type == "text/json" && attachment.filename == "screen_content.json" ->
                Icons.Default.ScreenshotMonitor

            attachment.type == "application/vnd.workspace-context+xml" -> Icons.Default.Code
            else -> Icons.Default.Description
        }

    // 根据附件类型调整显示标签
    val displayLabel =
        when {
            attachment.type == "text/json" && attachment.filename == "screen_content.json" -> context.getString(R.string.screen_content)
            attachment.type == "application/vnd.workspace-context+xml" -> context.getString(R.string.workspace)
            else -> attachment.filename
        }

    Surface(
        modifier =
        Modifier
            .height(24.dp)
            .padding(vertical = 2.dp)
            .clickable(
                enabled =
                enabled &&
                        (
                            attachment.content.isNotEmpty() ||
                                attachment.id.startsWith("/") ||
                                attachment.id.startsWith("content://") ||
                                attachment.id.startsWith("file://") ||
                                attachment.id.startsWith("media_pool:") ||
                                attachment.type.startsWith("image/")
                        ),
                onClick = { onClick(attachment) }
            ),
        shape = RoundedCornerShape(12.dp),
        color = backgroundColor.copy(alpha = 0.5f)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(12.dp),
                tint = textColor.copy(alpha = 0.8f)
            )

            Spacer(modifier = Modifier.width(4.dp))

            Text(
                text = displayLabel,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = textColor,
                modifier = Modifier.widthIn(max = 120.dp)
            )
        }
    }
}
