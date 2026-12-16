package com.ai.assistance.operit.features.orbit.modules

import android.content.Context
import androidx.annotation.StringRes

/**
 * Messages of the proxy and Live2D code that reach the user, in the app's language. They are
 * made far from any screen (in the proxy process, on the render thread), so the context is bound
 * once per process. Unbound (in unit tests) a message is just its resource name.
 */
object OrbitModuleText {
    @Volatile private var context: Context? = null

    fun bind(context: Context) {
        // An Application still being attached has no application context yet; its base serves.
        this.context = context.applicationContext ?: context
    }

    fun get(@StringRes id: Int, vararg args: Any): String =
        context?.getString(id, *args) ?: "#$id${if (args.isEmpty()) "" else args.joinToString(prefix = ":", separator = ",")}"
}
