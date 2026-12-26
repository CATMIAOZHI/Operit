package com.ai.assistance.operit.integrations.tasker

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TaskerManifestTest {
    private val androidNamespace = "http://schemas.android.com/apk/res/android"

    @Test
    fun mergedManifest_offersTaskerOnlyTheEvent() {
        val manifest = File(
            "build/intermediates/merged_manifest/debug/processDebugMainManifest/AndroidManifest.xml"
        )
        assertTrue("Missing merged manifest: ${manifest.absolutePath}", manifest.isFile)
        val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder()
            .parse(manifest)
        val components = listOf("activity", "receiver", "service").flatMap { tag ->
            val nodes = document.getElementsByTagName(tag)
            (0 until nodes.length).mapNotNull {
                nodes.item(it).attributes.getNamedItemNS(androidNamespace, "name")?.nodeValue
            }
        }

        assertEquals(
            setOf(
                "com.joaomgcd.taskerpluginlibrary.condition.BroadcastReceiverCondition",
                "com.joaomgcd.taskerpluginlibrary.condition.IntentServiceCondition",
            ),
            components.filter { it.startsWith("com.joaomgcd.taskerpluginlibrary.") }.toSet()
        )
        assertTrue(
            components.contains("com.ai.assistance.operit.integrations.tasker.ActivityConfigAIAgentAction")
        )
    }
}
