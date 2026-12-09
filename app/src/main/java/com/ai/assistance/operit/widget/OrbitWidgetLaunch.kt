package com.ai.assistance.operit.widget

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.runtime.staticCompositionLocalOf

internal enum class OrbitWidgetAction { OPEN, CHAT, FEED, IDEAS, GOALS, BUILDS, DICTATE, WRITE }

/** The identity of each tap matters, including two consecutive taps on the same shortcut. */
internal class OrbitWidgetLaunch(val action: OrbitWidgetAction, val orbitId: String?) {
    fun intent(context: Context) = Intent("$PREFIX${action.name}")
        .setClassName(context, ENTRY)
        .setData(Uri.Builder().scheme("orbit-widget").authority(context.packageName)
            .appendPath(action.name).appendPath(orbitId.orEmpty()).build())
        .putExtra(ORBIT, orbitId)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)

    companion object {
        // Only our widget PendingIntents can enter through this private MainActivity alias.
        private const val ENTRY = "com.ai.assistance.operit.widget.OrbitWidgetEntry"
        private const val PREFIX = "com.ai.assistance.operit.widget.ORBIT."
        private const val ORBIT = "orbit_widget_owner"

        fun from(intent: Intent?): OrbitWidgetLaunch? {
            if (intent?.component?.className != ENTRY) return null
            val action = OrbitWidgetAction.entries.firstOrNull { "$PREFIX${it.name}" == intent.action } ?: return null
            return OrbitWidgetLaunch(action, intent.getStringExtra(ORBIT))
        }
    }
}

internal val LocalOrbitWidgetLaunch = staticCompositionLocalOf<OrbitWidgetLaunch?> { null }
internal val LocalConsumeOrbitWidget = staticCompositionLocalOf<(OrbitWidgetLaunch) -> Unit> { {} }
