package com.ai.assistance.operit.features.orbit.modules

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The signed description of an Orbit native module package (`.orbitmod`, a zip): what the module
 * is, which CPU it is built for and every file it holds with its size and SHA-256. The package root
 * holds this as `native-manifest.json` and its signature as `native-manifest.sig`.
 */
@Serializable
data class NativeModuleManifest(
    val format: Int,
    val id: String,
    val title: String = "",
    val version: String,
    val versionCode: Long,
    /** The host interface the module was built against; see [NativeModuleVerifier.HOST_API]. */
    val hostApi: Int,
    val minSdk: Int = 26,
    val abi: String,
    /** Which trusted key signed it; see [NativeModuleTrust]. */
    val keyId: String,
    /** The libraries to load, in order, as paths in [files]. */
    val libraries: List<String>,
    val files: List<NativeModuleFile>,
    val license: String = "",
) {
    companion object {
        private val json = Json { ignoreUnknownKeys = true }

        fun parse(bytes: ByteArray): NativeModuleManifest = json.decodeFromString(serializer(), bytes.decodeToString())
    }
}

@Serializable
data class NativeModuleFile(val path: String, val size: Long, val sha256: String)
