package com.ai.assistance.operit.ui.common.markdown

import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatMarkupRegex
import android.widget.ImageView
import androidx.collection.LruCache
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import com.ai.assistance.operit.R
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.TextUnit.Companion.Unspecified
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.ai.assistance.operit.ui.common.displays.LatexCache
import com.ai.assistance.operit.util.markdown.MarkdownNode
import com.ai.assistance.operit.util.markdown.MarkdownNodeStable
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.util.markdown.SmartString
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.StreamInterceptor
import com.ai.assistance.operit.util.stream.share
import com.ai.assistance.operit.util.stream.splitBy as streamSplitBy
import com.ai.assistance.operit.util.stream.stream
import com.ai.assistance.operit.util.streamnative.nativeMarkdownSplitByBlock
import com.ai.assistance.operit.util.streamnative.nativeMarkdownSplitByInline
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.noties.jlatexmath.JLatexMathDrawable

private const val TAG = "MarkdownRenderer"
private const val RENDER_INTERVAL_MS = 200L // 渲染间隔 0.2 秒
private const val FADE_IN_DURATION_MS = 800 // 淡入动画持续时间
// 一批新增节点超过这个数量，要么是渲染器在追赶一段已经存在的内容（打开正在运行的会话、
// 切回正在流式的消息），要么是实时输出恰好在一个批次里冒出好几块；两种情况逐块播放 800ms
// 入场动画都会变成"方块陆续冒出来"。只有零星新增才播放入场动画。
private const val MAX_ANIMATED_NODES_PER_FLUSH = 2
private const val MAX_CONSECUTIVE_RENDERED_NEWLINES = 2

internal enum class MarkdownRenderMode {
    STREAMING,
    STATIC,
}

internal val LocalMarkdownRenderMode = compositionLocalOf { MarkdownRenderMode.STATIC }
internal val LocalDecodeProviderReasoningEntities = compositionLocalOf { false }

private data class PendingLineBreakState(
    val count: Int = 0,
    val lastWasCarriageReturn: Boolean = false,
)

private fun appendPendingLineBreaks(
    parentNode: MarkdownNode,
    childNode: MarkdownNode,
    count: Int,
) {
    if (parentNode.content.isEmpty()) {
        return
    }

    repeat(count.coerceIn(0, MAX_CONSECUTIVE_RENDERED_NEWLINES)) {
        parentNode.content + '\n'
        childNode.content + '\n'
    }
}

private fun accumulatePendingLineBreak(
    state: PendingLineBreakState,
    char: Char,
): PendingLineBreakState {
    val normalizedCount = state.count.coerceIn(0, MAX_CONSECUTIVE_RENDERED_NEWLINES)
    if (char == '\n' && state.lastWasCarriageReturn && normalizedCount > 0) {
        return PendingLineBreakState(
            count = normalizedCount,
            lastWasCarriageReturn = false,
        )
    }

    return PendingLineBreakState(
        count = (normalizedCount + 1).coerceAtMost(MAX_CONSECUTIVE_RENDERED_NEWLINES),
        lastWasCarriageReturn = char == '\r',
    )
}

private fun appendInlineChunk(
    parentNode: MarkdownNode,
    getOrCreateChildNode: () -> MarkdownNode,
    chunk: String,
    pendingLineBreakState: PendingLineBreakState,
): PendingLineBreakState {
    var state =
        PendingLineBreakState(
            count = pendingLineBreakState.count.coerceIn(0, MAX_CONSECUTIVE_RENDERED_NEWLINES),
            lastWasCarriageReturn =
                pendingLineBreakState.lastWasCarriageReturn && pendingLineBreakState.count > 0,
        )

    for (char in chunk) {
        val isCurrentCharNewline = char == '\n' || char == '\r'
        if (isCurrentCharNewline) {
            state = accumulatePendingLineBreak(state, char)
            continue
        }

        val childNode = getOrCreateChildNode()
        if (state.count > 0) {
            appendPendingLineBreaks(
                parentNode = parentNode,
                childNode = childNode,
                count = state.count,
            )
            state = PendingLineBreakState()
        }

        parentNode.content + char
        childNode.content + char
    }

    return state
}

/**
 * Settles [node], a '$' or '\(' group of [parent] shown as text so far: a formula when
 * [com.ai.assistance.operit.util.markdown.InlineLatexRule] says so ([next] is the character after
 * it, null at the end); otherwise (a price) its text after the first character is read again as
 * ordinary Markdown, so a link or bold on that line still works. Returns whether it changed.
 */
private fun settleInlineLatex(parent: MarkdownNode, node: MarkdownNode, next: Char?): Boolean {
    val index = parent.children.lastIndexOf(node)
    if (index == -1) return false
    val whole = node.content.toString()
    // Line breaks carried over from before the group are layout, not part of it.
    val lead = whole.takeWhile { it == '\n' || it == '\r' }
    val text = whole.substring(lead.length)
    val leadNodes =
        if (lead.isEmpty()) emptyList()
        else listOf(MarkdownNode(type = MarkdownProcessorType.PLAIN_TEXT, initialContent = lead))
    if (com.ai.assistance.operit.util.markdown.InlineLatexRule.isFormula(text, next)) {
        parent.children.removeAt(index)
        parent.children.addAll(index,
            leadNodes + MarkdownNode(type = MarkdownProcessorType.INLINE_LATEX, initialContent = text))
        return true
    }
    if (text.length < 2) return false
    val rest = com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitter.parseInlineToStableNodes(text.substring(1), next)
    // All plain: it already shows right as it is.
    if (rest.all { it.type == MarkdownProcessorType.PLAIN_TEXT }) return false
    parent.children.removeAt(index)
    parent.children.addAll(index,
        leadNodes + MarkdownNode(type = MarkdownProcessorType.PLAIN_TEXT, initialContent = text.take(1)) +
            rest.map { MarkdownNode(type = it.type, initialContent = it.content) })
    return true
}

/**
 * The character in the message right after a '$' group, from the first [chunk] of the group after
 * it: only plain text keeps its first character; others (bold, links) start with a delimiter the
 * splitter left out, which is never a digit. Null while the chunk is still empty.
 */
private fun characterAfterLatex(type: MarkdownProcessorType, chunk: String): Char? =
    if (type == MarkdownProcessorType.PLAIN_TEXT) chunk.firstOrNull() else '*'

private fun canMergeWithHtmlBreak(node: MarkdownNode?): Boolean {
    return node?.type == MarkdownProcessorType.PLAIN_TEXT
}

private fun appendHtmlBreakNode(
    nodes: SnapshotStateList<MarkdownNode>,
    count: Int = 1,
) {
    repeat(count.coerceIn(0, MAX_CONSECUTIVE_RENDERED_NEWLINES)) {
        nodes.add(MarkdownNode(type = MarkdownProcessorType.HTML_BREAK, initialContent = "\n"))
    }
}

private fun appendHtmlBreakNode(
    nodes: MutableList<MarkdownNode>,
    count: Int = 1,
) {
    repeat(count.coerceIn(0, MAX_CONSECUTIVE_RENDERED_NEWLINES)) {
        nodes.add(MarkdownNode(type = MarkdownProcessorType.HTML_BREAK, initialContent = "\n"))
    }
}

/**
 * Converts a mutable [MarkdownNode] to an immutable, stable [MarkdownNodeStable].
 * This function is recursive and converts the entire node tree.
 */
internal fun MarkdownNode.toStableNode(): MarkdownNodeStable {
    return MarkdownNodeStable(
        type = this.type,
        content = this.content.toString(),
        children = this.children.map { it.toStableNode() }
    )
}

private fun areRenderNodesSynchronized(
    nodes: SnapshotStateList<MarkdownNode>,
    renderNodes: SnapshotStateList<MarkdownNodeStable>,
    conversionCache: MutableMap<Int, Pair<Int, MarkdownNodeStable>>,
): Boolean {
    if (nodes.isEmpty() || nodes.size != renderNodes.size) {
        return false
    }

    nodes.forEachIndexed { index, sourceNode ->
        val contentLength = sourceNode.content.length
        val cached = conversionCache[index]
        val freshStableNode = sourceNode.toStableNode()
        val stableNode =
            if (cached != null && cached.first == contentLength && cached.second == freshStableNode) {
                cached.second
            } else {
                freshStableNode.also {
                    conversionCache[index] = contentLength to it
                }
            }

        if (renderNodes[index] != stableNode) {
            return false
        }
    }

    return true
}

// XML内容渲染器接口，用于自定义XML渲染
interface XmlContentRenderer {
    @Composable
    fun RenderXmlContent(
        xmlContent: String,
        modifier: Modifier,
        textColor: Color,
        xmlStream: Stream<String>?,
        renderInstanceKey: Any?
    )
}

data class ToolXmlRenderInstanceKey(
    val stableKey: Any?,
    val invocationIndex: Int,
)

/** Build once for the whole message; expanding N tools must not rescan N prefixes. */
internal fun toolInvocationIndices(nodes: List<MarkdownNodeStable>): List<Int?> {
    var invocationIndex = 0
    return nodes.map { node ->
        if (node.type == MarkdownProcessorType.XML_BLOCK && ChatMarkupRegex.isToolCall(node.content)) {
            invocationIndex++
        } else {
            null
        }
    }
}

@Composable
fun XmlContentRenderer.RenderXmlContent(
    xmlContent: String,
    modifier: Modifier,
    textColor: Color,
    renderInstanceKey: Any? = null
) {
    RenderXmlContent(xmlContent, modifier, textColor, null, renderInstanceKey)
}

// 默认XML渲染器
class DefaultXmlRenderer : XmlContentRenderer {
    @Composable
    override fun RenderXmlContent(
        xmlContent: String,
        modifier: Modifier,
        textColor: Color,
        xmlStream: Stream<String>?,
        renderInstanceKey: Any?
    ) {
        val xmlBlockDesc = stringResource(R.string.xml_block)
        
        Surface(
                modifier = modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp)
                    .semantics { contentDescription = xmlBlockDesc },
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.1f),
                shape = RoundedCornerShape(4.dp)
        ) {
            Column(
                    modifier =
                            Modifier.fillMaxWidth()
                                    .padding(2.dp)
                                    .border(
                                            width = 1.dp,
                                            color =
                                                    MaterialTheme.colorScheme.outline.copy(
                                                            alpha = 0.5f
                                                    ),
                                            shape = RoundedCornerShape(2.dp)
                                    )
                                    .padding(8.dp)
            ) {
                Text(
                        text = stringResource(R.string.xml_content),
                        style = MaterialTheme.typography.titleSmall,
                        color = textColor,
                        fontWeight = FontWeight.Bold
                )

                Text(
                        text = xmlContent,
                        style =
                                MaterialTheme.typography.bodyMedium.copy(
                                        fontFamily = FontFamily.Monospace
                                ),
                        color = textColor,
                        modifier = Modifier.padding(top = 4.dp)
                )
            }
        }
    }
}

/** 扩展函数：去除字符串首尾的所有空白字符（包括空格、制表符、换行符等） 与标准trim()相比，这个函数更明确地处理所有类型的空白字符 */
private fun String.trimAll(): String {
    return this.trim { it.isWhitespace() }
}

/**
 * StreamMarkdownRenderer的状态类
 * 用于在流式渲染和静态渲染之间共享状态，避免切换时重新计算
 */
@Stable
class StreamMarkdownRendererState(messageKey: String? = null) {
    /**
     * The static renderer's identity for one message ([messageKey]). Its text can change while it
     * is shown (a running subagent's record is read again every few seconds); the same identity
     * keeps what the reader opened open and the page where it was, instead of building it all
     * again, and stays the same when the message scrolls away and back. Null: by its text.
     */
    internal val staticId: String? = messageKey?.let { "static-renderer-m$it" }
    // 原始数据收集列表
    val nodes = mutableStateListOf<MarkdownNode>()
    // 用于UI渲染的列表
    val renderNodes = mutableStateListOf<MarkdownNodeStable>()
    // 节点动画状态映射表
    val nodeAnimationStates = mutableStateMapOf<String, Boolean>()
    // 缓存转换后的稳定节点，避免不必要的对象创建
    val conversionCache = mutableStateMapOf<Int, Pair<Int, MarkdownNodeStable>>()
    // 保存流式渲染收集的完整内容，用于切换时判断是否需要重新解析
    val collectedContent = SmartString()
    // XML 节点对应的子流（仅流式渲染有效）
    val xmlNodeStreams = mutableStateMapOf<Int, Stream<String>>()
    // 标记流式 Markdown 解析是否自然结束；若因切换静态而被取消，则不能信任现有节点
    var streamParsingCompletedSuccessfully: Boolean = false
    // 渲染器ID
    var rendererId: String = ""
        private set
    
    /**
     * 更新渲染器ID
     */
    fun updateRendererId(id: String) {
        rendererId = id
    }
    
    /**
     * 重置所有状态（用于切换内容源时）
     */
    fun reset() {
        nodes.clear()
        renderNodes.clear()
        nodeAnimationStates.clear()
        conversionCache.clear()
        collectedContent.clear()
        xmlNodeStreams.clear()
        streamParsingCompletedSuccessfully = false
    }
}

/** 高性能流式Markdown渲染组件 通过Jetpack Compose实现，支持流式渲染Markdown内容 使用Stream处理系统，实现高效的异步处理 */
@Composable
fun StreamMarkdownRenderer(
        markdownStream: Stream<Char>,
        modifier: Modifier = Modifier,
        textColor: Color = LocalContentColor.current,
        fontSize: TextUnit = Unspecified,
        backgroundColor: Color = MaterialTheme.colorScheme.surface,
        onLinkClick: ((String) -> Unit)? = null,
        xmlRenderer: XmlContentRenderer = remember { DefaultXmlRenderer() },
        nodeGrouper: MarkdownNodeGrouper = NoopMarkdownNodeGrouper,
        state: StreamMarkdownRendererState? = null,
        enableDialogs: Boolean = true,
        fillMaxWidth: Boolean = true,
        decodeProviderReasoningEntities: Boolean = false,
) {
    // 使用传入的state或创建新的state
    val rendererState = state ?: remember { StreamMarkdownRendererState() }
    
    // 原始数据收集列表
    val nodes = rendererState.nodes
    // 用于UI渲染的列表
    val renderNodes = rendererState.renderNodes
    // 节点动画状态映射表
    val nodeAnimationStates = rendererState.nodeAnimationStates
    // 用于在`finally`块中启动协程
    val scope = rememberCoroutineScope()
    // 缓存转换后的稳定节点，避免不必要的对象创建
    val conversionCache = rendererState.conversionCache
    // XML 节点子流映射
    val xmlNodeStreams = rendererState.xmlNodeStreams

    // 当流实例变化时，获得一个稳定的渲染器ID
    val rendererId = remember(markdownStream) { 
        val id = "renderer-${System.identityHashCode(markdownStream)}"
        rendererState.updateRendererId(id)
        id
    }

    val batchUpdater =
        remember(rendererId) {
            BatchNodeUpdater(
                nodes = nodes,
                renderNodes = renderNodes,
                conversionCache = conversionCache,
                nodeAnimationStates = nodeAnimationStates,
                xmlNodeStreams = xmlNodeStreams,
                rendererId = rendererId,
                scope = scope,
            )
        }

    // 创建一个中间流，用于拦截和批处理渲染更新
    // Owned by the parser worker; publish to renderer state only after collection has joined.
    val parsedContent = remember(markdownStream) { SmartString() }
    val interceptedStream =
            remember(markdownStream) {
                // 移除时间计算变量和日志
                // 先创建拦截器
                val processor =
                        StreamInterceptor<Char, Char>(
                                sourceStream = markdownStream,
                                onEach = { it } // 先使用简单的转发函数，后面再设置
                        )

                // 设置拦截器的onEach函数
                processor.setOnEach { char ->
                    // 收集字符到 state 的 collectedContent
                    parsedContent + char
                    char
                }

                processor.interceptedStream
            }

    // 处理Markdown流的变化
    LaunchedEffect(interceptedStream) {
        // 移除时间计算变量和日志

        // 重置状态
        batchUpdater.cancelPending()
        rendererState.reset()
        parsedContent.clear()

        try {
            var pendingHtmlBreakCount = 0
            interceptedStream.nativeMarkdownSplitByBlock(flushIntervalMs = RENDER_INTERVAL_MS).collect { blockGroup ->
                val blockType = blockGroup.tag ?: MarkdownProcessorType.PLAIN_TEXT

                if (blockType == MarkdownProcessorType.HTML_BREAK) {
                    if (canMergeWithHtmlBreak(nodes.lastOrNull())) {
                        pendingHtmlBreakCount =
                            (pendingHtmlBreakCount + 1).coerceAtMost(MAX_CONSECUTIVE_RENDERED_NEWLINES)
                    } else {
                        appendHtmlBreakNode(nodes)
                        batchUpdater.requestUpdate()
                    }
                    return@collect
                }

                if (blockType == MarkdownProcessorType.HORIZONTAL_RULE) {
                    if (pendingHtmlBreakCount > 0) {
                        appendHtmlBreakNode(nodes, pendingHtmlBreakCount)
                    }
                    nodes.add(MarkdownNode(type = blockType, initialContent = "---"))
                    batchUpdater.requestUpdate()
                    pendingHtmlBreakCount = 0
                    return@collect
                }

                val isLatexBlock = blockType == MarkdownProcessorType.BLOCK_LATEX
                val tempBlockType =
                    if (isLatexBlock) MarkdownProcessorType.PLAIN_TEXT else blockType

                val isInlineContainer =
                    tempBlockType != MarkdownProcessorType.CODE_BLOCK &&
                        tempBlockType != MarkdownProcessorType.BLOCK_LATEX &&
                        tempBlockType != MarkdownProcessorType.TABLE &&
                        tempBlockType != MarkdownProcessorType.XML_BLOCK

                val mergeWithPrevious =
                    pendingHtmlBreakCount > 0 &&
                        tempBlockType == MarkdownProcessorType.PLAIN_TEXT &&
                        canMergeWithHtmlBreak(nodes.lastOrNull())

                if (pendingHtmlBreakCount > 0 && !mergeWithPrevious) {
                    appendHtmlBreakNode(nodes, pendingHtmlBreakCount)
                    batchUpdater.requestUpdate()
                    pendingHtmlBreakCount = 0
                }

                val newNode =
                    if (mergeWithPrevious) {
                        nodes.last()
                    } else {
                        MarkdownNode(type = tempBlockType).also {
                            nodes.add(it)
                            batchUpdater.requestUpdate()
                        }
                    }
                val nodeIndex = nodes.lastIndex
                val blockStream: Stream<String> =
                    if (tempBlockType == MarkdownProcessorType.XML_BLOCK) {
                        blockGroup.stream.share(scope = scope, replay = Int.MAX_VALUE)
                    } else {
                        blockGroup.stream
                    }

                if (tempBlockType == MarkdownProcessorType.XML_BLOCK) {
                    xmlNodeStreams[nodeIndex] = blockStream
                    batchUpdater.requestUpdate()
                }

                if (isInlineContainer) {
                    var pendingLineBreakState = PendingLineBreakState(count = pendingHtmlBreakCount)
                    // A '$' group waits for the next character to know it is a formula ("$20–$30" is not).
                    var pendingLatex: MarkdownNode? = null

                    blockStream.nativeMarkdownSplitByInline(flushIntervalMs = RENDER_INTERVAL_MS).collect { inlineGroup ->
                        val originalInlineType = inlineGroup.tag ?: MarkdownProcessorType.PLAIN_TEXT
                        val isInlineLatex = originalInlineType == MarkdownProcessorType.INLINE_LATEX
                        val tempInlineType =
                            if (isInlineLatex) MarkdownProcessorType.PLAIN_TEXT else originalInlineType

                        var childNode: MarkdownNode? = null

                        inlineGroup.stream.collect { chunk ->
                            val after = characterAfterLatex(originalInlineType, chunk)
                            if (after != null) pendingLatex?.let { waiting ->
                                pendingLatex = null
                                if (settleInlineLatex(newNode, waiting, after)) batchUpdater.requestStructuralUpdate(nodeIndex)
                            }
                            pendingLineBreakState =
                                appendInlineChunk(
                                    parentNode = newNode,
                                    getOrCreateChildNode = {
                                        childNode
                                            ?: if (
                                                mergeWithPrevious && !isInlineLatex &&
                                                    tempInlineType == MarkdownProcessorType.PLAIN_TEXT &&
                                                    newNode.children.lastOrNull()?.type == MarkdownProcessorType.PLAIN_TEXT
                                            ) {
                                                newNode.children.last().also { childNode = it }
                                            } else {
                                                MarkdownNode(type = tempInlineType).also {
                                                    childNode = it
                                                    newNode.children.add(it)
                                                }
                                            }
                                    },
                                    chunk = chunk,
                                    pendingLineBreakState = pendingLineBreakState,
                                )
                            batchUpdater.requestUpdate()
                        }

                        if (isInlineLatex && childNode != null) pendingLatex = childNode

                        if (childNode != null &&
                            childNode!!.content.toString().trimAll().isEmpty() &&
                            originalInlineType == MarkdownProcessorType.PLAIN_TEXT
                        ) {
                            val lastIndex = newNode.children.lastIndex
                            if (lastIndex >= 0 && newNode.children[lastIndex] == childNode) {
                                newNode.children.removeAt(lastIndex)
                                batchUpdater.requestStructuralUpdate(nodeIndex)
                            }
                        }
                    }
                    pendingLatex?.let { waiting ->
                        if (settleInlineLatex(newNode, waiting, null)) batchUpdater.requestStructuralUpdate(nodeIndex)
                    }
                } else {
                    blockStream.collect { contentChunk ->
                        batchUpdater.appendBlockChunk(newNode, contentChunk)
                    }
                }

                if (isLatexBlock) {
                    val latexContent = newNode.content.toString()
                    val latexNode =
                        MarkdownNode(type = MarkdownProcessorType.BLOCK_LATEX, initialContent = latexContent)
                    nodes[nodeIndex] = latexNode
                    batchUpdater.requestStructuralUpdate(nodeIndex)
                }

                pendingHtmlBreakCount = 0
            }
            rendererState.collectedContent.replace(parsedContent.toString())
            rendererState.streamParsingCompletedSuccessfully = true
        } catch (e: CancellationException) {
            rendererState.streamParsingCompletedSuccessfully = false
            throw e
        } catch (e: Exception) {
            rendererState.streamParsingCompletedSuccessfully = false
            AppLogger.e(TAG, "【流渲染】Markdown流处理异常: ${e.message}", e)
        } finally {
            // 移除时间计算变量和日志
            batchUpdater.flushNow()
            // 移除最终同步耗时日志
        }
    }

    Surface(modifier = modifier, color = Color.Transparent, shape = RoundedCornerShape(4.dp)) {
        CompositionLocalProvider(
            LocalMarkdownRenderMode provides MarkdownRenderMode.STREAMING,
            LocalDecodeProviderReasoningEntities provides decodeProviderReasoningEntities,
        ) {
            key(rendererId) {
                UnifiedMarkdownCanvas(
                    nodes = renderNodes,
                    rendererId = rendererId,
                    nodeAnimationStates = nodeAnimationStates,
                    textColor = textColor,
                    fontSize = fontSize,
                    onLinkClick = onLinkClick,
                    xmlRenderer = xmlRenderer,
                    xmlStreamsByIndex = xmlNodeStreams,
                    nodeGrouper = nodeGrouper,
                    enableDialogs = enableDialogs,
                    modifier = if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier,
                    fillMaxWidth = fillMaxWidth,
                )
            }
        }
    }
}

/** A cache for parsed markdown nodes to improve performance. */
private data class PreparedMarkdownNodes(
    val nodes: List<MarkdownNode>,
    val stableNodes: List<MarkdownNodeStable>,
)

private val transcriptParseSlots = kotlinx.coroutines.sync.Semaphore(2)

internal suspend fun prepareTranscriptMarkdown(
    content: String,
    grouper: MarkdownNodeGrouper,
): TranscriptMarkdownDocument {
    transcriptParseSlots.acquire()
    try {
        return withContext(Dispatchers.Default) {
            val prepared = MarkdownNodeCache.get(content) ?: run {
                val parsed = parseMarkdownToNodes(content)
                PreparedMarkdownNodes(parsed, parsed.map { it.toStableNode() }).also {
                    MarkdownNodeCache.put(content, it)
                }
            }
            TranscriptMarkdownDocument(
                prepared.stableNodes,
                grouper.group(prepared.stableNodes, "transcript"),
                toolInvocationIndices(prepared.stableNodes),
                completedProcessEnd(prepared.stableNodes),
                com.ai.assistance.operit.ui.features.chat.components.part.parsePersistedToolExecutions(content),
                prepared.stableNodes.indices.filterTo(hashSetOf()) { index ->
                    val node = prepared.stableNodes[index]
                    node.type == MarkdownProcessorType.XML_BLOCK &&
                        !com.ai.assistance.operit.ui.features.chat.components.part.shouldRenderStandaloneToolResult(node.content)
                },
            )
        }
    } finally {
        transcriptParseSlots.release()
    }
}

private object MarkdownNodeCache {
    // Limit static markdown cache by estimated bytes instead of entry count, so
    // incrementally growing content does not retain many large historical versions.
    private val maxCacheBytes =
        (Runtime.getRuntime().maxMemory() / 64L)
            .coerceIn(256 * 1024L, 4L * 1024L * 1024L)
            .toInt()

    private val cache =
        object : LruCache<String, PreparedMarkdownNodes>(maxCacheBytes) {
            override fun sizeOf(key: String, value: PreparedMarkdownNodes): Int {
                return (estimateStringBytes(key) + 2L * estimateNodeListBytes(value.nodes))
                    .coerceAtMost(Int.MAX_VALUE.toLong())
                    .toInt()
            }
        }

    fun get(key: String): PreparedMarkdownNodes? {
        return cache.get(key)
    }

    fun put(key: String, value: PreparedMarkdownNodes) {
        fun compact(node: MarkdownNode) {
            node.content.compact()
            node.children.forEach(::compact)
        }
        value.nodes.forEach(::compact)
        cache.put(key, value)
    }

    private fun estimateNodeListBytes(nodes: List<MarkdownNode>): Long {
        var totalBytes = 64L
        nodes.forEach { node ->
            totalBytes += estimateNodeBytes(node)
        }
        return totalBytes
    }

    private fun estimateNodeBytes(node: MarkdownNode): Long {
        var totalBytes = 80L
        totalBytes += estimateStringBytes(node.content.toString())
        totalBytes += 16L * node.children.size
        node.children.forEach { child ->
            totalBytes += estimateNodeBytes(child)
        }
        return totalBytes
    }

    private fun estimateStringBytes(text: String): Long {
        return 40L + text.length.toLong() * 2L
    }
}

/**
 * 将完整的 Markdown 字符串解析为 [MarkdownNode] 树，不依赖 Compose 状态。
 * 静态渲染入口与其他需要完整 AST 的场景（如复制为纯文本）复用同一套解析语法。
 */
internal suspend fun parseMarkdownToNodes(content: String): List<MarkdownNode> {
    val builder = MarkdownNodeBuilder()
    stream { emit(content) }.nativeMarkdownSplitByBlock().collect { blockGroup ->
        val blockType = blockGroup.tag ?: MarkdownProcessorType.PLAIN_TEXT
        // A break or a rule says it all by its kind.
        if (blockType == MarkdownProcessorType.HTML_BREAK || blockType == MarkdownProcessorType.HORIZONTAL_RULE) {
            builder.add(blockType, "")
        } else {
            val text = StringBuilder()
            blockGroup.stream.collect { text.append(it) }
            builder.add(blockType, text.toString())
        }
    }
    return builder.nodes
}

/** Turns the blocks of a message, added in order, each with its whole text, into its nodes. */
internal class MarkdownNodeBuilder {
    private val parsedNodes = mutableListOf<MarkdownNode>()
    private var pendingHtmlBreakCount = 0
    val nodes: List<MarkdownNode> get() = parsedNodes

    suspend fun add(blockType: MarkdownProcessorType, blockText: String) {
        if (blockType == MarkdownProcessorType.HTML_BREAK) {
            if (canMergeWithHtmlBreak(parsedNodes.lastOrNull())) {
                pendingHtmlBreakCount =
                    (pendingHtmlBreakCount + 1).coerceAtMost(MAX_CONSECUTIVE_RENDERED_NEWLINES)
            } else {
                appendHtmlBreakNode(parsedNodes)
            }
            return
        }

        if (blockType == MarkdownProcessorType.HORIZONTAL_RULE) {
            if (pendingHtmlBreakCount > 0) {
                appendHtmlBreakNode(parsedNodes, pendingHtmlBreakCount)
            }
            parsedNodes.add(MarkdownNode(type = blockType, initialContent = "---"))
            pendingHtmlBreakCount = 0
            return
        }

        val isLatexBlock = blockType == MarkdownProcessorType.BLOCK_LATEX
        val tempBlockType =
            if (isLatexBlock) MarkdownProcessorType.PLAIN_TEXT else blockType

        val isInlineContainer =
            tempBlockType != MarkdownProcessorType.CODE_BLOCK &&
                tempBlockType != MarkdownProcessorType.BLOCK_LATEX &&
                tempBlockType != MarkdownProcessorType.TABLE &&
                tempBlockType != MarkdownProcessorType.XML_BLOCK

        val mergeWithPrevious =
            pendingHtmlBreakCount > 0 &&
                tempBlockType == MarkdownProcessorType.PLAIN_TEXT &&
                canMergeWithHtmlBreak(parsedNodes.lastOrNull())

        if (pendingHtmlBreakCount > 0 && !mergeWithPrevious) {
            appendHtmlBreakNode(parsedNodes, pendingHtmlBreakCount)
            pendingHtmlBreakCount = 0
        }

        val newNode =
            if (mergeWithPrevious) {
                parsedNodes.last()
            } else {
                MarkdownNode(type = tempBlockType).also { parsedNodes.add(it) }
            }
        val nodeIndex = parsedNodes.lastIndex

        if (isInlineContainer) {
            var pendingLineBreakState = PendingLineBreakState(count = pendingHtmlBreakCount)
            // A '$' group waits for the next character to know it is a formula ("$20–$30" is not).
            var pendingLatex: MarkdownNode? = null

            stream { emit(blockText) }.nativeMarkdownSplitByInline().collect { inlineGroup ->
                val originalInlineType = inlineGroup.tag ?: MarkdownProcessorType.PLAIN_TEXT
                val isInlineLatex = originalInlineType == MarkdownProcessorType.INLINE_LATEX
                val tempInlineType =
                    if (isInlineLatex) MarkdownProcessorType.PLAIN_TEXT else originalInlineType

                var childNode: MarkdownNode? = null

                inlineGroup.stream.collect { chunk ->
                    val after = characterAfterLatex(originalInlineType, chunk)
                    if (after != null) pendingLatex?.let { waiting ->
                        pendingLatex = null
                        settleInlineLatex(newNode, waiting, after)
                    }
                    pendingLineBreakState =
                        appendInlineChunk(
                            parentNode = newNode,
                            getOrCreateChildNode = {
                                childNode
                                    ?: if (
                                        mergeWithPrevious && !isInlineLatex &&
                                            tempInlineType == MarkdownProcessorType.PLAIN_TEXT &&
                                            newNode.children.lastOrNull()?.type == MarkdownProcessorType.PLAIN_TEXT
                                    ) {
                                        newNode.children.last().also { childNode = it }
                                    } else {
                                        MarkdownNode(type = tempInlineType).also {
                                            childNode = it
                                            newNode.children.add(it)
                                        }
                                    }
                            },
                            chunk = chunk,
                            pendingLineBreakState = pendingLineBreakState,
                        )
                }

                if (isInlineLatex && childNode != null) pendingLatex = childNode

                if (childNode != null &&
                    childNode!!.content.toString().trimAll().isEmpty() &&
                    originalInlineType == MarkdownProcessorType.PLAIN_TEXT
                ) {
                    val lastIndex = newNode.children.lastIndex
                    if (lastIndex >= 0 && newNode.children[lastIndex] == childNode) {
                        newNode.children.removeAt(lastIndex)
                    }
                }
            }
            pendingLatex?.let { settleInlineLatex(newNode, it, null) }
        } else {
            newNode.content + blockText
        }

        if (isLatexBlock) {
            val latexContent = newNode.content.toString()
            val latexNode =
                MarkdownNode(type = MarkdownProcessorType.BLOCK_LATEX, initialContent = latexContent)
            parsedNodes[nodeIndex] = latexNode
        }

        pendingHtmlBreakCount = 0
    }
}

/** 高性能静态Markdown渲染组件 接受一个完整的字符串，一次性解析和渲染，适用于静态内容显示。 */
@Composable
fun StreamMarkdownRenderer(
        content: String,
        modifier: Modifier = Modifier,
        textColor: Color = LocalContentColor.current,
        fontSize: TextUnit = Unspecified,
        backgroundColor: Color = MaterialTheme.colorScheme.surface,
        onLinkClick: ((String) -> Unit)? = null,
        xmlRenderer: XmlContentRenderer = remember { DefaultXmlRenderer() },
        nodeGrouper: MarkdownNodeGrouper = NoopMarkdownNodeGrouper,
        state: StreamMarkdownRendererState? = null,
        enableDialogs: Boolean = true,
        fillMaxWidth: Boolean = true,
        decodeProviderReasoningEntities: Boolean = false,
        collapseCompletedProcess: Boolean = false,
        responseDurationMs: Long = 0L,
) {
    val slice = LocalTranscriptMarkdownSlice.current
    if (slice != null) {
        CompositionLocalProvider(
            LocalMarkdownRenderMode provides MarkdownRenderMode.STATIC,
            LocalDecodeProviderReasoningEntities provides decodeProviderReasoningEntities,
            LocalLiveTranscript provides slice.document.live,
        ) {
            if (slice.processHeader) {
                Box(modifier) {
                    ResponseActivityHeader(responseDurationMs, slice.expanded, textColor, slice.toggle)
                }
            } else {
                UnifiedMarkdownCanvas(
                    nodes = slice.document.nodes,
                    rendererId = "static-${slice.messageKey}",
                    nodeAnimationStates = emptyMap(),
                    textColor = textColor,
                    fontSize = fontSize,
                    onLinkClick = onLinkClick,
                    xmlRenderer = xmlRenderer,
                    xmlStreamsByIndex = emptyMap(),
                    nodeGrouper = nodeGrouper,
                    enableDialogs = enableDialogs,
                    modifier = modifier.then(if (slice.indented) Modifier.padding(start = toolGroupIndent()) else Modifier),
                    fillMaxWidth = fillMaxWidth,
                    onlyItems = listOfNotNull(slice.item) + slice.extraItems,
                    preparedInvocationIndices = slice.document.invocationIndices,
                    preparedToolThinking = { slice.document.toolThinking },
                )
            }
        }
        return
    }
    // 使用传入的state或创建新的state
    val rendererState = state ?: remember(content) { StreamMarkdownRendererState() }
    
    // 使用流式版本相同的渲染器ID生成逻辑
    val rendererId = remember(content, rendererState) {
        // A state made for one message keeps its identity as the text changes.
        val id = rendererState.staticId ?: "static-renderer-${content.hashCode()}"
        rendererState.updateRendererId(id)
        id
    }

    // 使用与流式版本相同的节点列表结构
    val nodes = rendererState.nodes
    val renderNodes = rendererState.renderNodes
    // 添加节点动画状态映射表，与流式版本保持一致
    val nodeAnimationStates = rendererState.nodeAnimationStates
    // 缓存转换后的稳定节点，避免不必要的对象创建
    val conversionCache = rendererState.conversionCache
    // XML 节点子流映射（静态渲染通常为空）
    val xmlNodeStreams = rendererState.xmlNodeStreams

    fun replaceStaticNodes(prepared: PreparedMarkdownNodes) {
        rendererState.reset()
        nodes.addAll(prepared.nodes)
        renderNodes.addAll(prepared.stableNodes)
        prepared.nodes.indices.forEach { index ->
            nodeAnimationStates["static-node-$rendererId-$index"] = true
        }
    }

    // Lazy lists may measure a returning message before effects run. Restore cached
    // nodes during initialization so that its first measurement includes the body.
    val staticNodesReady = remember(content, rendererState) {
        val shouldReuseExistingNodes =
            rendererState.collectedContent.toString() == content &&
                rendererState.streamParsingCompletedSuccessfully &&
                areRenderNodesSynchronized(nodes, renderNodes, conversionCache)
        if (shouldReuseExistingNodes) {
            xmlNodeStreams.clear()
            // Cache a snapshot, not the mutable list cleared by the next stream.
            MarkdownNodeCache.put(content, PreparedMarkdownNodes(nodes.toList(), renderNodes.toList()))
            true
        } else {
            val cachedNodes = MarkdownNodeCache.get(content)
            if (cachedNodes != null) {
                replaceStaticNodes(cachedNodes)
                true
            } else {
                // A finishing/cancelled stream may already have visible nodes even
                // though its final parse is incomplete. Keep them until replacement.
                xmlNodeStreams.clear()
                false
            }
        }
    }

    var pendingStaticParse by remember(content, rendererState) { mutableStateOf(!staticNodesReady) }
    MarkdownSnapshotWork(pendingStaticParse)
    LaunchedEffect(content, rendererState) {
        if (!staticNodesReady) {
            try {
                val prepared = withContext(Dispatchers.Default) {
                    val parsed = parseMarkdownToNodes(content)
                    PreparedMarkdownNodes(parsed, parsed.map { it.toStableNode() }).also {
                        MarkdownNodeCache.put(content, it)
                    }
                }
                replaceStaticNodes(prepared)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to parse static Markdown: ${e.message}", e)
            } finally {
                pendingStaticParse = false
            }
        }
    }

    // A cold large message must not measure as zero-height: a lazy parent would then
    // compose and parse many off-screen messages before the first parse completes.
    // Many short lines (a page of a long document) count as large too.
    val pendingHeight =
        if (pendingStaticParse && renderNodes.isEmpty() && (content.length > 4096 || content.count { it == '\n' } >= 100)) {
            LocalConfiguration.current.screenHeightDp.coerceAtLeast(320).dp
        } else 0.dp
    Surface(modifier = modifier.heightIn(min = pendingHeight), color = Color.Transparent, shape = RoundedCornerShape(4.dp)) {
        CompositionLocalProvider(
            LocalMarkdownRenderMode provides MarkdownRenderMode.STATIC,
            LocalDecodeProviderReasoningEntities provides decodeProviderReasoningEntities,
        ) {
            key(rendererId) {
                UnifiedMarkdownCanvas(
                    collapseCompletedProcess = collapseCompletedProcess,
                    responseDurationMs = responseDurationMs,
                    nodes = renderNodes,
                    rendererId = rendererId,
                    nodeAnimationStates = nodeAnimationStates,
                    textColor = textColor,
                    fontSize = fontSize,
                    onLinkClick = onLinkClick,
                    xmlRenderer = xmlRenderer,
                    xmlStreamsByIndex = xmlNodeStreams,
                    nodeGrouper = nodeGrouper,
                    enableDialogs = enableDialogs,
                    modifier = if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier,
                    fillMaxWidth = fillMaxWidth,
                )
            }
        }
    }
}

/**
 * Shared Markdown node renderer. Static timeline slices render one semantic block;
 * streaming and non-timeline callers retain the full document path.
 * 
 * 优势：
 * - 使用单个Canvas绘制所有内容，大幅减少Composable数量
 * - 批量绘制，避免为每个节点创建独立的组件
 * - 更高效的流式渲染体验
 * - 只有复杂组件（代码块、表格等）才单独渲染
 */
/**
 * 独立的动画节点组件 - 隔离 alpha 动画状态，避免触发父组件重组
 * 
 * 关键优化：
 * - alpha 动画状态被隔离在这个组件内部
 * - 动画状态变化不会触发外部 Column 重组
 * - 使用 graphicsLayer 避免触发内容重组
 */
@Composable
private fun AnimatedNode(
    nodeKey: String,
    node: MarkdownNodeStable,
    index: Int,
    isVisible: Boolean,
    textColor: Color,
    fontSize: TextUnit,
    onLinkClick: ((String) -> Unit)?,
    xmlRenderer: XmlContentRenderer,
    xmlStream: Stream<String>?,
    xmlRenderInstanceKey: Any?,
    enableDialogs: Boolean,
    fillMaxWidth: Boolean,
    isLastNode: Boolean = false
) {
    if (LocalMarkdownRenderMode.current == MarkdownRenderMode.STATIC) {
        // Completed nodes are already visible. Thousands of identity graphics layers in a
        // long historical reply retain rendering resources without animating anything.
        CanvasMarkdownNodeRenderer(
            nodeKey = nodeKey,
            node = node,
            textColor = textColor,
            fontSize = fontSize,
            modifier = Modifier,
            onLinkClick = onLinkClick,
            index = index,
            xmlRenderer = xmlRenderer,
            xmlStream = xmlStream,
            xmlRenderInstanceKey = xmlRenderInstanceKey,
            enableDialogs = enableDialogs,
            fillMaxWidth = fillMaxWidth,
            isLastNode = isLastNode,
        )
        return
    }
    // alpha 动画状态在这里，变化只影响这个 Composable 的作用域
    val alpha by animateFloatAsState(
        targetValue = if (isVisible) 1f else 0f,
        animationSpec = tween(durationMillis = FADE_IN_DURATION_MS),
        label = "fadeIn-$nodeKey"
    )
    // 使用 graphicsLayer 代替 alpha modifier
    // graphicsLayer 只影响绘制层，不会触发内容的 recompose
    // CanvasMarkdownNodeRenderer 内部已经使用 key 来控制重组
    Box(modifier = Modifier.graphicsLayer { this.alpha = alpha }) {
        // 所有节点都使用CanvasMarkdownNodeRenderer
        // 它内部已经实现了Canvas绘制优化和基于内容长度的 key 控制
        CanvasMarkdownNodeRenderer(
            nodeKey = nodeKey,
            node = node,
            textColor = textColor,
            fontSize = fontSize,
            modifier = Modifier,
            onLinkClick = onLinkClick,
            index = index,
            xmlRenderer = xmlRenderer,
            xmlStream = xmlStream,
            xmlRenderInstanceKey = xmlRenderInstanceKey,
            enableDialogs = enableDialogs,
            fillMaxWidth = fillMaxWidth,
            isLastNode = isLastNode
        )
    }
}

@Composable
private fun UnifiedMarkdownCanvas(
    nodes: List<MarkdownNodeStable>,
    rendererId: String,
    nodeAnimationStates: Map<String, Boolean>,
    textColor: Color,
    fontSize: TextUnit,
    onLinkClick: ((String) -> Unit)?,
    xmlRenderer: XmlContentRenderer,
    xmlStreamsByIndex: Map<Int, Stream<String>>,
    nodeGrouper: MarkdownNodeGrouper,
    enableDialogs: Boolean,
    modifier: Modifier = Modifier,
    fillMaxWidth: Boolean = true,
    collapseCompletedProcess: Boolean = false,
    responseDurationMs: Long = 0L,
    onlyItems: List<MarkdownGroupedItem>? = null,
    preparedInvocationIndices: List<Int?>? = null,
    preparedToolThinking: (() -> ToolThinking)? = null,
) {
    // Orbit's developer view puts a call and the thinking before it on one line.
    val toolThinking = when {
        !com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows.current -> null
        preparedToolThinking != null -> preparedToolThinking()
        else -> {
            val snapshot = nodes.toList()
            remember(snapshot) { toolThinking(snapshot) }
        }
    }
    // The node list a block's index refers to, for a block that needs to know what came before it.
    CompositionLocalProvider(LocalMarkdownCanvasNodes provides nodes, LocalToolThinking provides toolThinking) {
        UnifiedMarkdownCanvasBody(
            nodes, rendererId, nodeAnimationStates, textColor, fontSize, onLinkClick, xmlRenderer,
            xmlStreamsByIndex, nodeGrouper, enableDialogs, modifier, fillMaxWidth, collapseCompletedProcess,
            responseDurationMs, onlyItems, preparedInvocationIndices,
        )
    }
}

@Composable
private fun UnifiedMarkdownCanvasBody(
    nodes: List<MarkdownNodeStable>,
    rendererId: String,
    nodeAnimationStates: Map<String, Boolean>,
    textColor: Color,
    fontSize: TextUnit,
    onLinkClick: ((String) -> Unit)?,
    xmlRenderer: XmlContentRenderer,
    xmlStreamsByIndex: Map<Int, Stream<String>>,
    nodeGrouper: MarkdownNodeGrouper,
    enableDialogs: Boolean,
    modifier: Modifier = Modifier,
    fillMaxWidth: Boolean = true,
    collapseCompletedProcess: Boolean = false,
    responseDurationMs: Long = 0L,
    onlyItems: List<MarkdownGroupedItem>? = null,
    preparedInvocationIndices: List<Int?>? = null,
) {
    val lastRenderableIndex = run {
        val idx = nodes.indexOfLast { it.content.isNotEmpty() || it.children.isNotEmpty() }
        if (idx >= 0) idx else nodes.lastIndex
    }

    fun nodeKeyForIndex(index: Int): String {
        return if (rendererId.startsWith("static-")) {
            "static-node-$rendererId-$index"
        } else {
            "node-$rendererId-$index"
        }
    }

    val nodeSnapshot = if (onlyItems != null) nodes else nodes.toList()
    val invocationIndices = preparedInvocationIndices ?: remember(nodeSnapshot) { toolInvocationIndices(nodeSnapshot) }
    val groupedItems = onlyItems ?: remember(nodeSnapshot, rendererId, nodeGrouper) {
        nodeGrouper.group(nodeSnapshot, rendererId)
    }
    val transcriptExpanded = LocalResponseProcessExpanded.current
    val processEnd =
        if (onlyItems == null && (collapseCompletedProcess || transcriptExpanded != null)) completedProcessEnd(nodes) else -1
    val expanded = androidx.compose.runtime.saveable.rememberSaveable(rendererId) {
        androidx.compose.runtime.mutableStateOf(false)
    }
    val renderItems: @Composable (List<MarkdownGroupedItem>) -> Unit = { items ->
        items.forEach { item ->
            when (item) {
                is MarkdownGroupedItem.Single -> {
                    val index = item.index
                    val node = nodes.getOrNull(index) ?: return@forEach
                    val nodeKey = nodeKeyForIndex(index)
                    key(nodeKey) {
                        // A nested renderer (thinking, tool details, etc.) owns different
                        // content and must not reuse its enclosing timeline slice.
                        CompositionLocalProvider(LocalTranscriptMarkdownSlice provides null) {
                        WithToolLead(index, nodeSnapshot) {
                        AnimatedNode(
                            nodeKey = nodeKey,
                            node = node,
                            index = index,
                            isVisible = LocalToolLead.current?.takesOver == true || nodeAnimationStates[nodeKey] ?: true,
                            textColor = textColor,
                            fontSize = fontSize,
                            onLinkClick = onLinkClick,
                            xmlRenderer = xmlRenderer,
                            xmlStream = xmlStreamsByIndex[index],
                            xmlRenderInstanceKey =
                                invocationIndices[index]?.let { invocationIndex ->
                                    ToolXmlRenderInstanceKey(nodeKey, invocationIndex)
                                } ?: nodeKey,
                            enableDialogs = enableDialogs,
                            fillMaxWidth = fillMaxWidth,
                            isLastNode = index == lastRenderableIndex,
                        )
                        }
                        }
                    }
                }

                is MarkdownGroupedItem.Group -> {
                    val groupKey = "group-$rendererId-${item.stableKey}"
                    val firstNodeKey = nodeKeyForIndex(item.startIndex)
                    key(groupKey) {
                        nodeGrouper.RenderGroup(
                            group = item,
                            nodes = nodeSnapshot,
                            invocationIndices = invocationIndices,
                            rendererId = rendererId,
                            isVisible = nodeAnimationStates[firstNodeKey] ?: true,
                            isLastNode = item.endIndexInclusive == lastRenderableIndex,
                            modifier = if (fillMaxWidth) Modifier.fillMaxWidth() else Modifier,
                            textColor = textColor,
                            onLinkClick = onLinkClick,
                            xmlRenderer = xmlRenderer,
                            xmlStreamResolver = { idx -> xmlStreamsByIndex[idx] },
                            fillMaxWidth = fillMaxWidth,
                            fontSize = fontSize,
                        )
                    }
                }
            }
        }
    }
    Column(modifier = modifier) {
        if (processEnd >= 0) {
            val processItemCount = groupedItems.takeWhile { item ->
                val itemEnd = when (item) {
                    is MarkdownGroupedItem.Single -> item.index
                    is MarkdownGroupedItem.Group -> item.endIndexInclusive
                }
                itemEnd <= processEnd
            }.size
            if (transcriptExpanded == null) ResponseActivityHeader(
                durationMs = responseDurationMs,
                expanded = expanded.value,
                textColor = textColor,
                onClick = { expanded.value = !expanded.value },
            )
            // Animate the process as one region, keeping the final answer outside its lifecycle.
            AnimatedVisibility(
                visible = transcriptExpanded ?: expanded.value,
                enter = expandVertically(tween(240), expandFrom = Alignment.Top) +
                    fadeIn(tween(180)),
                exit = shrinkVertically(tween(240), shrinkTowards = Alignment.Top) +
                    fadeOut(tween(180)),
            ) {
                Column { renderItems(groupedItems.take(processItemCount)) }
            }
            renderItems(groupedItems.drop(processItemCount))
        } else {
            renderItems(groupedItems)
        }
    }
}

/** 批量节点更新器 - 负责将原始节点列表的更新批量应用到渲染节点列表 */
internal class BatchNodeUpdater(
        private val nodes: SnapshotStateList<MarkdownNode>,
        private val renderNodes: SnapshotStateList<MarkdownNodeStable>,
        private val conversionCache: MutableMap<Int, Pair<Int, MarkdownNodeStable>>,
        private val nodeAnimationStates: MutableMap<String, Boolean>,
        private val xmlNodeStreams: MutableMap<Int, Stream<String>>,
        private val rendererId: String,
        private val scope: CoroutineScope
) {
    private val dirtyIndices = linkedSetOf<Int>()
    private val structuralIndices = linkedSetOf<Int>()
    private val pendingPasses = mutableMapOf<Int, Int>()
    private val coordinator =
        RenderBatchCoordinator(
            scope = scope,
            intervalMs = RENDER_INTERVAL_MS,
            onFlush = { performBatchUpdate(force = false) },
        )

    fun requestUpdate(nodeIndex: Int = nodes.lastIndex) {
        if (nodeIndex >= 0) {
            dirtyIndices.add(nodeIndex)
            conversionCache.remove(nodeIndex)
        }
        coordinator.requestUpdate()
    }

    fun cancelPending() {
        coordinator.cancelPending()
        dirtyIndices.clear()
        structuralIndices.clear()
        pendingPasses.clear()
    }

    fun flushNow() {
        coordinator.cancelPending()
        performBatchUpdate(force = true)
    }

    fun requestStructuralUpdate(nodeIndex: Int) {
        // Type and child-list mutations can preserve content length, so the length-keyed stable
        // node cache must be invalidated explicitly.
        structuralIndices.add(nodeIndex)
        requestUpdate(nodeIndex)
    }

    fun appendBlockChunk(node: MarkdownNode, contentChunk: String) {
        node.content + contentChunk
        requestUpdate()
    }

    private fun performBatchUpdate(force: Boolean) {
        val changed = (dirtyIndices + (renderNodes.size until nodes.size)).sorted()
        dirtyIndices.clear()
        val ready = changed.filter { index ->
            val node = nodes.getOrNull(index)
            val passes = (pendingPasses[index] ?: 0) + 1
            // Only throttle copying an already visible, large, growing block. New blocks,
            // tool XML and structural transitions keep the normal 200ms cadence.
            val publish = force || node == null || index >= renderNodes.size ||
                index in structuralIndices || passes >= snapshotRefreshPasses(node)
            if (publish) {
                pendingPasses.remove(index)
                structuralIndices.remove(index)
            } else {
                pendingPasses[index] = passes
                dirtyIndices.add(index)
            }
            publish
        }
        synchronizeRenderNodes(
            nodes,
            renderNodes,
            conversionCache,
            nodeAnimationStates,
            xmlNodeStreams,
            rendererId,
            scope,
            ready,
        )
        if (dirtyIndices.isNotEmpty()) coordinator.requestUpdate()
    }
}

/** Number of 200ms passes between full snapshots; stable earlier blocks do not contribute. */
internal fun snapshotRefreshPasses(node: MarkdownNode): Int {
    if (node.type == MarkdownProcessorType.XML_BLOCK) return 1
    fun snapshotChars(current: MarkdownNode): Long =
        current.content.length.toLong() + current.children.sumOf { snapshotChars(it) }
    return ((snapshotChars(node).coerceAtLeast(1L) - 1L) / (64 * 1024) + 1L)
        .coerceAtMost(5L).toInt()
}

/** 同步渲染节点 - 确保所有节点都被渲染 在流处理完成或出现异常时调用，确保最终状态一致 */
private fun synchronizeRenderNodes(
    nodes: SnapshotStateList<MarkdownNode>,
    renderNodes: SnapshotStateList<MarkdownNodeStable>,
    conversionCache: MutableMap<Int, Pair<Int, MarkdownNodeStable>>,
    nodeAnimationStates: MutableMap<String, Boolean>,
    xmlNodeStreams: MutableMap<Int, Stream<String>>,
    rendererId: String,
    scope: CoroutineScope,
    changedIndices: Iterable<Int> = nodes.indices,
) {
    val keysToAnimate = mutableListOf<String>()

    // 1. 更新现有节点并添加新节点
    changedIndices.forEach { i ->
        val sourceNode = nodes.getOrNull(i) ?: return@forEach
        val contentLength = sourceNode.content.length
        val cached = conversionCache[i]

        val stableNode = if (cached != null && cached.first == contentLength) {
            cached.second
        } else {
            sourceNode.toStableNode().also {
                conversionCache[i] = contentLength to it
            }
        }

        if (i < renderNodes.size) {
            // 如果节点内容发生变化，则更新
            if (renderNodes[i] != stableNode) {
                renderNodes[i] = stableNode
                // AppLogger.d(TAG, "【渲染性能】最终同步：替换节点 at index $i")
            }
        } else {
            // 添加新节点
            renderNodes.add(stableNode)
            keysToAnimate.add("node-$rendererId-$i")
        }
    }

    // 只有零星新增才准备入场动画；一次性补齐的内容直接显示，避免追赶已有转写时逐块冒出。
    if (keysToAnimate.size <= MAX_ANIMATED_NODES_PER_FLUSH) {
        keysToAnimate.forEach { nodeKey -> nodeAnimationStates[nodeKey] = false }
    }

    // 2. 如果源列表变小，则移除多余的节点
    val previousSize = renderNodes.size
    while (renderNodes.size > nodes.size) {
        renderNodes.removeAt(renderNodes.lastIndex)
    }

    // Append-only batches have no obsolete entries; avoid scanning all XML streams every tick.
    if (previousSize > nodes.size) {
        conversionCache.keys.filter { it >= nodes.size }.forEach { conversionCache.remove(it) }
        xmlNodeStreams.keys.filter { it !in nodes.indices }.forEach { xmlNodeStreams.remove(it) }
        (nodes.size until previousSize).forEach {
            nodeAnimationStates.remove("node-$rendererId-$it")
        }
    }


    // 启动所有新标记节点的动画
    if (keysToAnimate.isNotEmpty()) {
        scope.launch {
            // 等待下一帧，让 isVisible = false 的状态先生效
            delay(16.milliseconds)
            keysToAnimate.forEach { key ->
                // 检查以防万一节点在此期间被移除
                if (nodeAnimationStates.containsKey(key)) {
                    nodeAnimationStates[key] = true
                }
            }
        }
    }
}

/** 链接文字结束的 "]" 在哪，没有就是 -1；文字里的图片自己的 "]" 不算：[![图](图片地址)](https://example.com)。和 StreamMarkdownLinkPlugin 的切法一致 */
private fun linkTextEnd(linkContent: String): Int {
    var inPicture = false
    for (at in linkContent.indexOf('[') + 1 until linkContent.length) {
        when {
            linkContent[at] == '[' && at > 0 && linkContent[at - 1] == '!' -> inPicture = true
            linkContent[at] != ']' -> Unit
            inPicture -> inPicture = false
            else -> return at
        }
    }
    return -1
}

/** 链接文字里的图片换成它的说明：![图](图片地址) -> 图；图片地址里可以有成对的括号 */
private fun picturesAsWords(text: String): String {
    val closes = IntArray(text.length) { -1 }
    val open = ArrayDeque<Int>()
    text.forEachIndexed { at, c ->
        if (c == '(') open.addLast(at) else if (c == ')') open.removeLastOrNull()?.let { closes[it] = at }
    }
    val out = StringBuilder()
    var at = 0
    while (at < text.length) {
        val wordsEnd = if (text.startsWith("![", at)) text.indexOfAny(charArrayOf('[', ']'), at + 2) else -1
        val end = if (wordsEnd != -1 && text[wordsEnd] == ']' && text.getOrNull(wordsEnd + 1) == '(') closes[wordsEnd + 1] else -1
        if (end == -1) {
            out.append(text[at++])
        } else {
            out.append(text, at + 2, wordsEnd)
            at = end + 1
        }
    }
    return out.toString()
}

/** 从链接Markdown中提取链接文本 例如：从 [链接文本](https://example.com) 中提取 "链接文本"；文字里的图片用它的说明代替 */
internal fun extractLinkText(linkContent: String): String {
    val start = linkContent.indexOf('[')
    val end = linkTextEnd(linkContent)
    if (start == -1 || end == -1) return linkContent
    val text = linkContent.substring(start + 1, end)
    if ("![" !in text) return text
    return picturesAsWords(text).ifBlank { extractLinkUrl(linkContent) }
}

/** 从链接Markdown中提取链接URL 例如：从 [链接文本](https://example.com) 中提取 "https://example.com"；文字和地址里都可以有括号 */
internal fun extractLinkUrl(linkContent: String): String {
    val textEnd = linkTextEnd(linkContent)
    val end = linkContent.lastIndexOf(')')
    if (textEnd == -1 || linkContent.getOrNull(textEnd + 1) != '(' || end < textEnd) return ""
    val inside = linkContent.substring(textEnd + 2, end).trim()
    // 地址后面可以带标题：(https://example.com "标题")
    val title = inside.indices.firstOrNull { it > 0 && (inside[it] == '"' || inside[it] == '\'') && inside[it - 1].isWhitespace() }
    return if (title == null) inside else inside.substring(0, title).trimEnd()
}

/**
 * 地址带括号时，链接自己的右括号常被漏写，后面的字就算进了链接：[Foo](https://example.com/Foo_(bar) 后面的字。
 * 拆成补上右括号的链接，和后面的字；链接是完整的，或地址还没写到括号，返回 null
 */
internal fun splitOpenLink(linkContent: String): Pair<String, String>? {
    val textEnd = linkTextEnd(linkContent)
    if (textEnd == -1 || linkContent.getOrNull(textEnd + 1) != '(') return null
    val start = textEnd + 2
    // 网址里没有空白，空白后面再有右括号（比如 ":)"）也是正文的；本机文件的路径里可以有
    val web = linkContent.startsWith("http", start, ignoreCase = true)
    var open = 0
    // 地址里配好对的右括号之后，和到这里还差几个右括号
    var paired = -1
    var missing = 0
    // 地址到这里为止
    var end = -1
    var title = false
    for (at in start until linkContent.length) {
        val c = linkContent[at]
        if (c == '(') {
            open++
        } else if (c == ')') {
            if (open == 0) return null
            open--
            if (end == -1 && (paired == -1 || open == 0)) {
                paired = at + 1
                missing = open
            }
        } else if (paired != -1 && open == 0 && c.code !in 0x21..0x7E) {
            if (end == -1) end = at
            if (!web || title || !c.isWhitespace() || linkContent[at - 1].isWhitespace()) continue
            // 空白后面是标题（(https://example.com "标题")）或链接自己的右括号，才还在链接里
            val next = (at + 1 until linkContent.length).firstOrNull { !linkContent[it].isWhitespace() }?.let { linkContent[it] }
            if (next == '"' || next == '\'') title = true else if (next != ')') break
        }
    }
    if (paired == -1) return null
    if (end == -1) end = if (open == 0) linkContent.length else paired
    // 地址后面的标点是正文的："…/Foo_(bar), 后面"
    while (end > paired && linkContent[end - 1] in ".,;:!?") end--
    return linkContent.substring(0, end) + ")".repeat(missing + 1) to linkContent.substring(end)
}
