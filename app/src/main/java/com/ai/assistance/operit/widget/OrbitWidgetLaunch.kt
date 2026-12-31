package com.ai.assistance.operit.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.staticCompositionLocalOf

/**
 * Where a launch goes. SETTINGS and ABOUT are not on a widget: the app icon's own shortcut and the
 * notifications of an update ask for them, for whichever Orbit is running (they name none).
 */
internal enum class OrbitWidgetAction { OPEN, CHAT, FEED, IDEAS, GOALS, BUILDS, DICTATE, WRITE, SETTINGS, ABOUT }

/** The identity of each tap matters, including two consecutive taps on the same shortcut. */
internal class OrbitWidgetLaunch(val action: OrbitWidgetAction, val orbitId: String?, val itemId: String? = null) {
    fun intent(context: Context) = Intent("$PREFIX${action.name}")
        .setClassName(context, ENTRY)
        .setData(Uri.Builder().scheme("orbit-widget").authority(context.packageName)
            .appendPath(action.name).appendPath(orbitId.orEmpty()).apply { itemId?.let(::appendPath) }.build())
        .putExtra(ORBIT, orbitId)
        .putExtra(ITEM, itemId)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    companion object {
        // Only our widget PendingIntents can enter through this private MainActivity alias.
        private const val ENTRY = "com.ai.assistance.operit.widget.OrbitWidgetEntry"
        private const val PREFIX = "com.ai.assistance.operit.widget.ORBIT."
        private const val ORBIT = "orbit_widget_owner"
        private const val ITEM = "orbit_widget_item"

        fun from(intent: Intent?): OrbitWidgetLaunch? {
            if (intent?.component?.className != ENTRY) return null
            val action = OrbitWidgetAction.entries.firstOrNull { "$PREFIX${it.name}" == intent.action } ?: return null
            return OrbitWidgetLaunch(action, intent.getStringExtra(ORBIT), intent.getStringExtra(ITEM))
        }
    }
}

internal val LocalOrbitWidgetLaunch = staticCompositionLocalOf<OrbitWidgetLaunch?> { null }
internal val LocalConsumeOrbitWidget = staticCompositionLocalOf<(OrbitWidgetLaunch) -> Unit> { {} }
