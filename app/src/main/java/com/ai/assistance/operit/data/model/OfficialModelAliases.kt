package com.ai.assistance.operit.data.model

/**
 * Official API names that stand for an official model ("deepseek-flash" for the DeepSeek release
 * it serves now), for finding what a model can do. The prices in use say which, as they follow the
 * official API. The table below is the release last known here, tried after it, for a model
 * catalog downloaded before the new release; prices never use it.
 */
object OfficialModelAliases {
    private val byId = mapOf(
        "deepseek/deepseek-flash" to "deepseek/deepseek-v4.1-flash-1017",
    )

    private val byShortId = byId.entries
        .groupBy({ it.key.substringAfterLast('/') }, { it.value })
        .mapNotNull { (short, targets) -> targets.distinct().singleOrNull()?.let { short to it } }
        .toMap()

    /** The official model IDs [model] may stand for, the most current first; empty when none. */
    fun resolve(model: String): List<String> {
        val query = normalize(model)
        return listOfNotNull(
            com.ai.assistance.operit.data.collects.DefaultModelPricingCollect.officialIdFor(query),
            byId[query] ?: byShortId[query.substringAfterLast('/')],
        ).distinctBy(::normalize)
    }

    private fun normalize(value: String): String = value.trim().lowercase().replace('_', '-')
}
