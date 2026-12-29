package com.ai.assistance.operit.ui.features.chat.components.style.bubble

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Assistant
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRenderer
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRendererState
import com.ai.assistance.operit.ui.features.chat.components.ChatMessageHeightMemory
import com.ai.assistance.operit.ui.features.chat.components.rememberRevisableTextStream
import com.ai.assistance.operit.ui.features.chat.components.part.CustomXmlRenderer
import com.ai.assistance.operit.ui.features.chat.components.part.ThinkToolsXmlNodeGrouper
import com.ai.assistance.operit.ui.features.chat.components.part.rememberPersistedToolExecutions
import com.ai.assistance.operit.ui.features.chat.components.LinkPreviewDialog
import com.ai.assistance.operit.util.markdown.toCharStream
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ToolCollapseMode
import androidx.compose.foundation.Image
import coil.compose.AsyncImage
import coil.compose.rememberAsyncImagePainter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.ui.theme.ProvideAiMarkdownTextLayoutSettings
import com.ai.assistance.operit.ui.theme.applyFontFamilyToTypography
import com.ai.assistance.operit.ui.theme.isLiquidGlassSupported
import com.ai.assistance.operit.ui.theme.isWaterGlassSupported
import com.ai.assistance.operit.ui.theme.liquidGlass
import com.ai.assistance.operit.ui.theme.resolveConfiguredFontFamily
import com.ai.assistance.operit.ui.theme.waterGlass
import kotlinx.coroutines.flow.emitAll
import com.ai.assistance.operit.ui.features.chat.components.LocalTranscriptCardEnds
import com.ai.assistance.operit.ui.features.chat.components.LocalResponseMessageSection
import com.ai.assistance.operit.ui.features.chat.components.ResponseMessageSection

private val ExpandedBubbleLayoutNodeTypes =
    setOf(
        MarkdownProcessorType.CODE_BLOCK,
        MarkdownProcessorType.TABLE,
        MarkdownProcessorType.XML_BLOCK,
        MarkdownProcessorType.IMAGE,
        MarkdownProcessorType.BLOCK_LATEX,
    )

@SuppressLint("UnusedBoxWithConstraintsScope")
@OptIn(ExperimentalFoundationApi::class)
/** A reply that draws a card (an Orbit card or a Dynamic UI) needs the chat's full width. */
internal val OrbitCardFence = Regex("```\\s*(?:a2ui|orbit-card)")

/** A message that is one Markdown picture or audio and nothing else; group 1 is its url. */
private val SoloMedia = Regex("""^\s*!\[[^\]]*\]\(([^)]+)\)\s*$""")

/** Caps the width at [fraction] of what the parent offers, without a subcomposition. */
private fun Modifier.maxWidthFraction(fraction: Float): Modifier = layout { measurable, constraints ->
    val cap = if (constraints.hasBoundedWidth) (constraints.maxWidth * fraction).toInt() else constraints.maxWidth
    val placeable = measurable.measure(
        constraints.copy(minWidth = minOf(constraints.minWidth, cap), maxWidth = cap)
    )
    layout(placeable.width, placeable.height) { placeable.place(0, 0) }
}

@Composable
fun BubbleAiMessageComposable(
    message: ChatMessage,
    backgroundColor: Color,
    textColor: Color,
    enableLiquidGlass: Boolean = false,
    enableWaterGlass: Boolean = false,
    bubbleImageStyle: BubbleImageStyleConfig? = null,
    bubbleRoundedCornersEnabled: Boolean = true,
    bubbleContentPaddingLeft: Float = 12f,
    bubbleContentPaddingRight: Float = 12f,
    initialThinkingExpanded: Boolean = false,
    allowExpandedThinkingFullHeight: Boolean = false,
    expandThinkToolsGroups: Boolean = false,
    forceShowThinkingProcess: Boolean = false,
    onLinkClick: ((String) -> Unit)? = null,
    isHidden: Boolean = false,
    heightMemory: ChatMessageHeightMemory? = null,
    enableDialogs: Boolean = true,
    enableToolDetailDialogs: Boolean? = null,  // 工具详情弹窗开关，null 时跟随 enableDialogs
    onAvatarLongPressMention: ((String) -> Unit)? = null,
    showHeader: Boolean = true,
    inlineContent: (@Composable () -> Unit)? = null,
) {
    val section = LocalResponseMessageSection.current
    val timelineSlice = com.ai.assistance.operit.ui.common.markdown.LocalTranscriptMarkdownSlice.current
    // One turn is one card: only its first and last rows round the card off, the rest flow inside it.
    val cardEnds = LocalTranscriptCardEnds.current
    val firstBlock = cardEnds.first && timelineSlice?.first != false
    val lastBlock = cardEnds.last && timelineSlice?.last != false
    val showIdentity = showHeader && cardEnds.first && section != ResponseMessageSection.BODY
    val context = LocalContext.current
    val preferencesManager = remember { UserPreferencesManager.getInstance(context) }
    val characterCardManager = remember { CharacterCardManager.getInstance(context) }
    val settings = LocalBubbleAiRenderSettings.current ?: rememberBubbleAiRenderSettings() ?: return
    val orbitLook = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatLook.current
    val bubbleShowAvatar = settings.layout.avatar && !orbitLook
    val orbitHasCard = orbitLook && remember(message.content) { OrbitCardFence.containsMatchIn(message.content) }
    // One of Orbit's own cards on its own (a secure entry card, a picture, a file): the bubble is
    // as wide as the card, never the whole row.
    val orbitCardOnly = orbitLook && remember(message.content) {
        message.content.startsWith("```" + com.ai.assistance.operit.ui.features.chat.components.ORBIT_CARD_FENCE + "\n")
    }
    // A task's or an approval's card is a small link, so its bubble sits closer around it.
    val verticalInset = if (orbitCardOnly && remember(message.content) {
            com.ai.assistance.operit.features.orbit.OrbitChatCards.isSmall(message.content)
        }) 8.dp else 12.dp
    val bubbleWideLayoutEnabled = settings.layout.wide || orbitLook
    val outerEdge = if (orbitLook) com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_EDGE else 4.dp
    val showThinkingProcess = settings.layout.thinking
    val showStatusTags = settings.layout.status
    val effectiveShowThinkingProcess = forceShowThinkingProcess || showThinkingProcess ||
        com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows.current
    val avatarShapePref = settings.identity.shape
    val avatarCornerRadius = settings.identity.radius
    val showModelProvider = settings.identity.provider && !orbitLook
    val showModelName = settings.identity.model && !orbitLook
    val showRoleName = settings.identity.role && !orbitLook
    val collapseCompletedProcess = settings.collapse
    val toolCollapseMode = settings.toolMode
    
    // 根据角色名获取头像
    // A reply Orbit signed shows Orbit's own picture (developer view), whatever role card shares its name.
    val orbitOwnAvatar = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitOwnAvatar.current
        ?.takeIf { it.name == message.roleName.trim() }
    val aiAvatarUri by remember(message.roleName, showIdentity, bubbleShowAvatar, orbitOwnAvatar != null) {
        kotlinx.coroutines.flow.flow {
            if (!showIdentity || !bubbleShowAvatar || orbitOwnAvatar != null) { emit(null); return@flow }
            val characterCard = characterCardManager.findCharacterCardByName(message.roleName)
            emitAll(if (characterCard != null)
                preferencesManager.getAiAvatarForCharacterCardFlow(characterCard.id)
            else preferencesManager.customAiAvatarUri)
        }
    }.collectAsState(initial = null)

    val avatarShape = remember(avatarShapePref, avatarCornerRadius) {
        if (avatarShapePref == UserPreferencesManager.AVATAR_SHAPE_SQUARE) {
            RoundedCornerShape(avatarCornerRadius.dp)
        } else {
            CircleShape
        }
    }
    val roleNameText = if (showRoleName && message.roleName.isNotEmpty()) message.roleName else ""
    val metadataText = buildString {
        if (showModelName && message.modelName.isNotEmpty()) {
            append(message.modelName)
        }

        if (showModelProvider && message.provider.isNotEmpty()) {
            if (showModelName && message.modelName.isNotEmpty()) {
                append(" by ")
            } else if (isNotEmpty()) {
                append(" | ")
            }
            append(message.provider)
        }
    }

    // 链接预览弹窗状态
    var showLinkDialog by remember { mutableStateOf(false) }
    var linkToPreview by remember { mutableStateOf("") }
    
    // 创建并保存StreamMarkdownRenderer的状态，使用message.timestamp作为key确保同一条消息共享状态
    val rendererState = remember(message.timestamp) { StreamMarkdownRendererState(message.timestamp.toString()) }
    val persistedToolExecutions =
        rememberPersistedToolExecutions(message.timestamp, message.content)

    val xmlRenderer = remember(
        effectiveShowThinkingProcess,
        showStatusTags,
        initialThinkingExpanded,
        allowExpandedThinkingFullHeight,
        enableDialogs,
        enableToolDetailDialogs,
        message.timestamp,
        persistedToolExecutions,
    ) {
        CustomXmlRenderer(
            showThinkingProcess = effectiveShowThinkingProcess,
            showStatusTags = showStatusTags,
            initialThinkingExpanded = initialThinkingExpanded,
            allowExpandedThinkingFullHeight = allowExpandedThinkingFullHeight,
            enableDialogs = enableDialogs,
            enableToolDetailDialogs = enableToolDetailDialogs,
            toolTimingScopeId = message.timestamp.toString(),
            persistedToolExecutions = persistedToolExecutions,
        )
    }

    val nodeGrouper = remember(effectiveShowThinkingProcess, toolCollapseMode, expandThinkToolsGroups) {
        ThinkToolsXmlNodeGrouper(
            showThinkingProcess = effectiveShowThinkingProcess,
            forceExpandGroups = expandThinkToolsGroups,
            toolCollapseMode = toolCollapseMode
        )
    }
    val rememberedOnLinkClick = remember(context, onLinkClick, enableDialogs) {
        if (!enableDialogs) {
            { _: String -> }
        } else {
            onLinkClick ?: { url ->
                linkToPreview = url
                showLinkDialog = true
            }
        }
    }

    val targetAlpha = if (isHidden) 0f else 1f
    val targetOffsetY = if (isHidden) 100f else 0f

    val alpha by animateFloatAsState(
        targetValue = targetAlpha,
        animationSpec = tween(durationMillis = 300)
    )
    val offsetY by animateFloatAsState(
        targetValue = targetOffsetY,
        animationSpec = tween(durationMillis = 300)
    )

    // A message that is one Markdown picture or audio and nothing else.
    val soloMediaUrl = remember(message.content, message.contentStream) {
        if (message.contentStream == null) SoloMedia.find(message.content)?.groupValues?.get(1) else null
    }
    val soloAudio = soloMediaUrl != null && com.ai.assistance.operit.ui.common.markdown.isLikelyAudioUrl(soloMediaUrl)
    // Audio alone keeps its voice bar; it is no picture.
    val imageUrl = soloMediaUrl?.takeUnless { soloAudio }
    // A voice message of its own in Orbit: the voice bar is the bubble, like a messenger's voice note.
    val orbitVoiceOnly = orbitLook && soloAudio
    val sharedCard = !cardEnds.first || !cardEnds.last
    val shouldUseExpandedBubbleLayout = sharedCard || inlineContent != null ||
        (!orbitCardOnly && rendererState.renderNodes.any { node -> node.type in ExpandedBubbleLayoutNodeTypes })
    val sizeTrackingModifier =
        if (heightMemory == null || isHidden || section == ResponseMessageSection.HEADER) {
            Modifier
        } else {
            Modifier.onSizeChanged { size ->
                heightMemory?.updateMeasured(message.timestamp, size.height)
            }
        }
    val bubbleTypography = settings.typography
    val waterGlassEnabled = enableWaterGlass && isWaterGlassSupported()
    val liquidGlassEnabled =
        !waterGlassEnabled && enableLiquidGlass && isLiquidGlassSupported()
    val effectiveBubbleImageStyle =
        if (liquidGlassEnabled || waterGlassEnabled) {
            null
        } else {
            bubbleImageStyle
        }

    MaterialTheme(typography = bubbleTypography) {
        ProvideAiMarkdownTextLayoutSettings {
        if (bubbleWideLayoutEnabled) {
        val headerVisible = showIdentity &&
            (bubbleShowAvatar || roleNameText.isNotEmpty() || metadataText.isNotEmpty())
        val avatarModifier = Modifier
            .size(32.dp)
            .clip(avatarShape)
            .combinedClickable(
                onClick = {},
                onLongClick = {
                    val roleName = message.roleName.trim()
                    if (roleName.isNotEmpty()) {
                        onAvatarLongPressMention?.invoke(roleName)
                    }
                },
            )

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(
                    // Orbit's replies start right at the chat's edge, mirroring the user's bubbles.
                    start = if (bubbleShowAvatar || orbitLook) 0.dp else 8.dp,
                    top = if (firstBlock) outerEdge else 0.dp,
                    end = 0.dp,
                    bottom = if (lastBlock) outerEdge else 0.dp,
                )
                .then(sizeTrackingModifier)
                .alpha(alpha)
                .offset(y = offsetY.dp),
        ) {
            if (headerVisible) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (bubbleShowAvatar) {
                        if (orbitOwnAvatar != null) {
                            Box(avatarModifier) { orbitOwnAvatar.content() }
                        } else if (!aiAvatarUri.isNullOrEmpty()) {
                            Image(
                                painter = rememberAsyncImagePainter(model = Uri.parse(aiAvatarUri)),
                                contentDescription = "AI Avatar",
                                modifier = avatarModifier,
                                contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.Assistant,
                                contentDescription = "AI Avatar",
                                modifier = avatarModifier,
                                tint = MaterialTheme.colorScheme.secondary,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                    }

                    Column(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        if (roleNameText.isNotEmpty()) {
                            Text(
                                text = roleNameText,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        if (metadataText.isNotEmpty()) {
                            Text(
                                text = metadataText,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
            }

            if (section != ResponseMessageSection.HEADER) Box(modifier = Modifier.fillMaxWidth()) {
                if (orbitVoiceOnly && inlineContent == null && !sharedCard) {
                    // Through the Markdown media renderer, so the chat search can still land on it.
                    // At most as wide as words, so a narrow window still has its empty side.
                    Box(Modifier.maxWidthFraction(com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_SHARE)) {
                        com.ai.assistance.operit.ui.common.markdown.MarkdownImageRenderer(
                            imageMarkdown = message.content.trim(),
                            contentColor = textColor,
                            bubbleColor = backgroundColor,
                        )
                    }
                } else if (imageUrl != null && inlineContent == null && !sharedCard) {
                    AsyncImage(
                        model = Uri.parse(imageUrl),
                        contentDescription = "Image from AI",
                        modifier = Modifier
                            // In Orbit a wide picture leaves the same room on the right as words do.
                            .then(if (orbitLook) Modifier.maxWidthFraction(com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_SHARE) else Modifier)
                            .heightIn(max = 80.dp)
                            .clip(RoundedCornerShape(16.dp)),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    val bubbleShape =
                        if (bubbleRoundedCornersEnabled) {
                            RoundedCornerShape(
                                if (firstBlock) 4.dp else 0.dp, if (firstBlock) 20.dp else 0.dp,
                                if (lastBlock) 20.dp else 0.dp, if (lastBlock) 20.dp else 0.dp)
                        } else {
                            RoundedCornerShape(0.dp)
                        }
                    val bubbleModifier =
                        Modifier
                            .then(
                                if (orbitLook && timelineSlice == null && !sharedCard && inlineContent == null) {
                                    // An Orbit text reply leaves room on the right, like a message
                                    // from a person; replies holding a card keep the full width.
                                    if (orbitHasCard) Modifier else Modifier.maxWidthFraction(com.ai.assistance.operit.ui.features.chat.components.ORBIT_BUBBLE_SHARE)
                                } else {
                                    Modifier
                                }
                            )
                            .then(if (timelineSlice != null || sharedCard || inlineContent != null) Modifier.fillMaxWidth() else Modifier)
                            .defaultMinSize(minHeight = if (timelineSlice == null) 44.dp else 0.dp)
                    val renderContent: @Composable () -> Unit = {
                      Column {
                        if (inlineContent != null) {
                            Box(Modifier.padding(
                                start = bubbleContentPaddingLeft.dp,
                                end = bubbleContentPaddingRight.dp,
                                top = if (firstBlock) 12.dp else 0.dp,
                                bottom = if (lastBlock) 12.dp else 0.dp,
                            )) { inlineContent() }
                        } else key(message.timestamp) {
                            // A slice brings its own part of the reply, also while the reply is being written.
                            val stream = rememberRevisableTextStream(message.contentStream.takeIf { timelineSlice == null })
                            if (stream != null) {
                                val charStream = remember(stream) { stream.toCharStream() }
                                StreamMarkdownRenderer(
                                    markdownStream = charStream,
                                    textColor = textColor,
                                    backgroundColor = backgroundColor,
                                    onLinkClick = rememberedOnLinkClick,
                                    xmlRenderer = xmlRenderer,
                                    nodeGrouper = nodeGrouper,
                                    enableDialogs = enableDialogs,
                                    modifier =
                                        Modifier.padding(
                                            start = bubbleContentPaddingLeft.dp,
                                            top = if (firstBlock) 12.dp else 0.dp,
                                            end = bubbleContentPaddingRight.dp,
                                            bottom = if (lastBlock) 12.dp else 0.dp,
                                    ),
                                    state = rendererState,
                                    fillMaxWidth = shouldUseExpandedBubbleLayout,
                                )
                            } else {
                                StreamMarkdownRenderer(
                                    content = message.content,
                                    collapseCompletedProcess = collapseCompletedProcess,
                                    responseDurationMs = (message.waitDurationMs + message.outputDurationMs).coerceAtLeast(0L),
                                    textColor = textColor,
                                    backgroundColor = backgroundColor,
                                    onLinkClick = rememberedOnLinkClick,
                                    xmlRenderer = xmlRenderer,
                                    nodeGrouper = nodeGrouper,
                                    enableDialogs = enableDialogs,
                                    modifier =
                                        Modifier.padding(
                                            start = bubbleContentPaddingLeft.dp,
                                            top = if (firstBlock) verticalInset else 0.dp,
                                            end = bubbleContentPaddingRight.dp,
                                            bottom = if (lastBlock) verticalInset else 0.dp,
                                    ),
                                    state = rendererState,
                                    fillMaxWidth = shouldUseExpandedBubbleLayout,
                                )
                                }
                            }
                        }
                    }
                    if (effectiveBubbleImageStyle != null) {
                        BubbleImageBackgroundSurface(
                            imageStyle = effectiveBubbleImageStyle,
                            shape = bubbleShape,
                            modifier = bubbleModifier,
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            renderContent()
                        }
                    } else {
                        Surface(
                            modifier =
                                bubbleModifier
                                    .waterGlass(
                                        enabled = waterGlassEnabled,
                                        shape = bubbleShape,
                                        containerColor = backgroundColor,
                                        shadowElevation = 10.dp,
                                        borderWidth = 0.7.dp,
                                        overlayAlphaBoost = 0.08f,
                                    )
                                    .liquidGlass(
                                        enabled = liquidGlassEnabled,
                                        shape = bubbleShape,
                                        containerColor = backgroundColor,
                                        shadowElevation = 10.dp,
                                        borderWidth = 0.28.dp,
                                        blurRadius = 28.dp,
                                        overlayAlphaBoost = 0.10f,
                                        enableLens = false,
                                    ),
                            shape = bubbleShape,
                            color =
                                if (liquidGlassEnabled || waterGlassEnabled) {
                                    Color.Transparent
                                } else {
                                    backgroundColor
                                },
                            tonalElevation =
                                if (liquidGlassEnabled || waterGlassEnabled) {
                                    0.dp
                                } else {
                                    2.dp
                                },
                        ) {
                            renderContent()
                        }
                    }
                }
            }
        }
    } else {
    Row(
        modifier = Modifier
            .padding(top = if (firstBlock) 4.dp else 0.dp, bottom = if (lastBlock) 4.dp else 0.dp)
            .then(sizeTrackingModifier)
            .alpha(alpha)
            .offset(y = offsetY.dp),
        horizontalArrangement = Arrangement.Start,
        verticalAlignment = Alignment.Top
    ) {
        if (showIdentity && bubbleShowAvatar) {
            val avatarModifier = Modifier
                .size(32.dp)
                .clip(avatarShape)
                .combinedClickable(
                    onClick = {},
                    onLongClick = {
                        val roleName = message.roleName.trim()
                        if (roleName.isNotEmpty()) {
                            onAvatarLongPressMention?.invoke(roleName)
                        }
                    }
                )
            // Avatar
            if (orbitOwnAvatar != null) {
                Box(avatarModifier) { orbitOwnAvatar.content() }
            } else if (!aiAvatarUri.isNullOrEmpty()) {
                Image(
                    painter = rememberAsyncImagePainter(model = Uri.parse(aiAvatarUri)),
                    contentDescription = "AI Avatar",
                    modifier = avatarModifier,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Assistant,
                    contentDescription = "AI Avatar",
                    modifier = avatarModifier,
                    tint = MaterialTheme.colorScheme.secondary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
        } else if (bubbleShowAvatar) {
            // Continuations align with the first bubble without repeating its avatar.
            Spacer(modifier = Modifier.width(40.dp))
        }

        // 使用Column来垂直排列名称和消息气泡
        Column(
            modifier = Modifier
                .padding(
                    start = if (bubbleShowAvatar) 0.dp else 8.dp,
                    end = 0.dp
                )
                .weight(1f, fill = false)
        ) {
            // 根据用户设置显示角色名称、模型名称和供应商信息
            val displayText = buildString {
                // 根据用户设置添加角色名称
                if (showRoleName && message.roleName.isNotEmpty()) {
                    append(message.roleName)
                }
                
                // 根据用户设置添加模型名称
                if (showModelName && message.modelName.isNotEmpty()) {
                    if (isNotEmpty()) append(" | ")
                    append(message.modelName)
                }
                
                // 根据用户设置添加供应商
                if (showModelProvider && message.provider.isNotEmpty()) {
                    if (showModelName && message.modelName.isNotEmpty()) {
                        append(" by ")
                    } else if (isNotEmpty()) {
                        append(" | ")
                    }
                    append(message.provider)
                }
            }
            
            if (showIdentity && displayText.isNotEmpty()) {
                Text(
                    text = displayText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp, start = 4.dp)
                )
            }
            
            if (section != ResponseMessageSection.HEADER) BoxWithConstraints {
                val maxBubbleWidth = maxWidth * 0.85f
                if (imageUrl != null && inlineContent == null && !sharedCard) {
                    AsyncImage(
                        model = Uri.parse(imageUrl),
                        contentDescription = "Image from AI",
                        modifier = Modifier
                            .widthIn(max = maxBubbleWidth)
                            .heightIn(max = 80.dp)
                            .clip(RoundedCornerShape(16.dp)),
                        contentScale = ContentScale.Fit
                    )
                } else {
                    // Message bubble
                    val bubbleShape =
                        if (bubbleRoundedCornersEnabled) {
                            RoundedCornerShape(
                                if (firstBlock) 4.dp else 0.dp, if (firstBlock) 20.dp else 0.dp,
                                if (lastBlock) 20.dp else 0.dp, if (lastBlock) 20.dp else 0.dp)
                        } else {
                            RoundedCornerShape(0.dp)
                        }
                    val bubbleModifier =
                        Modifier
                            .widthIn(max = maxBubbleWidth)
                            .then(if (timelineSlice != null || sharedCard || inlineContent != null) Modifier.width(maxBubbleWidth) else Modifier)
                            .defaultMinSize(minHeight = if (timelineSlice == null) 44.dp else 0.dp)
                    val renderContent: @Composable () -> Unit = {
                      Column {
                        // 使用 message.timestamp 作为 key，确保在重组期间，
                        // 只要是同一条消息，StreamMarkdownRenderer就不会被销毁和重建。
                        if (inlineContent != null) {
                            Box(Modifier.padding(
                                start = bubbleContentPaddingLeft.dp,
                                end = bubbleContentPaddingRight.dp,
                                top = if (firstBlock) 12.dp else 0.dp,
                                bottom = if (lastBlock) 12.dp else 0.dp,
                            )) { inlineContent() }
                        } else key(message.timestamp) {
                            val stream = rememberRevisableTextStream(message.contentStream.takeIf { timelineSlice == null })
                            if (stream != null) {
                                val charStream = remember(stream) { stream.toCharStream() }
                                StreamMarkdownRenderer(
                                    markdownStream = charStream,
                                    textColor = textColor,
                                    backgroundColor = backgroundColor,
                                    onLinkClick = rememberedOnLinkClick,
                                    xmlRenderer = xmlRenderer,
                                    nodeGrouper = nodeGrouper,
                                    enableDialogs = enableDialogs,
                                    modifier =
                                        Modifier.padding(
                                            start = bubbleContentPaddingLeft.dp,
                                            top = if (firstBlock) 12.dp else 0.dp,
                                            end = bubbleContentPaddingRight.dp,
                                            bottom = if (lastBlock) 12.dp else 0.dp,
                                    ),
                                    state = rendererState,
                                    fillMaxWidth = shouldUseExpandedBubbleLayout,
                                )
                            } else {
                                // 对于已完成的静态消息，使用 content 参数的渲染器以支持Markdown
                                // 共享相同的state，避免重新计算nodes等状态
                                StreamMarkdownRenderer(
                                    content = message.content,
                                    collapseCompletedProcess = collapseCompletedProcess,
                                    responseDurationMs = (message.waitDurationMs + message.outputDurationMs).coerceAtLeast(0L),
                                    textColor = textColor,
                                    backgroundColor = backgroundColor,
                                    onLinkClick = rememberedOnLinkClick,
                                    xmlRenderer = xmlRenderer,
                                    nodeGrouper = nodeGrouper,
                                    enableDialogs = enableDialogs,
                                    modifier =
                                        Modifier.padding(
                                            start = bubbleContentPaddingLeft.dp,
                                            top = if (firstBlock) 12.dp else 0.dp,
                                            end = bubbleContentPaddingRight.dp,
                                            bottom = if (lastBlock) 12.dp else 0.dp,
                                    ),
                                    state = rendererState,
                                    fillMaxWidth = shouldUseExpandedBubbleLayout,
                                )
                                }
                            }
                        }
                    }

                    if (effectiveBubbleImageStyle != null) {
                        BubbleImageBackgroundSurface(
                            imageStyle = effectiveBubbleImageStyle,
                            shape = bubbleShape,
                            modifier = bubbleModifier,
                            contentPadding = PaddingValues(0.dp),
                        ) {
                            renderContent()
                        }
                    } else {
                        Surface(
                            modifier =
                                bubbleModifier
                                    .waterGlass(
                                        enabled = waterGlassEnabled,
                                        shape = bubbleShape,
                                        containerColor = backgroundColor,
                                        shadowElevation = 10.dp,
                                        borderWidth = 0.7.dp,
                                        overlayAlphaBoost = 0.08f,
                                    )
                                    .liquidGlass(
                                        enabled = liquidGlassEnabled,
                                        shape = bubbleShape,
                                        containerColor = backgroundColor,
                                        shadowElevation = 10.dp,
                                        borderWidth = 0.28.dp,
                                        blurRadius = 28.dp,
                                        overlayAlphaBoost = 0.10f,
                                        enableLens = false,
                                    ),
                            shape = bubbleShape,
                            color =
                                if (liquidGlassEnabled || waterGlassEnabled) {
                                    Color.Transparent
                                } else {
                                    backgroundColor
                                },
                            tonalElevation =
                                if (liquidGlassEnabled || waterGlassEnabled) {
                                    0.dp
                                } else {
                                    2.dp
                                }
                        ) {
                            renderContent()
                        }
                    }
                }
            }
        }
        }
    }
    }
    }

    // 链接预览弹窗
    if (showLinkDialog && linkToPreview.isNotEmpty() && enableDialogs) {
        LinkPreviewDialog(
            url = linkToPreview,
            onDismiss = {
                showLinkDialog = false
                linkToPreview = ""
            }
        )
    }
}
