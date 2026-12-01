package com.ai.assistance.operit.core.chat

import java.io.ByteArrayOutputStream
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitDevRecorderDataTest {

    private fun cut(json: JSONObject): JSONObject {
        val out = ByteArrayOutputStream()
        OrbitDevRecorder.writeOmittingData(json.toString().toByteArray(Charsets.UTF_8), out)
        return JSONObject(out.toString("UTF-8"))
    }

    @Test
    fun `base64 strings become size notes and everything else stays`() {
        val payload = "ab/+".repeat(3000)
        val text = "say \"hi\" \\ and / " + "x".repeat(5000)
        val request = JSONObject()
            .put("image", "data:image/png;base64,$payload")
            .put("file", payload)
            .put("text", text)
            .put("short", "abc")
            .put("list", org.json.JSONArray().put(payload).put(1))

        val kept = cut(request)

        assertEquals("[base64 omitted: image/png, ~8 KB]", kept.getString("image"))
        assertEquals("[base64 omitted: data, ~8 KB]", kept.getString("file"))
        assertEquals("[base64 omitted: data, ~8 KB]", kept.getJSONArray("list").getString(0))
        assertEquals(1, kept.getJSONArray("list").getInt(1))
        assertEquals(text, kept.getString("text"))
        assertEquals("abc", kept.getString("short"))
    }

    @Test
    fun `a data url without its base64 marker is kept`() {
        val value = "data:" + "a".repeat(5000)
        assertEquals(value, cut(JSONObject().put("v", value)).getString("v"))
    }

    @Test
    fun `keys stay as they are and sizes count the payload alone`() {
        val keyA = "A".repeat(5000)
        val keyB = "B".repeat(5000)
        val bytes = """{"$keyA" : 1, "$keyB":2, "image":"data:image\/png;base64,${"A".repeat(4096)}"}"""
            .toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        OrbitDevRecorder.writeOmittingData(bytes, out)
        val kept = JSONObject(out.toString("UTF-8"))

        assertEquals(1, kept.getInt(keyA))
        assertEquals(2, kept.getInt(keyB))
        assertEquals("[base64 omitted: image/png, ~3 KB]", kept.getString("image"))
    }

    @Test
    fun `the data url marker is found by characters not escaped bytes`() {
        // As text the marker starts at index 200; written with "\/" it starts at byte 201.
        val head = "data:video\\/mp4;name=" + "x".repeat(200 - "data:video/mp4;name=".length)
        val bytes = """{"v":"$head;base64,${"A".repeat(4096)}"}""".toByteArray(Charsets.UTF_8)
        val out = ByteArrayOutputStream()
        OrbitDevRecorder.writeOmittingData(bytes, out)

        assertEquals(
            "[base64 omitted: video/mp4;name=${"x".repeat(180)}, ~3 KB]",
            JSONObject(out.toString("UTF-8")).getString("v"),
        )
    }
}
