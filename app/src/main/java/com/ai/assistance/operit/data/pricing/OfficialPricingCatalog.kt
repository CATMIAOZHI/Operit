package com.ai.assistance.operit.data.pricing

import com.ai.assistance.operit.data.collects.ModelPricingDefaults
import java.security.MessageDigest
import java.time.Instant
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Match model identities independently of the user's API connection/provider. */
class OfficialPricingIndex(entries: List<PricingCatalogEntry>) {
    private val byId = entries.groupBy { normalize(it.model) }
    private val byShortId = entries.groupBy { normalize(it.model.substringAfterLast('/')) }
    private val byAlias = entries.flatMap { entry ->
        entry.aliases.map { normalize(it) to entry }
    }.groupBy({ it.first }, { it.second })
    private val routes = entries.groupBy { normalize(it.model).replace('/', '-') }
    /** Dated snapshots by the name without their date ("model" for "model-1017" or "model-20260101"). */
    private val bySnapshotBase = entries.mapNotNull { entry ->
        val short = normalize(entry.model.substringAfterLast('/'))
        SNAPSHOT.matchEntire(short)?.let { it.groupValues[1] to entry }
    }.groupBy({ it.first }, { it.second })
    /** Answers already worked out; the index never changes, and model names in use are few. */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, java.util.Optional<ModelPricingDefaults>>()

    fun lookup(model: String): ModelPricingDefaults? {
        val query = normalize(model)
        cache[query]?.let { return it.orElse(null) }
        val found = find(query)
        if (cache.size >= MAX_CACHED) cache.clear()
        cache[query] = java.util.Optional.ofNullable(found)
        return found
    }

    private fun find(query: String): ModelPricingDefaults? {
        // A name the catalog lists directly is answered from those entries alone, even when they
        // disagree (then no price); the fallbacks below are only for names it does not list.
        direct(query, owner = null)?.let { return unique(it) }
        // A tag after a colon (Ollama style, "name:1017") names the same release as "name-1017".
        if (':' in query) {
            val name = query.substringBeforeLast(':')
            val tag = query.substringAfterLast(':')
            // With a vendor in front ("other/name:tag"), only that vendor's entries may answer.
            val owner = name.substringBeforeLast('/', "").substringAfterLast('/').ifEmpty { null }
            if (tag.isNotEmpty()) direct("$name-$tag", owner)?.let { return unique(it) }
            direct(name, owner)?.let { return unique(it) }
            // A named release the catalog does not list ("name:9999") never borrows another one's price.
            return if (tag.isEmpty() || tag == "latest") snapshotOf(name) else null
        }
        return snapshotOf(query)
    }

    /**
     * The catalog entries [query] names directly, or null when it names none. With [owner], only
     * that vendor's entries count, and a way of naming that finds only other vendors is skipped.
     */
    private fun direct(query: String, owner: String?): List<PricingCatalogEntry>? {
        fun own(entries: List<PricingCatalogEntry>) =
            (if (owner == null) entries else entries.filter { ownerOf(it) == owner }).ifEmpty { null }
        byId[query]?.let(::own)?.let { return it }
        val short = query.substringAfterLast('/')
        byShortId[short]?.let(::own)?.let { return it }
        // An API name the catalog gives a release ("deepseek-flash"). Only the catalog says which:
        // a name it gives no release has no price, rather than the release last known here.
        (byAlias[query] ?: byAlias[short])?.let(::own)?.let { return it }
        val routed = routes.filterKeys { short == it || short.endsWith("-$it") }
            .values.flatten()
        own(routed)?.let { return it }
        return null
    }

    /**
     * A name without the dated snapshot the catalog lists ("model" for "model-1017"): matched only
     * when every such snapshot costs the same, so no arbitrary price is picked.
     */
    private fun snapshotOf(query: String): ModelPricingDefaults? {
        val short = query.substringAfterLast('/')
        if (short.length < 3) return null
        val owner = query.substringBeforeLast('/', "").substringAfterLast('/')
        val candidates = bySnapshotBase[short].orEmpty()
            .filter { owner.isEmpty() || ownerOf(it) == owner }
        if (candidates.isEmpty()) return null
        val prices = candidates.map { PricingCatalogJson.entryToDefaults(it) }.distinct()
        return prices.singleOrNull()
    }

    private fun ownerOf(entry: PricingCatalogEntry): String = normalize(entry.model).substringBefore('/')

    private fun unique(entries: List<PricingCatalogEntry>): ModelPricingDefaults? =
        entries.distinctBy { normalize(it.model) }.singleOrNull()?.let(PricingCatalogJson::entryToDefaults)

    /**
     * The official model an API name stands for, as the catalog says ("deepseek-flash" for the
     * DeepSeek release it serves now); null when it names none or several.
     */
    fun officialIdFor(name: String): String? {
        val query = normalize(name)
        // Any route in front ("proxy/deepseek-flash") names the same API name.
        return (byAlias[query] ?: byAlias[query.substringAfterLast('/')]).orEmpty()
            .map { it.model }.distinctBy(::normalize).singleOrNull()
    }

    companion object {
        fun normalize(value: String): String = value.trim().lowercase().replace('_', '-')

        /**
         * A dated snapshot: 4, 6 or 8 digits at the end (MMDD, YYMMDD, YYYYMMDD), so a generation
         * number like "gpt-image-2" or "glm-5" is never read as a date.
         */
        private val SNAPSHOT = Regex("(.+)-(\\d{4}|\\d{6}|\\d{8})")
        private const val MAX_CACHED = 512
    }
}

/** models.json supplies official identities; api.json supplies their official base text prices. */
object ModelsDevPricingCatalog {
    const val MODELS_URL = "https://models.dev/models.json"
    const val PRICES_URL = "https://models.dev/api.json"
    const val SOURCES_ASSET = "pricing/official_price_sources_v1.json"

    fun build(
        modelsJson: String,
        pricesJson: String,
        sourcesJson: String,
        generatedAt: String = Instant.now().toString(),
        /** The prices in use, whose releases the official API no longer lists keep their price. */
        previous: List<PricingCatalogEntry> = emptyList(),
    ): PricingCatalogDocument {
        val models = Json.parseToJsonElement(modelsJson).jsonObject
        val providers = Json.parseToJsonElement(pricesJson).jsonObject
        val sources = Json.parseToJsonElement(sourcesJson).jsonObject
        val names = models.mapNotNull { (id, element) ->
            (element as? JsonObject)?.get("name")?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }?.let { id to it }
        }.toMap()
        val nameCounts = names.values.groupingBy(OfficialPricingIndex::normalize).eachCount()
        val modelIds = models.keys.map(OfficialPricingIndex::normalize).toSet()
        val shortIds = models.keys.map { OfficialPricingIndex.normalize(it.substringAfterLast('/')) }.toSet()
        // Official models the API still lists, priced or not: only the others are kept from before.
        val listed = HashSet<String>()
        // API names the official API gives a release (even one the model list does not have yet):
        // older releases kept from before never take them back.
        val claimed = sources.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            .flatMap { source -> ((providers[source] as? JsonObject)?.get("models") as? JsonObject).orEmpty().entries }
            .mapNotNull { (key, element) ->
                val row = element as? JsonObject ?: return@mapNotNull null
                if ((row["canonical_model_id"] as? JsonPrimitive)?.isString != true) return@mapNotNull null
                val id = (row["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: key
                OfficialPricingIndex.normalize(id.substringAfterLast('/'))
            }.toSet()
        // Releases the API serves under another name are official ones even before the model list
        // has them, so they are priced (and never taken for dropped ones) all the same.
        val served = sources.values.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.toSet()
            .flatMap { source -> ((providers[source] as? JsonObject)?.get("models") as? JsonObject).orEmpty().values }
            .mapNotNull { row -> ((row as? JsonObject)?.get("canonical_model_id") as? JsonPrimitive)?.takeIf { it.isString }?.content }
            .filter { it.contains('/') && OfficialPricingIndex.normalize(it) !in modelIds }
            .distinctBy(OfficialPricingIndex::normalize)
        val entries = (models.keys + served).mapNotNull { officialId ->
            val owner = officialId.substringBefore('/')
            val source = sources[owner]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val rows = (providers[source] as? JsonObject)?.get("models") as? JsonObject
                ?: return@mapNotNull null
            val short = OfficialPricingIndex.normalize(officialId.substringAfterLast('/'))
            val all = rows.mapNotNull { (key, element) -> (element as? JsonObject)?.let { key to it } }
            fun text(row: JsonObject, field: String) = (row[field] as? JsonPrimitive)?.takeIf { it.isString }?.content
            fun idOf(key: String, row: JsonObject) = text(row, "id") ?: key
            val named = all.filter { (key, row) ->
                val id = idOf(key, row)
                listOf(key, id, id.substringAfterLast('/')).any { OfficialPricingIndex.normalize(it) == short }
            }
            // Without a row of its own name, the rows that name it as theirs answer for it (API
            // names such as "deepseek-flash" that move to each new release), when they agree on the price.
            val serving = all.filter { (_, row) ->
                text(row, "canonical_model_id")?.let(OfficialPricingIndex::normalize) == OfficialPricingIndex.normalize(officialId)
            }
            if (named.isNotEmpty() || serving.isNotEmpty()) listed += OfficialPricingIndex.normalize(officialId)
            val row = when {
                named.isNotEmpty() -> named.singleOrNull()?.second
                serving.map { it.second["cost"] }.distinct().size == 1 -> serving.first().second
                else -> null
            } ?: return@mapNotNull null
            val cost = row["cost"] as? JsonObject ?: return@mapNotNull null
            val input = price(cost, "input") ?: return@mapNotNull null
            val output = price(cost, "output") ?: return@mapNotNull null
            val displayName = names[officialId]?.takeIf {
                val normalized = OfficialPricingIndex.normalize(it)
                nameCounts[normalized] == 1 && normalized !in modelIds && normalized != short
            }
            // The API names it is served under, when no official model has that name itself.
            // Only names sold at its price: one with a price of its own is left unpriced.
            val apiNames = serving.filter { it.second["cost"] == row["cost"] }
                .map { (key, servingRow) -> idOf(key, servingRow).substringAfterLast('/') }
                .filter {
                    val normalized = OfficialPricingIndex.normalize(it)
                    normalized != short && normalized !in shortIds && normalized !in modelIds &&
                        displayName?.let(OfficialPricingIndex::normalize) != normalized
                }.distinctBy(OfficialPricingIndex::normalize)
            PricingCatalogEntry(
                provider = owner,
                model = officialId,
                billingMode = "TOKEN",
                currency = "USD",
                input = input,
                cacheRead = price(cost, "cache_read") ?: input,
                cacheWrite = price(cost, "cache_write"),
                output = output,
                perRequest = null,
                aliases = listOfNotNull(displayName) + apiNames,
                sourceUrl = PRICES_URL,
                verifiedAt = null,
                contextTiers = tiers(cost),
            )
        }
        require(entries.isNotEmpty()) { "models.dev contains no matching official prices" }
        // An API name two official models would both claim names neither.
        val shared = entries.flatMap { entry -> entry.aliases.map { OfficialPricingIndex.normalize(it) to entry.model } }
            .groupBy({ it.first }, { it.second }).filterValues { it.distinct().size > 1 }.keys
        val current = entries.map { entry ->
            entry.copy(aliases = entry.aliases.filter { OfficialPricingIndex.normalize(it) !in shared })
        }
        val all = (current + retired(current, previous, sources.keys, listed, claimed)).sortedBy { it.model }
        // A content revision stays stable across downloads of unchanged prices.
        val canonical = PricingCatalogJson.strict.encodeToString(all)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray())
            .joinToString("") { "%02x".format(it) }.take(16)
        return PricingCatalogJson.validate(
            PricingCatalogDocument(1, "$REVISION_PREFIX$digest", generatedAt, all)
        )
    }

    /**
     * Marks catalogs built the way this version builds them (API names follow the official API,
     * releases it drops keep their price). Older ones saved on the phone are not used.
     */
    const val REVISION_PREFIX = "official2-"

    /**
     * Releases the official API no longer lists keep their last official price, so past use of
     * them is still priced. Their aliases give way to current ones, and to kept ones before them.
     */
    private fun retired(entries: List<PricingCatalogEntry>, previous: List<PricingCatalogEntry>,
        owners: Set<String>, listed: Set<String>, claimed: Set<String>): List<PricingCatalogEntry> {
        val current = entries.map { OfficialPricingIndex.normalize(it.model) }.toSet()
        val taken = (current + claimed + entries.flatMap { it.aliases }.map(OfficialPricingIndex::normalize)).toMutableSet()
        // A kept release never shares a short name with a current model, which would make that
        // name ambiguous and leave it unpriced.
        val shortNames = entries.map { OfficialPricingIndex.normalize(it.model.substringAfterLast('/')) }.toSet()
        return previous.filter { entry ->
            val model = OfficialPricingIndex.normalize(entry.model)
            model !in current && model !in listed && entry.provider in owners &&
                OfficialPricingIndex.normalize(entry.model.substringAfterLast('/')) !in shortNames
        }.distinctBy { OfficialPricingIndex.normalize(it.model) }
            .map { entry -> entry.copy(aliases = entry.aliases.filter { taken.add(OfficialPricingIndex.normalize(it)) }) }
    }

    private fun price(cost: JsonObject, key: String): Double? =
        cost[key]?.jsonPrimitive?.doubleOrNull?.takeIf { it.isFinite() && it >= 0.0 }

    private fun tiers(cost: JsonObject): List<ContextPriceTier> {
        val tiers = (cost["tiers"] as? JsonArray).orEmpty().mapNotNull { element ->
            val row = element as? JsonObject ?: return@mapNotNull null
            val tier = row["tier"] as? JsonObject ?: return@mapNotNull null
            if (tier["type"]?.jsonPrimitive?.contentOrNull != "context") return@mapNotNull null
            val threshold = requireNotNull(tier["size"]?.jsonPrimitive?.longOrNull)
            contextTier(threshold, row)
        }
        if (tiers.isNotEmpty()) return tiers.sortedBy { it.minInputTokens }
        return (cost["context_over_200k"] as? JsonObject)?.let {
            listOf(contextTier(200_000, it))
        }.orEmpty()
    }

    private fun contextTier(threshold: Long, row: JsonObject): ContextPriceTier {
        val input = requireNotNull(price(row, "input")) { "context tier missing input price" }
        return ContextPriceTier(
            threshold, input, requireNotNull(price(row, "output")) { "context tier missing output price" },
            price(row, "cache_read") ?: input, price(row, "cache_write"),
        )
    }
}
