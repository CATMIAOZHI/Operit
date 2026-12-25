package com.ai.assistance.operit.data.model

/** Model families the app compacts at a set size, in K (1024 tokens), unless the user picks another. */
private val FAMILY_COMPACT_AT_K = listOf(
    // GPT Astra, whatever its version, variant or route: "gpt-6.3-astra", "openai/gpt-astra-latest".
    Regex("(?<![a-z])astra(?![a-z])", RegexOption.IGNORE_CASE) to 300f,
)

/** Where the app compacts [model] by itself, in K; null when only the chat's budget decides. */
fun defaultCompactAtK(model: String): Float? =
    FAMILY_COMPACT_AT_K.firstOrNull { (name, _) -> name.containsMatchIn(model) }?.second

/**
 * Where a chat with [model] compacts, in K: what is set for the model, else its family's default,
 * else null. Without a name, that of the configuration's only model.
 */
fun ModelConfigData.compactAtKFor(model: String? = null): Float? {
    val name = model?.trim()?.takeIf { it.isNotEmpty() }
        ?: getModelList(modelName).singleOrNull()
        ?: return null
    return modelCompactAtK[name]?.takeIf { it.isFinite() && it > 0f } ?: defaultCompactAtK(name)
}
