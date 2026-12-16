package com.ai.assistance.operit.features.orbit.modules

import java.security.KeyFactory
import java.security.PublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The keys Orbit accepts native modules from, and which modules each may sign. Only modules the
 * app knows ([KNOWN]) can be installed at all: native code runs with the app's own rights.
 */
class NativeModuleTrust(private val keys: Map<String, Pair<PublicKey, Set<String>>>) {
    fun keyFor(keyId: String, moduleId: String): PublicKey? =
        keys[keyId]?.takeIf { moduleId in it.second }?.first

    companion object {
        const val PROXY = "orbit.proxy"
        const val LIVE2D = "orbit.live2d"
        val KNOWN = setOf(PROXY, LIVE2D)

        /** The release key; its private half stays with whoever publishes the modules. */
        private const val RELEASE_KEY_ID = "orbit-2026"
        private const val RELEASE_KEY =
            "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEqYBojF9+HeOjPNJ67LnPm/8gUvqiRGT5KomiFzM8ddtXJVM56NOYMDUfRxxnPOlkkprC1cPM3OTnqw11SZgOJQ=="

        fun ecKey(base64: String): PublicKey =
            KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(base64)))

        val release: NativeModuleTrust by lazy { NativeModuleTrust(mapOf(RELEASE_KEY_ID to (ecKey(RELEASE_KEY) to KNOWN))) }
    }
}
