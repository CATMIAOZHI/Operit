package com.ai.assistance.operit.ui.features.chat.components

import java.io.File
import com.ai.assistance.operit.features.orbit.OrbitConnectorCatalog
import com.ai.assistance.operit.features.orbit.OrbitImapBox
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A card from a tool not in [OrbitSpeech.CARD_TOOLS] is dropped, so the tool says "sent" but nothing shows. */
class OrbitCardToolsTest {
    @Test
    fun everyToolThatSendsACardIsListed() {
        val dir = listOf(File("src/main/java/com/ai/assistance/operit/core/tools"),
            File("app/src/main/java/com/ai/assistance/operit/core/tools")).first { it.isDirectory }
        val name = Regex("const val NAME = \"(orbit_[a-z_]+)\"")
        val senders = dir.listFiles().orEmpty().filter { it.name.endsWith(".kt") }.mapNotNull { file ->
            val text = file.readText()
            if (!text.contains("OrbitChatCards.KEY")) null else name.find(text)?.groupValues?.get(1)
        }
        assertTrue("no card tools found in $dir", senders.isNotEmpty())
        val missing = senders.filter { it !in OrbitSpeech.CARD_TOOLS }
        assertTrue("card tools missing from OrbitSpeech.CARD_TOOLS: $missing", missing.isEmpty())
    }

    @Test
    fun everyMailConnectorCanShowMailAndNothingElseCan() {
        fun shown(tool: String) = OrbitSpeech.of("""<tool_result_ab12 name="$tool" status="success"><content>{"orbit_card":{"kind":"mail"}}</content></tool_result_ab12>""")
        val mail = OrbitConnectorCatalog.all.filter { it.mail != null || it.id == OrbitImapBox.CONNECTOR_ID }
        assertEquals(3, mail.size)
        mail.forEach { assertTrue(it.id, "\"kind\":\"mail\"" in shown("${it.packageName}:mail")) }
        assertFalse("kind" in shown("someone:mail"))
        // Another spelling is another package's name.
        assertFalse("kind" in shown("Orbit_Gmail:mail"))
    }
}
