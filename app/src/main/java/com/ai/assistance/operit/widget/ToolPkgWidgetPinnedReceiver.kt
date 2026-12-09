package com.ai.assistance.operit.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.glance.appwidget.GlanceAppWidgetManager
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.util.AppLogger
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private const val EXTRA_SELECTION = "toolpkg.widget.SELECTION"

internal fun requestToolPkgWidgetPin(context: Context, widget: PackageManager.ToolPkgDesktopWidget) {
    val manager = AppWidgetManager.getInstance(context)
    var callback: PendingIntent? = null
    val requested = try {
        if (manager.isRequestPinAppWidgetSupported) {
            // The launcher supplies the new instance ID. Each confirmation belongs to one request.
            val intent = Intent(context, ToolPkgWidgetPinnedReceiver::class.java).apply {
                data = Uri.fromParts("toolpkg-widget-pin", UUID.randomUUID().toString(), null)
                putExtra(EXTRA_SELECTION, ToolPkgDesktopWidgetHost.pinToken(widget))
            }
            val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            callback = PendingIntent.getBroadcast(context, 0, intent, PendingIntent.FLAG_ONE_SHOT or mutable)
            manager.requestPinAppWidget(ComponentName(context, ToolPkgDesktopWidgetReceiver::class.java), null, callback)
        } else false
    } catch (e: RuntimeException) {
        AppLogger.w("ToolPkgWidget", "Launcher could not start the pin request", e)
        false
    }
    if (!requested) {
        callback?.cancel()
        Toast.makeText(context, R.string.toolpkg_widget_pin_unavailable, Toast.LENGTH_LONG).show()
    }
}

/** Only the explicit success PendingIntent can deliver the selected plugin to this private receiver. */
class ToolPkgWidgetPinnedReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!OperitApplication.isMainDataAccessAllowed(context)) return
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return
        val pending = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                if (bindPinnedWidget(context, id, intent)) {
                    ToolPkgDesktopGlanceWidget().update(context, GlanceAppWidgetManager(context).getGlanceIdBy(id))
                }
            } catch (e: Exception) {
                AppLogger.w("ToolPkgWidget", "Could not bind pinned widget $id", e)
            } finally {
                pending.finish()
            }
        }
    }
}

internal fun bindPinnedWidget(context: Context, id: Int, confirmation: Intent): Boolean {
    val selection = confirmation.getStringExtra(EXTRA_SELECTION) ?: return false
    val provider = ComponentName(context, ToolPkgDesktopWidgetReceiver::class.java)
    if (AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider != provider) return false
    if (!ToolPkgDesktopWidgetHost.savePinnedSelection(context, id, selection)) return false
    // A launcher may delete the widget while the preferences are being committed.
    if (AppWidgetManager.getInstance(context).getAppWidgetInfo(id)?.provider == provider) return true
    ToolPkgDesktopWidgetHost.clearSelection(context, id)
    return false
}
