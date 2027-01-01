package com.ai.assistance.operit.util

import com.ai.assistance.operit.api.chat.compaction.ContextCompaction
import com.ai.assistance.operit.util.AppLogger

/**
 * Token缓存管理器，用于优化重复对话历史的token计算
 * 通过缓存之前计算过的对话历史token数量，避免重复计算相同的内容
 */
class TokenCacheManager {
    /**
     * Recent requests sent with this model, newest first. A provider keeps more than one prefix
     * cached, and background tasks share the model with the chat, so the estimate takes the
     * longest prefix any of them shares. A request whose system prompt or tools changed shares
     * nothing and counts as a miss.
     *
     * Only a fingerprint of each message is kept: every chat (and every subagent) keeps its
     * provider for the life of the process, and holding the text itself kept each chat's whole
     * history, four times over for the tools-plus-system entry, in memory until the app died.
     */
    private class Sent(val history: List<Fingerprint>, val tokens: Int)
    private data class Fingerprint(val role: String, val content: ContentFingerprint)
    private val recent = ArrayDeque<Sent>()
    private val recentLimit = 4
    
    // 缓存的输入token数量（对应于previousChatHistory的公共前缀）
    private var _cachedInputTokenCount = 0
    
    // 当前请求的新增token数量
    private var _currentInputTokenCount = 0
    
    // 当前输出token数量
    private var _outputTokenCount = 0
    
    /**
     * 获取缓存的输入token数量
     */
    val cachedInputTokenCount: Int
        get() = _cachedInputTokenCount
    
    /**
     * 获取当前请求的输入token数量（不包括缓存）
     */
    val currentInputTokenCount: Int
        get() = _currentInputTokenCount
    
    /**
     * 获取总输入token数量（缓存 + 当前）
     */
    val totalInputTokenCount: Int
        get() = saturatedTokenSum(_cachedInputTokenCount, _currentInputTokenCount)
    
    /**
     * 获取输出token数量
     */
    val outputTokenCount: Int
        get() = _outputTokenCount
    
    /**
     * 重置所有token计数和缓存
     */
    @Synchronized
    fun resetTokenCounts() {
        recent.clear()
        _cachedInputTokenCount = 0
        _currentInputTokenCount = 0
        _outputTokenCount = 0
    }
    
    /**
     * 增加输出token数量
     */
    fun addOutputTokens(tokens: Int) {
        _outputTokenCount = saturatedTokenDelta(_outputTokenCount, tokens)
    }

    /**
     * 使用API返回的实际输出token数量覆盖当前估算值
     */
    fun setOutputTokens(tokens: Int) {
        _outputTokenCount = tokens.coerceAtLeast(0)
    }
    
    /**
     * 使用API返回的实际token数据更新计数
     * 用于Gemini等支持服务端缓存统计的API
     * 
     * @param actualInput 实际的输入token数量（不包括缓存）
     * @param cachedInput 缓存命中的token数量
     */
    fun updateActualTokens(actualInput: Int, cachedInput: Int) {
        _currentInputTokenCount = actualInput.coerceAtLeast(0)
        _cachedInputTokenCount = cachedInput.coerceAtLeast(0)
    }
    
    /**
     * 计算输入token数量，利用缓存优化重复计算
     * 
     * @param chatHistory 完整的聊天历史（必须已包含本次最新输入）
     * @param toolsJson 工具定义的JSON字符串（可选）
     * @return 总的输入token数量
     */
    @Synchronized
    fun calculateInputTokens(
        chatHistory: List<Pair<String, String>>,
        toolsJson: String? = null,
        updateState: Boolean = true
    ): Int {
        // 构建包含工具定义的历史记录列表
        // 策略：将toolsJson拼接到System Prompt前面，或者作为第一条System消息
        // 这样可以利用前缀匹配机制缓存工具定义
        val historyWithTools = if (!toolsJson.isNullOrEmpty()) {
            val mutableHistory = chatHistory.toMutableList()
            val systemIndex = mutableHistory.indexOfFirst { it.first == "system" }
            
            if (systemIndex != -1) {
                // 找到System消息，拼接在前面
                val originalSystem = mutableHistory[systemIndex]
                mutableHistory[systemIndex] = originalSystem.copy(second = toolsJson + "\n" + originalSystem.second)
            } else {
                // 没有System消息，在头部插入
                mutableHistory.add(0, "system" to toolsJson)
            }
            mutableHistory.toList()
        } else {
            chatHistory
        }

        // 找到与最近几次请求（均包含工具定义）的最长公共前缀
        val fingerprints = historyWithTools.map { (role, content) -> Fingerprint(role, ContentFingerprint.of(content)) }
        val best = recent.maxByOrNull { findCommonPrefixLength(fingerprints, it.history) }
        val commonPrefixLength = best?.let { findCommonPrefixLength(fingerprints, it.history) } ?: 0

        AppLogger.d("TokenCacheManager", "聊天历史比较: 当前=${historyWithTools.size}, 之前=${best?.history?.size ?: 0}, 公共前缀=${commonPrefixLength}")
        
        val cachedTokens: Int
        val newTokens: Int

        if (commonPrefixLength > 0) {
            // 有公共前缀，可以使用缓存
            cachedTokens = if (commonPrefixLength == best!!.history.size) {
                // 完全匹配之前的历史，直接使用缓存
                best.tokens
            } else {
                // 部分匹配，重新计算公共前缀的token数量
                val commonPrefix = historyWithTools.take(commonPrefixLength)
                calculateTokensForHistory(commonPrefix)
            }
            
            // 计算新增部分的token数量 (history剩下的部分 + 当前消息)
            val newPart = historyWithTools.drop(commonPrefixLength)
            newTokens = calculateTokensForHistory(newPart)
        } else {
            // 没有公共前缀，重新计算所有token
            val historyTokens = calculateTokensForHistory(historyWithTools)
            cachedTokens = 0
            newTokens = historyTokens
        }

        if (updateState) {
            _cachedInputTokenCount = cachedTokens
            _currentInputTokenCount = newTokens

            // 记录本次请求（包含工具定义），它取代被它延长的旧记录
            if (chatHistory.isNotEmpty()) {
                if (best != null && commonPrefixLength == best.history.size) recent.remove(best)
                recent.addFirst(Sent(fingerprints, saturatedTokenSum(cachedTokens, newTokens)))
                while (recent.size > recentLimit) recent.removeLast()
            }

            if (cachedTokens > 0) {
                AppLogger.d("TokenCacheManager", "使用token缓存: 缓存=${_cachedInputTokenCount}, 新增=${_currentInputTokenCount}")
            } else {
                AppLogger.d("TokenCacheManager", "重新计算所有tokens: ${_currentInputTokenCount}")
            }
        } else {
            if (cachedTokens > 0) {
                AppLogger.d("TokenCacheManager", "只读预估token缓存: 缓存=$cachedTokens, 新增=$newTokens")
            } else {
                AppLogger.d("TokenCacheManager", "只读预估所有tokens: $newTokens")
            }
        }

        return saturatedTokenSum(cachedTokens, newTokens)
    }

    private fun saturatedTokenSum(vararg values: Int): Int {
        val total = values.fold(0L) { acc, value -> acc + value.toLong().coerceAtLeast(0L) }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    private fun saturatedTokenDelta(current: Int, delta: Int): Int {
        return (current.toLong() + delta.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
    
    /**
     * 找到两个聊天历史列表的公共前缀长度
     */
    private fun findCommonPrefixLength(
        current: List<Fingerprint>,
        previous: List<Fingerprint>
    ): Int {
        val minLength = minOf(current.size, previous.size)
        var commonLength = 0
        
        for (i in 0 until minLength) {
            if (current[i] == previous[i]) {
                commonLength++
            } else {
                break
            }
        }
        
        return commonLength
    }
    
    /**
     * 计算聊天历史的token数量。中文和英文的权重都要接近服务器的实际计数：压缩会改变两者的比例，
     * 权重不准的话，按压缩前那次请求校准的估算在压缩后就会偏离实际。
     */
    private fun calculateTokensForHistory(history: List<Pair<String, String>>): Int {
        val total = history.fold(0L) { acc, (_, content) ->
            acc + ContextCompaction.estimateTokens(content)
        }
        return total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }
}
