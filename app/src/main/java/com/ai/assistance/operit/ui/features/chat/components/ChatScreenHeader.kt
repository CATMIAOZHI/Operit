package com.ai.assistance.operit.ui.features.chat.components

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.material3.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.ChatKind
import com.ai.assistance.operit.data.repository.SubagentRunRepository
import com.ai.assistance.operit.core.agent.SubagentCoordinator
import com.ai.assistance.operit.features.reading.ReadingCompanionAudit
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.ui.permissions.PermissionReviewEventRepository
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

@Composable
private fun headerChatTitle(viewModel: ChatViewModel, id: String?): String? {
    if (id == null) return null
    val histories = viewModel.chatHistories
    return key(histories, id) {
        remember { histories.map { all -> all.firstOrNull { it.id == id }?.title }.distinctUntilChanged() }
            .collectAsState(initial = remember { histories.value.firstOrNull { it.id == id }?.title }).value
    }
}

@Composable
fun useFloatingWindowLauncher(
    actualViewModel: ChatViewModel,
    permissionLauncher: ActivityResultLauncher<String>
): () -> Unit {
    val colorScheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography

    return {
        actualViewModel.onFloatingButtonClick(
            FloatingMode.WINDOW,
            permissionLauncher,
            colorScheme,
            typography,
            moveTaskToBackOnReady = true
        )
    }
}

@Composable
fun ChatScreenHeader(
        modifier: Modifier = Modifier,
        actualViewModel: ChatViewModel,
        showChatHistorySelector: Boolean,
        chatHeaderTransparent: Boolean,
        chatHeaderHistoryIconColor: Int?,
        chatHeaderPipIconColor: Int?,
        onExitHiddenReadingAuditRun: () -> Unit,
        onCharacterSwitcherClick: () -> Unit,
        /**
         * Set on an audit record page: back leaves the record, nothing manages the runs, and
         * another record of the batch is picked through this.
         */
        onPickRecord: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val recordOnly = onPickRecord != null
    val colorScheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val currentChatId by actualViewModel.currentChatId.collectAsState()
    val histories = actualViewModel.chatHistories
    val currentChat = key(histories, currentChatId) {
        remember { histories.map { all -> all.firstOrNull { it.id == currentChatId } }.distinctUntilChanged() }
            .collectAsState(initial = remember { histories.value.firstOrNull { it.id == currentChatId } }).value
    }
    val isHiddenReadingAuditRun = recordOnly ||
        currentChat?.chatKind == ChatKind.SUBAGENT.name &&
            currentChat.isHidden &&
            (ReadingCompanionAudit.isHiddenAuditRun(currentChat.hiddenReason) ||
                currentChat.hiddenReason == "MEMORY_LEARNING") ||
            com.ai.assistance.operit.core.chat.AuditChatNavigation.hasPendingReturnFor(currentChatId)
    val repository = remember(context) { SubagentRunRepository.getInstance(context) }
    val coroutineScope = rememberCoroutineScope()
    val managementParentChatId =
        if (currentChat?.chatKind == ChatKind.SUBAGENT.name) {
            currentChat.parentChatId
        } else {
            currentChat?.id
        }
    val sharedParentRuns = LocalTranscriptRuns.current?.takeIf { it.chatId == managementParentChatId }
    val parentRuns =
        if (sharedParentRuns != null) {
            sharedParentRuns.runs.value
        } else {
            val parentRunsFlow =
                remember(managementParentChatId) {
                    managementParentChatId?.let(repository::observeSummariesByParentChatId)
                        ?: flowOf(emptyList())
                }
            parentRunsFlow.collectAsState(initial = emptyList()).value
        }
    remember(context) { PermissionReviewEventRepository.initialize(context); true }
    val permissionReviewEvents by PermissionReviewEventRepository.events.collectAsState()
    val permissionReviewCount =
        remember(permissionReviewEvents, managementParentChatId, parentRuns) {
            visiblePermissionReviewEvents(
                runs = parentRuns,
                events =
                    permissionReviewEvents.filter { event ->
                        event.parentChatId == managementParentChatId
                    },
            ).size
        }
    val visibleParentRuns = remember(parentRuns) {
        parentRuns.filter { it.archivedAt == null }
    }
    val hasActiveRun = remember(visibleParentRuns) {
        visibleParentRuns.any { it.isActiveSubagentRun() }
    }
    val managementParentTitle = if (managementParentChatId == currentChat?.id) currentChat?.title.orEmpty()
        else headerChatTitle(actualViewModel, managementParentChatId) ?: managementParentChatId.orEmpty()
    var showSubagentManager by rememberSaveable { mutableStateOf(false) }

    if (showSubagentManager && managementParentChatId != null) {
        SubagentManagementDialog(
            parentChatId = managementParentChatId,
            parentTitle = managementParentTitle,
            runs = parentRuns,
            currentChildChatId =
                currentChat?.takeIf { it.chatKind == ChatKind.SUBAGENT.name }?.id,
            onSelect = { run ->
                showSubagentManager = false
                val isMemoryLearningRun = run.externalOwnerType ==
                    com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.OWNER_TYPE
                if (isHiddenReadingAuditRun) {
                    ReadingCompanionAudit.carryReturnChat(
                        fromAuditChildChatId = currentChat?.id.orEmpty(),
                        toAuditChildChatId = run.childChatId,
                    )
                    actualViewModel.switchChatLocally(
                        run.childChatId,
                        scrollToBottom = false,
                    )
                } else if (isMemoryLearningRun) {
                    // A memory extraction run is not a chat the user started. Opening it here used to
                    // replace the global current chat; it now uses the same read-only temporary view
                    // as the memory library, and returns to the chat the user came from.
                    com.ai.assistance.operit.core.chat.AuditChatNavigation.rememberReturnChat(
                        run.childChatId,
                        currentChat?.id,
                    )
                    actualViewModel.switchChatLocally(
                        run.childChatId,
                        scrollToBottom = false,
                    )
                } else {
                    actualViewModel.switchChat(run.childChatId, scrollToBottom = false)
                }
            },
            onStop = { run ->
                coroutineScope.launch {
                    if (run.externalOwnerType ==
                        com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.OWNER_TYPE
                    ) {
                        com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                            .getInstance(context).interrupt(run.parentChatId, run.childChatId)
                    } else {
                        SubagentCoordinator.getInstance(context).cancelTask(run.id)
                    }
                }
            },
            onArchive = { run ->
                coroutineScope.launch {
                    if (repository.setArchived(run.id, archived = true) &&
                        currentChatId == run.childChatId
                    ) {
                        if (isHiddenReadingAuditRun) {
                            onExitHiddenReadingAuditRun()
                        } else {
                            actualViewModel.switchChat(
                                managementParentChatId,
                                scrollToBottom = false,
                            )
                        }
                    }
                }
            },
            onRestore = { run ->
                coroutineScope.launch {
                    repository.setArchived(run.id, archived = false)
                }
            },
            onDismiss = { showSubagentManager = false },
        )
    }

    LaunchedEffect(actualViewModel, context) {
        actualViewModel.moveTaskToBackEvents.collect {
            (context as? android.app.Activity)?.moveTaskToBack(true)
        }
    }

    val currentWindowSize by actualViewModel.currentWindowSize.collectAsState()
    val maxWindowSizeInK by actualViewModel.maxWindowSizeInK.collectAsState()
    val inputTokenCount by actualViewModel.inputTokenCount.collectAsState()
    val outputTokenCount by actualViewModel.outputTokenCount.collectAsState()

    if (currentChat?.chatKind == ChatKind.SUBAGENT.name) {
        val sharedRunState = LocalCurrentSubagentRun.current?.takeIf { it.childChatId == currentChat.id }
        val run =
            if (sharedRunState != null) {
                sharedRunState.run.value?.takeIf { it.childChatId == currentChat.id }
            } else {
                key(currentChat.id, repository) {
                    remember { repository.observeByChildChatId(currentChat.id) }
                        .collectAsState(initial = null)
                        .value
                        ?.takeIf { it.childChatId == currentChat.id }
                }
            }
        val agentName =
            remember(run?.agentConfigSnapshot, run?.agentProfileId) {
                resolveSubagentAgentName(run)
            }
        val parentTitle = if (run?.parentChatId == managementParentChatId) managementParentTitle
            else headerChatTitle(actualViewModel, run?.parentChatId) ?: run?.parentChatId ?: currentChat.parentChatId.orEmpty()
        SubagentChatHeader(
            modifier = modifier,
            title = run?.title ?: currentChat.title,
            parentTitle = parentTitle,
            agentName = agentName,
            siblingRuns = parentRuns,
            currentChildChatId = currentChat.id,
            transparent = chatHeaderTransparent,
            onBackToParent = {
                if (isHiddenReadingAuditRun) {
                    onExitHiddenReadingAuditRun()
                } else {
                    (run?.parentChatId ?: currentChat.parentChatId)
                        ?.let { parentChatId ->
                            actualViewModel.switchChat(parentChatId, scrollToBottom = false)
                        }
                }
            },
            onSwitchSubagent = { childChatId ->
                if (onPickRecord != null) {
                    onPickRecord(childChatId)
                } else if (isHiddenReadingAuditRun) {
                    ReadingCompanionAudit.carryReturnChat(
                        fromAuditChildChatId = currentChat.id,
                        toAuditChildChatId = childChatId,
                    )
                    actualViewModel.switchChatLocally(
                        childChatId,
                        scrollToBottom = false,
                    )
                } else {
                    actualViewModel.switchChat(childChatId, scrollToBottom = false)
                }
            },
            onManageSubagents = if (recordOnly) null else { { showSubagentManager = true } },
            reviewCount = permissionReviewCount,
            currentWindowSize = currentWindowSize,
            maxWindowSizeInK = maxWindowSizeInK,
            inputTokenCount = inputTokenCount,
            outputTokenCount = outputTokenCount,
            costChatId = currentChat.id,
            loadCost = actualViewModel::estimateConversationCost,
        )
        return
    }

    val characterCardManager = remember { CharacterCardManager.getInstance(context) }
    val characterGroupCardManager = remember { CharacterGroupCardManager.getInstance(context) }
    val activePromptManager = remember { ActivePromptManager.getInstance(context) }
    val userPreferencesManager = remember { UserPreferencesManager.getInstance(context) }
    val activePrompt by activePromptManager.activePromptFlow.collectAsState(
        initial = ActivePrompt.CharacterCard(CharacterCardManager.DEFAULT_CHARACTER_CARD_ID)
    )
    val activeCharacterCard by remember(activePrompt) {
        when (val prompt = activePrompt) {
            is ActivePrompt.CharacterCard -> characterCardManager.getCharacterCardFlow(prompt.id)
            is ActivePrompt.CharacterGroup -> flowOf(null)
        }
    }.collectAsState(initial = null)
    val activeCharacterGroup by remember(activePrompt) {
        when (val prompt = activePrompt) {
            is ActivePrompt.CharacterGroup -> characterGroupCardManager.getCharacterGroupCardFlow(prompt.id)
            is ActivePrompt.CharacterCard -> flowOf(null)
        }
    }.collectAsState(initial = null)
    val activeCardAvatarUri by remember(activeCharacterCard?.id) {
        activeCharacterCard?.id?.let { userPreferencesManager.getAiAvatarForCharacterCardFlow(it) }
            ?: flowOf(null)
    }.collectAsState(initial = null)
    val activeGroupAvatarUri by remember(activeCharacterGroup?.id) {
        activeCharacterGroup?.id?.let { userPreferencesManager.getAiAvatarForCharacterGroupFlow(it) }
            ?: flowOf(null)
    }.collectAsState(initial = null)
    val activeGroupFallbackMemberCardId = remember(activeCharacterGroup?.members) {
        val sortedMembers = activeCharacterGroup?.members?.sortedBy { it.orderIndex }.orEmpty()
        sortedMembers.firstOrNull()?.characterCardId
    }
    val activeGroupFallbackMemberAvatarUri by remember(activeGroupFallbackMemberCardId) {
        activeGroupFallbackMemberCardId?.let { userPreferencesManager.getAiAvatarForCharacterCardFlow(it) }
            ?: flowOf(null)
    }.collectAsState(initial = null)
    val activeCharacterAvatarUri =
        when (activePrompt) {
            is ActivePrompt.CharacterGroup -> activeGroupAvatarUri ?: activeGroupFallbackMemberAvatarUri
            is ActivePrompt.CharacterCard -> activeCardAvatarUri
        }

    val activeStreamingChatIds by actualViewModel.activeStreamingChatIds.collectAsState()
    val isFloatingMode by actualViewModel.isFloatingMode.collectAsState()

    val permissionLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.RequestPermission()
        ) { isGranted ->
            if (isGranted) {
                actualViewModel.launchWindowFloatingModeAfterMicPermissionGranted(
                    colorScheme = colorScheme,
                    typography = typography,
                    moveTaskToBackOnReady = true
                )
            } else {
                actualViewModel.showToast(context.getString(R.string.microphone_permission_denied))
            }
        }


    val launchFloatingWindow = useFloatingWindowLauncher(actualViewModel, permissionLauncher)

    Row(
            modifier =
                    modifier
                            .fillMaxWidth()
                            .background(
                                    if (chatHeaderTransparent) Color.Transparent
                                    else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                            )
                            .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ChatHeader(
                showChatHistorySelector = showChatHistorySelector,
                onToggleChatHistorySelector = { actualViewModel.toggleChatHistorySelector() },
                modifier = Modifier.weight(1f),
                isFloatingMode = isFloatingMode,
                onLaunchFloatingWindow = launchFloatingWindow,
                historyIconColor = chatHeaderHistoryIconColor,
                pipIconColor = chatHeaderPipIconColor,
                runningTaskCount = activeStreamingChatIds.size,
                activeCharacterName = activeCharacterGroup?.name ?: activeCharacterCard?.name ?: "",
                activeCharacterAvatarUri = activeCharacterAvatarUri,
                 onCharacterClick = onCharacterSwitcherClick
        )

        if (parentRuns.isNotEmpty() || permissionReviewCount > 0) {
            SubagentManageButton(
                hasActiveRun = hasActiveRun,
                reviewCount = permissionReviewCount,
                onClick = { showSubagentManager = true },
            )
        }

        TokenUsageRing(
            currentWindowSize = currentWindowSize,
            inputTokenCount = inputTokenCount,
            outputTokenCount = outputTokenCount,
            maxWindowSizeInK = maxWindowSizeInK,
            costChatId = currentChatId,
            loadCost = actualViewModel::estimateConversationCost,
            onEditContext = { actualViewModel.openContextEditor() },
        )
    }
}

@Composable
private fun TokenUsageRing(
    currentWindowSize: Long,
    inputTokenCount: Long,
    outputTokenCount: Long,
    maxWindowSizeInK: Float,
    costChatId: String?,
    loadCost: suspend (String) -> com.ai.assistance.operit.data.stats.ChatCostEstimate,
    modifier: Modifier = Modifier,
    onEditContext: (() -> Unit)? = null,
) {
    // 统计信息
    val maxWindowSize = (maxWindowSizeInK * 1024).toLong().coerceAtLeast(0L)
    val totalTokenCount = inputTokenCount + outputTokenCount
    val contextUsagePercentage =
        if (maxWindowSize > 0) {
            ((currentWindowSize.toDouble() / maxWindowSize.toDouble()) * 100.0)
                .coerceAtMost(999.0)
                .toFloat()
        } else {
            0f
        }

    // 使用一个状态来跟踪是否显示详细信息
    val (showDetailedStats, setShowDetailedStats) = remember { mutableStateOf(false) }
    var cost by remember(costChatId) {
        mutableStateOf<com.ai.assistance.operit.data.stats.ChatCostEstimate?>(null)
    }
    var costFailed by remember(costChatId) { mutableStateOf(false) }
    LaunchedEffect(showDetailedStats, costChatId, inputTokenCount, outputTokenCount) {
        if (showDetailedStats && costChatId != null) {
            costFailed = false
            try {
                cost = loadCost(costChatId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                cost = null
                costFailed = true
            }
        }
    }

    Box(modifier) {
        // 主要显示（圆环进度）
        val progress = (contextUsagePercentage / 100f).coerceIn(0f, 1f)
        val animatedProgress by animateFloatAsState(targetValue = progress, label = "TokenProgressAnimation")
        val progressColor = when {
            contextUsagePercentage > 90 -> MaterialTheme.colorScheme.error
            contextUsagePercentage > 75 -> MaterialTheme.colorScheme.tertiary
            else -> MaterialTheme.colorScheme.primary
        }

        Box(
            modifier = Modifier
                .clickable { setShowDetailedStats(!showDetailedStats) }
                .size(32.dp)
                .padding(3.dp),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(
                progress = animatedProgress,
                modifier = Modifier.fillMaxSize(),
                color = progressColor,
                strokeWidth = 3.dp,
                trackColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            )
            Text(
                text = "${contextUsagePercentage.toInt()}",
                style = MaterialTheme.typography.labelSmall,
                fontSize = 9.sp,
                fontWeight = FontWeight.Bold,
                color = progressColor
            )
        }

        // 简化的下拉框
        DropdownMenu(
            expanded = showDetailedStats,
            onDismissRequest = { setShowDetailedStats(false) },
            modifier =
                Modifier.width(IntrinsicSize.Min)
                    .background(MaterialTheme.colorScheme.surface)
        ) {
            DropdownMenuItem(
                text = {
                    Text(when {
                        cost != null -> stringResource(
                            if (cost!!.incomplete) R.string.chat_estimated_cost_partial else R.string.chat_estimated_cost,
                            String.format(java.util.Locale.ROOT, "%.4f", cost!!.cny),
                        )
                        costFailed -> stringResource(R.string.chat_estimated_cost_unavailable)
                        else -> stringResource(R.string.chat_estimated_cost_loading)
                    })
                },
                onClick = {},
                enabled = false,
            )
            DropdownMenuItem(
                text = { Text(stringResource(R.string.context_window, currentWindowSize)) },
                onClick = {},
                enabled = false
            )
            if (onEditContext != null) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.chat_context_current)) },
                    onClick = { setShowDetailedStats(false); onEditContext() },
                )
            }

            DropdownMenuItem(
                text = { Text(stringResource(R.string.input_tokens, inputTokenCount)) },
                onClick = {},
                enabled = false
            )
            DropdownMenuItem(
                text = {
                    Text(stringResource(R.string.output_tokens, outputTokenCount))
                },
                onClick = {},
                enabled = false
            )
            DropdownMenuItem(
                text = {
                    Text(
                        stringResource(R.string.total_tokens, totalTokenCount),
                        style =
                            MaterialTheme.typography.bodyMedium.copy(
                                fontWeight =
                                    androidx.compose.ui.text.font
                                        .FontWeight.Bold
                            ),
                        color = MaterialTheme.colorScheme.primary
                    )
                },
                onClick = {},
                enabled = false
            )
        }
    }
}

@Composable
private fun SubagentChatHeader(
    title: String,
    parentTitle: String,
    agentName: String,
    siblingRuns: List<com.ai.assistance.operit.data.model.SubagentRunEntity>,
    currentChildChatId: String,
    transparent: Boolean,
    onBackToParent: () -> Unit,
    onSwitchSubagent: (String) -> Unit,
    /** Null on a read-only record: no button to stop, archive or restore runs. */
    onManageSubagents: (() -> Unit)?,
    reviewCount: Int,
    currentWindowSize: Long,
    maxWindowSizeInK: Float,
    inputTokenCount: Long,
    outputTokenCount: Long,
    costChatId: String?,
    loadCost: suspend (String) -> com.ai.assistance.operit.data.stats.ChatCostEstimate,
    modifier: Modifier = Modifier,
) {
    var showSwitcher by rememberSaveable { mutableStateOf(false) }
    val visibleRuns = remember(siblingRuns) {
        siblingRuns.filter { it.archivedAt == null }
    }
    val hasActiveRun = remember(visibleRuns) {
        visibleRuns.any { it.isActiveSubagentRun() }
    }
    if (showSwitcher) {
        SubagentSwitcherSheet(
            runs = siblingRuns,
            currentChildChatId = currentChildChatId,
            onSelect = { run ->
                showSwitcher = false
                onSwitchSubagent(run.childChatId)
            },
            onDismiss = { showSwitcher = false },
        )
    }
    Row(
        modifier =
            modifier
                .fillMaxWidth()
                .background(
                    if (transparent) {
                        Color.Transparent
                    } else {
                        MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f)
                    }
                )
                .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onBackToParent) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = stringResource(R.string.subagent_return_to_parent),
            )
        }
        SubagentHeaderTitle(
            parentTitle = parentTitle,
            agentName = agentName,
            taskTitle = title,
            onClick = { showSwitcher = true },
            modifier = Modifier.weight(1f),
        )
        if (onManageSubagents != null) {
            SubagentManageButton(
                hasActiveRun = hasActiveRun,
                reviewCount = reviewCount,
                onClick = onManageSubagents,
            )
        }
        TokenUsageRing(
            currentWindowSize = currentWindowSize,
            inputTokenCount = inputTokenCount,
            outputTokenCount = outputTokenCount,
            maxWindowSizeInK = maxWindowSizeInK,
            modifier = Modifier.padding(start = 8.dp),
            costChatId = costChatId,
            loadCost = loadCost,
        )
    }
}

@Composable
fun StatItem(label: String, value: String, isHighlighted: Boolean = false) {
    Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
    ) {
        Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.7f)
        )
        Text(
                text = value,
                style =
                        MaterialTheme.typography.labelMedium.copy(
                                fontWeight =
                                        if (isHighlighted)
                                                androidx.compose.ui.text.font.FontWeight.Bold
                                        else androidx.compose.ui.text.font.FontWeight.Normal
                        ),
                color =
                        if (isHighlighted) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurface
        )
    }
}
