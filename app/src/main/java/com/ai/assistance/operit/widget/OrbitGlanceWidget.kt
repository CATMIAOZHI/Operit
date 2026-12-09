package com.ai.assistance.operit.widget

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ExperimentalGlanceApi
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.layout.*
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import coil.decode.BitmapFactoryDecoder
import coil.request.ImageRequest
import coil.size.Scale
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.ui.features.orbit.OrbitLogoDefaults
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext

internal data class OrbitWidgetIdentity(
    val id: String?, val name: String, val picture: String?, val pet: Boolean,
    val coreColor: String?, val ringColor: String?, val paused: Boolean,
) {
    companion object {
        fun from(settings: OrbitSettings): OrbitWidgetIdentity {
            val orbit = settings.active?.takeUnless { it.deleting }
            return OrbitWidgetIdentity(orbit?.id, orbit?.name.orEmpty(), orbit?.avatarUri, orbit?.avatarPetId != null,
                orbit?.appearance?.logoUserColor, orbit?.appearance?.logoOrbitColor, settings.orbits.isNotEmpty() && orbit == null)
        }
    }
}

private enum class Layout { PORTRAIT, SHORTCUTS, DASHBOARD }

abstract class OrbitWidgetReceiver : GlanceAppWidgetReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (OperitApplication.isMainDataAccessAllowed(context)) super.onReceive(context, intent)
    }
}

class OrbitPortraitReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(Layout.PORTRAIT)
}
class OrbitShortcutsReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(Layout.SHORTCUTS)
}
class OrbitDashboardReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(Layout.DASHBOARD)
}

/** Wake only placed widgets when their displayed profile changes outside a Glance session. */
internal suspend fun updateOrbitWidgets(context: Context) {
    if (!OperitApplication.isMainDataAccessAllowed(context)) return
    val appWidgets = AppWidgetManager.getInstance(context)
    val glance = GlanceAppWidgetManager(context)
    for (receiver in listOf(OrbitPortraitReceiver(), OrbitShortcutsReceiver(), OrbitDashboardReceiver())) {
        for (id in appWidgets.getAppWidgetIds(ComponentName(context, receiver.javaClass))) {
            try {
                receiver.glanceAppWidget.update(context, glance.getGlanceIdBy(id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitWidget", "Could not update widget $id", e)
            }
        }
    }
}

private class OrbitWidget(private val layout: Layout) : GlanceAppWidget() {
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        if (!OperitApplication.isMainDataAccessAllowed(context)) return
        val profile = OrbitPreferences.getInstance(context).settingsFlow.map(OrbitWidgetIdentity::from).distinctUntilChanged()
        suspend fun render(identity: OrbitWidgetIdentity) = identity to avatarThumbnail(context, identity)
        val initial = render(profile.first())
        provideContent {
            // update() reuses a live Glance composition. Observe subsequent identity changes there.
            val rendered by remember { profile.map { if (it == initial.first) initial else render(it) } }.collectAsState(initial)
            WidgetContent(context, layout, rendered.first, rendered.second)
        }
    }
}

/** A still image of at most 144 × 144 pixels crosses the launcher binder, including for a live pet. */
private suspend fun avatarThumbnail(context: Context, profile: OrbitWidgetIdentity): Bitmap = withContext(Dispatchers.IO) {
    val side = 144
    val drawable = profile.picture?.let { picture ->
        OperitApplication.globalImageLoader.execute(
            ImageRequest.Builder(context).data(picture).size(side).scale(Scale.FIT)
                .decoderFactory(BitmapFactoryDecoder.Factory()).allowHardware(false).build()
        ).drawable
    }
    val bitmap = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    val radius = side / 2f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    canvas.drawCircle(radius, radius, radius, paint)
    if (drawable != null && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        val scale = if (profile.pet) side * 0.84f / maxOf(width, height) else side.toFloat() / minOf(width, height)
        canvas.clipPath(Path().apply { addCircle(radius, radius, radius, Path.Direction.CW) })
        canvas.translate((side - width * scale) / 2, (side - height * scale) / 2)
        canvas.scale(scale, scale)
        drawable.mutate().setBounds(0, 0, width, height)
        drawable.draw(canvas)
    } else {
        canvas.scale(side / 36f, side / 36f)
        canvas.translate(6f, 6f)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1.8f
        paint.strokeCap = Paint.Cap.ROUND
        paint.color = Color.parseColor(profile.ringColor ?: OrbitLogoDefaults.ORBIT_HEX)
        canvas.drawArc(2f, 2f, 22f, 22f, -33.5f, 133.5f, false, paint)
        canvas.drawArc(2f, 2f, 22f, 22f, 146.5f, 133.5f, false, paint)
        canvas.drawCircle(19f, 5f, 2f, paint)
        canvas.drawCircle(5f, 19f, 2f, paint)
        paint.color = Color.parseColor(profile.coreColor ?: OrbitLogoDefaults.USER_HEX)
        canvas.drawCircle(12f, 12f, 3f, paint)
    }
    bitmap
}

private enum class Shortcut(val action: OrbitWidgetAction, val icon: Int, val label: Int) {
    Voice(OrbitWidgetAction.DICTATE, R.drawable.orbit_widget_mic, R.string.voice_draft_button),
    Write(OrbitWidgetAction.WRITE, R.drawable.orbit_widget_write, R.string.orbit_widget_write),
    Chat(OrbitWidgetAction.CHAT, R.drawable.orbit_widget_chat, R.string.orbit_tab_chat),
    Feed(OrbitWidgetAction.FEED, R.drawable.orbit_widget_feed, R.string.orbit_tab_feed),
    Ideas(OrbitWidgetAction.IDEAS, R.drawable.orbit_widget_ideas, R.string.orbit_tab_ideas),
    Goals(OrbitWidgetAction.GOALS, R.drawable.orbit_widget_goals, R.string.orbit_tab_goals),
    Builds(OrbitWidgetAction.BUILDS, R.drawable.orbit_widget_builds, R.string.orbit_tab_builds),
}

@OptIn(ExperimentalGlanceApi::class)
@Composable
private fun WidgetContent(context: Context, layout: Layout, profile: OrbitWidgetIdentity, avatar: Bitmap) {
    fun click(action: OrbitWidgetAction) = actionStartActivity(OrbitWidgetLaunch(action, profile.id).intent(context))
    val open = click(if (profile.id == null) OrbitWidgetAction.OPEN else OrbitWidgetAction.CHAT)
    val card = GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.orbit_widget_card), ContentScale.FillBounds)
    val name = if (profile.id != null) profile.name.ifBlank { context.getString(R.string.nav_orbit) }
        else context.getString(if (profile.paused) R.string.orbit_run_paused else R.string.orbit_create)
    val style = TextStyle(color = ColorProvider(R.color.orbit_widget_ink), fontSize = 16.sp, fontWeight = FontWeight.Bold)
    if (layout == Layout.PORTRAIT || profile.id == null) {
        if (layout == Layout.SHORTCUTS) {
            Row(card.clickable(open).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Image(ImageProvider(avatar), null, GlanceModifier.size(36.dp))
                Spacer(GlanceModifier.width(8.dp))
                Text(name, style = style, maxLines = 1)
            }
        } else {
            Column(card.clickable(open).padding(6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalAlignment = Alignment.CenterHorizontally) {
                Image(ImageProvider(avatar), null, GlanceModifier.size(54.dp))
                Spacer(GlanceModifier.height(4.dp))
                Text(name, style = style, maxLines = 1)
            }
        }
        return
    }
    Column(card.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(GlanceModifier.defaultWeight().height(40.dp).clickable(open), verticalAlignment = Alignment.CenterVertically) {
                Image(ImageProvider(avatar), null, GlanceModifier.size(36.dp))
                Spacer(GlanceModifier.width(6.dp))
                Text(name, style = style, maxLines = 1)
            }
            for (button in listOf(Shortcut.Voice, Shortcut.Write)) {
                Box(GlanceModifier.size(44.dp, 40.dp).clickable(click(button.action)), contentAlignment = Alignment.Center) {
                    Box(GlanceModifier.size(36.dp).background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds),
                        contentAlignment = Alignment.Center) {
                        Image(ImageProvider(button.icon), context.getString(button.label), GlanceModifier.size(20.dp))
                    }
                }
            }
        }
        if (layout == Layout.DASHBOARD) {
            Spacer(GlanceModifier.height(10.dp))
            Row(GlanceModifier.fillMaxWidth().height(42.dp)
                .background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds)) {
                for (tab in listOf(Shortcut.Chat, Shortcut.Feed, Shortcut.Ideas, Shortcut.Goals, Shortcut.Builds)) {
                    Box(GlanceModifier.defaultWeight().fillMaxHeight().clickable(click(tab.action)), contentAlignment = Alignment.Center) {
                        Image(ImageProvider(tab.icon), context.getString(tab.label), GlanceModifier.size(21.dp))
                    }
                }
            }
        }
    }
}
