package com.ai.assistance.operit.features.orbit.live2d

import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.modules.OrbitModuleText
import android.util.LruCache
import androidx.annotation.Keep
import org.json.JSONObject
import java.io.File

/** Called only by the shared Live2D render thread, after the signed module has loaded. */
@Keep
internal object Live2DNative {
    @JvmStatic external fun init(directory: String): Boolean
    @JvmStatic external fun dispose()
    @JvmStatic private external fun create(
        moc: ByteArray, eyes: Array<String>, lips: Array<String>, hits: Array<String>, canvas: FloatArray,
    ): Long
    @JvmStatic private external fun physics(handle: Long, data: ByteArray, ids: Array<String>): Boolean
    @JvmStatic private external fun pose(handle: Long, data: ByteArray): Boolean
    @JvmStatic external fun release(handle: Long)
    @JvmStatic external fun renderer(handle: Long, width: Int, height: Int, textures: IntArray)
    @JvmStatic external fun resize(handle: Long, width: Int, height: Int, scale: Float, x: Float, y: Float)
    @JvmStatic external fun draw(handle: Long, dt: Float, mouth: Float, x: Float, y: Float): Boolean
    @JvmStatic external fun motion(handle: Long, data: ByteArray, fadeIn: Float, fadeOut: Float): Boolean
    @JvmStatic external fun expression(handle: Long, data: ByteArray?)
    @JvmStatic external fun hit(handle: Long, x: Float, y: Float): Int

    fun load(files: ModelFiles, canvas: FloatArray): Long {
        val handle = create(files.moc.readBytes(), files.parameters("EyeBlink"), files.parameters("LipSync"),
            files.hits.map { it.first }.toTypedArray(), canvas)
        require(handle != 0L) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_model) }
        try {
            files.physics?.readModelJson()?.let {
                require(physics(handle, it.bytes(), it.physicsParameters())) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_physics) }
            }
            files.pose?.readModelJson()?.let {
                val groups = it.getJSONArray("Groups")
                repeat(groups.length()) { i -> require(groups.getJSONArray(i).length() > 0) }
                require(pose(handle, it.bytes())) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_pose) }
            }
            return handle
        } catch (e: Throwable) {
            release(handle)
            throw e
        }
    }
}

// Cubism allocates the rig from Meta counts but fills it from the actual arrays.
private fun JSONObject.physicsParameters(): Array<String> {
    val meta = getJSONObject("Meta")
    val settings = getJSONArray("PhysicsSettings").objects()
    meta.checkCount("PhysicsSettingCount", settings.size)
    require(meta.optDouble("Fps", 0.0) in 0.0..1000.0)
    val ids = mutableSetOf<String>()
    var inputs = 0
    var outputs = 0
    var vertices = 0
    for (setting in settings) {
        val count = setting.getJSONArray("Vertices").length()
        require(count >= 2)
        vertices += count
        for (input in setting.getJSONArray("Input").objects()) {
            require(input.get("Type") in physicsTypes)
            ids += input.getJSONObject("Source").get("Id") as String
            inputs++
        }
        for (output in setting.getJSONArray("Output").objects()) {
            require(output.get("Type") in physicsTypes && output.getInt("VertexIndex") in 1 until count)
            ids += output.getJSONObject("Destination").get("Id") as String
            outputs++
        }
    }
    meta.checkCount("TotalInputCount", inputs)
    meta.checkCount("TotalOutputCount", outputs)
    meta.checkCount("VertexCount", vertices)
    return ids.toTypedArray()
}

private val physicsTypes = setOf("X", "Y", "Angle")

// org.json coerces strings to numbers, but the native parser treats them as zero.
private fun JSONObject.checkCount(key: String, count: Int) {
    require((get(key) as? Number)?.toDouble() == count.toDouble()) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_count, key) }
}

// Cubism 5-r.5 terminates JSON numbers only on a comma or newline, including the
// last element of a curve. Compact JSON ending a number directly with ']' fails.
private fun JSONObject.bytes() = toString(1).encodeToByteArray()

/** Validate segment types before Cubism's consistency check, which assumes a known stride. */
private fun File.motionBytes(): ByteArray {
    val json = readModelJson()
    val meta = json.getJSONObject("Meta")
    val curves = json.getJSONArray("Curves").objects()
    require(curves.size in 1..Short.MAX_VALUE)
    meta.checkCount("CurveCount", curves.size)
    require(meta.getDouble("Duration") > 0 && meta.getDouble("Fps") > 0)
    if (meta.has("UserDataCount")) meta.checkCount("UserDataCount", json.optJSONArray("UserData")?.length() ?: 0)
    for (curve in curves) {
        val segments = curve.getJSONArray("Segments")
        require(segments.length() >= 5)
        var offset = 2
        while (offset < segments.length()) {
            offset += when ((segments.get(offset) as? Number)?.toDouble()) {
                0.0, 2.0, 3.0 -> 3
                1.0 -> 7
                else -> error(OrbitModuleText.get(R.string.orbit_live2d_msg_bad_curve_type))
            }
        }
        require(offset == segments.length()) { OrbitModuleText.get(R.string.orbit_live2d_msg_bad_curve) }
    }
    return json.bytes()
}

enum class Live2DAvatarState { IDLE, LISTENING, THINKING, TOOL, SUBAGENT, WAITING, SUCCESS, ERROR, SPEAKING }

internal class Live2DPlayback(private val files: ModelFiles, private val handle: Long) {
    private val cache = object : LruCache<File, ByteArray>(4 * 1024 * 1024) {
        override fun sizeOf(key: File, value: ByteArray) = value.size
        override fun create(key: File) = key.motionBytes()
    }
    private var loop: String? = null
    private var nextIndex = 0

    private fun group(name: String) = files.motions.entries.firstOrNull {
        it.key.equals(name, ignoreCase = true) && it.value.isNotEmpty()
    }?.key

    fun applyState(state: Live2DAvatarState, mapping: Map<Live2DAvatarState, String>) {
        val requested = mapping[state] ?: state.name
        val expression = requested.takeIf { it.startsWith("expression:", true) }?.substringAfter(':')
        setExpression(expression)
        val tap = when (state) {
            Live2DAvatarState.TOOL, Live2DAvatarState.SUBAGENT, Live2DAvatarState.SUCCESS ->
                group("Tap") ?: group("TapBody")
            else -> null
        }
        val idle = group("Idle")
        val chosen = group(requested) ?: (if (state !in mapping) tap else null) ?: idle
        loop = when (state) {
            Live2DAvatarState.SUCCESS, Live2DAvatarState.ERROR -> idle
            else -> chosen
        }
        nextIndex = 1
        chosen?.let { play(it, 0) }
    }

    fun next() {
        val group = loop ?: return
        val count = files.motions.getValue(group).size
        play(group, nextIndex % count)
        nextIndex = (nextIndex + 1) % count
    }

    fun play(name: String, index: Int) {
        val motion = files.motions[group(name)]?.getOrNull(index) ?: return
        check(Live2DNative.motion(handle, cache.get(motion.file), motion.fadeIn, motion.fadeOut)) {
            OrbitModuleText.get(R.string.orbit_live2d_msg_bad_motion, motion.file.name)
        }
    }

    fun setExpression(name: String?) {
        val file = files.expressions.entries.firstOrNull { it.key.equals(name, true) }?.value
        Live2DNative.expression(handle, file?.readModelJson()?.bytes())
    }
}
