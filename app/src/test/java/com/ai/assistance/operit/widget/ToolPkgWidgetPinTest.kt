package com.ai.assistance.operit.widget

import android.app.Application
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.packTool.PackageManager.ToolPkgDesktopWidget
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ToolPkgWidgetPinTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val manager = AppWidgetManager.getInstance(context)
    private val provider = ComponentName(context, ToolPkgDesktopWidgetReceiver::class.java)
    private val widget = ToolPkgDesktopWidget("demo", "demo", "today", "open", "render", "Today", "", "", null, 0)

    @Test fun confirmedRequestsCarryTheirOwnSelectionAndBindOnlyPluginInstances() = runBlocking {
        shadowOf(manager).addInstalledProvider(AppWidgetProviderInfo().also { it.provider = provider })
        shadowOf(manager).setRequestPinAppWidgetSupported(true)
        requestToolPkgWidgetPin(context, widget)
        requestToolPkgWidgetPin(context, widget.copy(widgetId = "other"))
        val confirmations = shadowOf(context).broadcastIntents.filter {
            it.component == ComponentName(context, ToolPkgWidgetPinnedReceiver::class.java)
        }
        assertEquals(2, confirmations.size)
        val ids = confirmations.map { it.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, -1) }
        assertNotEquals(ids[0], ids[1])
        assertNotEquals(confirmations[0].data, confirmations[1].data)
        for (i in confirmations.indices.reversed()) {
            assertTrue(bindPinnedWidget(context, ids[i], confirmations[i]))
        }
        assertEquals(ToolPkgDesktopWidgetHost.pinToken(widget), ToolPkgDesktopWidgetHost.observeSelectionKey(context, ids[0]).first())
        assertEquals(ToolPkgDesktopWidgetHost.pinToken(widget.copy(widgetId = "other")), ToolPkgDesktopWidgetHost.observeSelectionKey(context, ids[1]).first())
        val foreign = 9001
        shadowOf(manager).putWidgetInfo(foreign, AppWidgetProviderInfo().also {
            it.provider = ComponentName(context, OrbitPortraitReceiver::class.java)
        })
        assertFalse(bindPinnedWidget(context, foreign, confirmations.first()))
        assertNull(ToolPkgDesktopWidgetHost.observeSelectionKey(context, foreign).first())
        assertTrue(ToolPkgDesktopWidgetHost.saveSelection(context, ids[0], widget.copy(widgetId = "manual")))
        assertEquals("demo:manual", ToolPkgDesktopWidgetHost.observeSelectionKey(context, ids[0]).first())
    }

    @Test fun pinReferenceIsBoundedAndSurvivesChangesToPluginPresentation() {
        val oversized = widget.copy(widgetId = "w".repeat(1024))
        val token = ToolPkgDesktopWidgetHost.pinToken(oversized)
        assertTrue(token.length <= 128)
        assertEquals(token, ToolPkgDesktopWidgetHost.pinToken(oversized.copy(title = "Updated", icon = "x".repeat(4096))))
        assertNotEquals(token, ToolPkgDesktopWidgetHost.pinToken(oversized.copy(widgetId = oversized.widgetId + "2")))
        assertNotEquals(ToolPkgDesktopWidgetHost.pinToken(widget.copy(containerPackageName = "demo", widgetId = "x:y")),
            ToolPkgDesktopWidgetHost.pinToken(widget.copy(containerPackageName = "demo:x", widgetId = "y")))
    }

    @Test fun unsupportedLauncherExplainsWhyPinningIsUnavailable() {
        shadowOf(manager).setRequestPinAppWidgetSupported(false)
        requestToolPkgWidgetPin(context, widget)
        assertEquals(context.getString(R.string.toolpkg_widget_pin_unavailable), ShadowToast.getTextOfLatestToast())
        assertTrue(manager.getAppWidgetIds(provider).isEmpty())
    }
}
