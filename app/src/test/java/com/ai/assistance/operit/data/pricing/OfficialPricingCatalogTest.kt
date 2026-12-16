package com.ai.assistance.operit.data.pricing

import org.junit.Assert.*
import org.junit.Test

class OfficialPricingCatalogTest {
    @Test fun `official source excludes reseller prices and preserves context tiers`() {
        val doc = ModelsDevPricingCatalog.build(
            """{"vendor/model":{"name":"Official Model"}}""",
            """{
              "vendor":{"models":{"model":{"cost":{"input":1,"output":2,
                "tiers":[{"tier":{"type":"context","size":200000},"input":3,"output":4,"cache_read":0}]}}}},
              "reseller":{"models":{"model":{"cost":{"input":0,"output":0}}}}
            }""",
            """{"vendor":"vendor"}""",
        )
        val entry = doc.entries.single()
        assertEquals("vendor/model", entry.model)
        assertEquals(1.0, entry.input!!, 0.0)
        assertNull(entry.cacheWrite)
        assertEquals(0.0, entry.contextTiers.single().cacheRead!!, 0.0)
        val index = OfficialPricingIndex(doc.entries)
        assertNotNull(index.lookup("some-route/vendor/model"))
        assertNotNull(index.lookup("route-vendor-model"))
        assertNotNull(index.lookup("Official Model"))
        assertNull(index.lookup("model-20260906"))
    }

    @Test fun `ambiguous short names are not assigned an arbitrary official price`() {
        fun entry(owner: String) = PricingCatalogEntry(owner, "$owner/model", "TOKEN", "USD",
            1.0, 1.0, null, 2.0, null, emptyList(), null, null)
        val index = OfficialPricingIndex(listOf(entry("a"), entry("b")))
        assertNull(index.lookup("model"))
        assertNotNull(index.lookup("a/model"))
        assertNull(index.lookup("proxy/model"))
    }

    @Test fun `an API name prices the release it serves now and the last release keeps its price`() {
        val models = """{"deepseek/deepseek-v4.1-flash-1017":{"name":"DeepSeek V4.1 Flash 1017"},
            "deepseek/deepseek-v4.1-flash-1214":{"name":"DeepSeek V4.1 Flash 1214"},
            "deepseek/deepseek-v4-flash":{"name":"DeepSeek V4 Flash"}}"""
        val sources = """{"deepseek":"deepseek"}"""
        val october = ModelsDevPricingCatalog.build(models,
            """{"deepseek":{"models":{"deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1017",
                "cost":{"input":0.15,"output":0.6}}}}}""", sources)
        assertEquals(listOf("deepseek/deepseek-v4.1-flash-1017"), october.entries.map { it.model })
        assertEquals(0.15, OfficialPricingIndex(october.entries).lookup("deepseek-flash")!!.inputPricePerMillion, 0.0)
        // The API names move to the new release, which several serve at one price; the October
        // release, no longer listed, keeps its price, and gives the API name up.
        val december = ModelsDevPricingCatalog.build(models,
            """{"deepseek":{"models":{
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}},
                "deepseek-v4-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}}}}}""",
            sources, previous = october.entries)
        val byModel = december.entries.associateBy { it.model }
        assertEquals(listOf("DeepSeek V4.1 Flash 1214", "deepseek-flash"), byModel.getValue("deepseek/deepseek-v4.1-flash-1214").aliases)
        assertEquals(listOf("DeepSeek V4.1 Flash 1017"), byModel.getValue("deepseek/deepseek-v4.1-flash-1017").aliases)
        val index = OfficialPricingIndex(december.entries)
        assertEquals(0.2, index.lookup("deepseek-v4.1-flash:1214")!!.inputPricePerMillion, 0.0)
        assertEquals(0.15, index.lookup("deepseek-v4.1-flash:1017")!!.inputPricePerMillion, 0.0)
        assertEquals(0.2, index.lookup("deepseek-flash")!!.inputPricePerMillion, 0.0)
        assertEquals("deepseek/deepseek-v4.1-flash-1214", index.officialIdFor("deepseek/deepseek-flash"))
        assertEquals("deepseek/deepseek-v4.1-flash-1214", index.officialIdFor("proxy/deepseek-flash"))
        assertEquals(0.2, index.lookup("deepseek/deepseek-flash")!!.inputPricePerMillion, 0.0)
        // Rows that disagree on the price answer for no release, and it is not kept from before either.
        val split = ModelsDevPricingCatalog.build(models,
            """{"deepseek":{"models":{
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}},
                "deepseek-v4-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.3,"output":0.8}}}}}""",
            sources, previous = december.entries)
        assertNull(split.entries.firstOrNull { it.model == "deepseek/deepseek-v4.1-flash-1214" })
        // Nor does the API name fall back to the October release, even from a catalog that gave it.
        assertNull(OfficialPricingIndex(split.entries).lookup("deepseek-flash"))
        val splitAfterOctober = ModelsDevPricingCatalog.build(models,
            """{"deepseek":{"models":{
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}},
                "deepseek-v4-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.3,"output":0.8}}}}}""",
            sources, previous = october.entries)
        assertNull(OfficialPricingIndex(splitAfterOctober.entries).lookup("deepseek-flash"))
        // A release with a row of its own name still takes the API names that point to it.
        val ownRow = ModelsDevPricingCatalog.build(models,
            """{"deepseek":{"models":{
                "deepseek-v4.1-flash-1214":{"cost":{"input":0.2,"output":0.8}},
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}}}}}""",
            sources, previous = october.entries)
        assertTrue("deepseek-flash" in ownRow.entries.single { it.model == "deepseek/deepseek-v4.1-flash-1214" }.aliases)
        assertTrue(ownRow.entries.single { it.model == "deepseek/deepseek-v4.1-flash-1017" }.aliases.none { it == "deepseek-flash" })
    }

    @Test fun `two earlier catalogs giving an API name to different dropped releases keep it once`() {
        fun kept(model: String) = PricingCatalogEntry("deepseek", model, "TOKEN", "USD", 0.1, 0.1, null, 0.4, null,
            listOf("deepseek-flash"), null, null)
        val doc = ModelsDevPricingCatalog.build(
            """{"deepseek/deepseek-v5":{"name":"DeepSeek V5"}}""",
            """{"deepseek":{"models":{"deepseek-v5":{"cost":{"input":1,"output":2}}}}}""",
            """{"deepseek":"deepseek"}""",
            previous = listOf(kept("deepseek/deepseek-v4.1-flash-1214"), kept("deepseek/deepseek-v4.1-flash-1017")),
        )
        assertEquals(listOf("deepseek-flash"), doc.entries.single { it.model.endsWith("1214") }.aliases)
        assertEquals(emptyList<String>(), doc.entries.single { it.model.endsWith("1017") }.aliases)
    }

    @Test fun `an API name sold at another price than the release it points to gets no price`() {
        val doc = ModelsDevPricingCatalog.build(
            """{"deepseek/deepseek-v4.1-flash-1214":{"name":"DeepSeek V4.1 Flash 1214"}}""",
            """{"deepseek":{"models":{
                "deepseek-v4.1-flash-1214":{"cost":{"input":0.2,"output":0.8}},
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.3,"output":0.8}}}}}""",
            """{"deepseek":"deepseek"}""",
        )
        val index = OfficialPricingIndex(doc.entries)
        assertEquals(0.2, index.lookup("deepseek-v4.1-flash-1214")!!.inputPricePerMillion, 0.0)
        assertNull(index.lookup("deepseek-flash"))
    }

    @Test fun `a release only the API names is priced, and one it still points to is not kept from before`() {
        fun kept(model: String) = PricingCatalogEntry("deepseek", model, "TOKEN", "USD", 0.15, 0.15, null, 0.6, null,
            emptyList(), null, null)
        // The model list has neither release: 1214 is priced through the API name, and 1017, still
        // pointed to without a price, is not brought back from before.
        val doc = ModelsDevPricingCatalog.build(
            """{"deepseek/deepseek-v5":{"name":"DeepSeek V5"}}""",
            """{"deepseek":{"models":{
                "deepseek-v5":{"cost":{"input":1,"output":2}},
                "deepseek-flash":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1214","cost":{"input":0.2,"output":0.8}},
                "deepseek-flash-old":{"canonical_model_id":"deepseek/deepseek-v4.1-flash-1017"}}}}""",
            """{"deepseek":"deepseek"}""",
            previous = listOf(kept("deepseek/deepseek-v4.1-flash-1017")),
        )
        val index = OfficialPricingIndex(doc.entries)
        assertEquals(0.2, index.lookup("deepseek-v4.1-flash:1214")!!.inputPricePerMillion, 0.0)
        assertEquals(0.2, index.lookup("deepseek-flash")!!.inputPricePerMillion, 0.0)
        assertNull(doc.entries.firstOrNull { it.model == "deepseek/deepseek-v4.1-flash-1017" })
    }

    private fun entry(model: String, input: Double) = PricingCatalogEntry(model.substringBefore('/'), model,
        "TOKEN", "USD", input, input, null, input * 4, null, emptyList(), null, null)

    @Test fun `a colon tag, a vendor prefix or a missing snapshot date still find the price`() {
        val index = OfficialPricingIndex(listOf(entry("deepseek/deepseek-v4.1-flash-1017", 0.15),
            entry("deepseek/deepseek-v4-flash", 0.1)))
        assertEquals(0.15, index.lookup("deepseek-v4.1-flash:1017")!!.inputPricePerMillion, 0.0)
        assertEquals(0.15, index.lookup("deepseek-v4.1-flash")!!.inputPricePerMillion, 0.0)
        assertEquals(0.15, index.lookup("deepseek/deepseek-v4.1-flash")!!.inputPricePerMillion, 0.0)
        // A tag naming no snapshot falls back to the plain name.
        assertEquals(0.1, index.lookup("deepseek-v4-flash:latest")!!.inputPricePerMillion, 0.0)
        // Another vendor's prefix does not borrow this price.
        assertNull(index.lookup("other/deepseek-v4.1-flash"))
        assertNull(index.lookup("other/deepseek-v4.1-flash:1017"))
        assertNull(index.lookup("other/deepseek-v4-flash:latest"))
        assertEquals(0.15, index.lookup("deepseek/deepseek-v4.1-flash:1017")!!.inputPricePerMillion, 0.0)
        // A named release the catalog does not list never takes another release's price.
        assertNull(index.lookup("deepseek/deepseek-v4.1-flash:9999"))
    }

    @Test fun `a name two vendors list with different prices stays unknown`() {
        val index = OfficialPricingIndex(listOf(entry("a/model", 1.0), entry("b/model", 2.0),
            entry("a/model-0101", 3.0)))
        assertNull(index.lookup("model"))
        assertNull(index.lookup("model:latest"))
    }

    @Test fun `a latest tag finds the listed latest price first`() {
        val index = OfficialPricingIndex(listOf(entry("google/gemini-flash-latest", 0.75),
            entry("mistral/mistral-medium-0101", 1.0), entry("mistral/mistral-medium-0601", 2.0),
            entry("mistral/mistral-medium-latest", 3.0)))
        assertEquals(0.75, index.lookup("google/gemini-flash:latest")!!.inputPricePerMillion, 0.0)
        assertEquals(3.0, index.lookup("mistral/mistral-medium:latest")!!.inputPricePerMillion, 0.0)
    }

    @Test fun `snapshots with different prices are not guessed between`() {
        val index = OfficialPricingIndex(listOf(entry("v/model-0101", 1.0), entry("v/model-0601", 2.0)))
        assertNull(index.lookup("model"))
        val same = OfficialPricingIndex(listOf(entry("v/model-0101", 1.0), entry("v/model-0601", 1.0)))
        assertEquals(1.0, same.lookup("model")!!.inputPricePerMillion, 0.0)
        // Only a dated snapshot counts, never another model sharing the start of the name.
        assertNull(OfficialPricingIndex(listOf(entry("v/model-pro", 1.0))).lookup("model"))
    }

    @Test fun `free models and the free service cost nothing`() {
        val free = com.ai.assistance.operit.data.collects.DefaultModelPricingCollect
        assertTrue(free.getDefaultPricing("OPENCODE_ZEN_FREE:space-bunny").known)
        assertEquals(0.0, free.getDefaultPricing("OPENROUTER:vendor/some-model:free").outputPricePerMillion, 0.0)
        assertTrue(free.getDefaultPricing("OPENAI_GENERIC:mimo-v2.6-flash-free").known)
        free.installCatalog(PricingCatalogDocument(1, "t", "2026-11-20T00:00:00Z",
            listOf(entry("deepseek/deepseek-v4.1-flash-1017", 0.15))))
        assertEquals(0.0, free.getDefaultPricing("OPENROUTER:deepseek/deepseek-v4.1-flash:free").inputPricePerMillion, 0.0)
        assertEquals(0.15, free.getDefaultPricing("OPENAI_GENERIC:deepseek-v4.1-flash:1017").inputPricePerMillion, 0.0)
        free.installCatalog(PricingCatalogDocument(1, "empty", "2026-11-20T00:00:00Z", emptyList()))
        assertFalse(free.getDefaultPricing("OPENAI_GENERIC:freestyle-model").known)
    }
}
