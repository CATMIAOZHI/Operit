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
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ExperimentalGlanceApi
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.provideContent
import androidx.glance.background
import androidx.glance.color.ColorProvider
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
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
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

internal enum class OrbitShortcutLayout { PORTRAIT, SHORTCUTS, DASHBOARD }

abstract class OrbitWidgetReceiver : GlanceAppWidgetReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (OperitApplication.isMainDataAccessAllowed(context)) super.onReceive(context, intent)
    }
}

class OrbitPortraitReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(OrbitShortcutLayout.PORTRAIT)
}
class OrbitShortcutsReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(OrbitShortcutLayout.SHORTCUTS)
}
class OrbitDashboardReceiver : OrbitWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = OrbitWidget(OrbitShortcutLayout.DASHBOARD)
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

private class OrbitWidget(private val layout: OrbitShortcutLayout) : GlanceAppWidget() {
    override val sizeMode = SizeMode.Responsive(when (layout) {
        OrbitShortcutLayout.PORTRAIT -> setOf(DpSize(110.dp, 110.dp), DpSize(136.dp, 148.dp))
        OrbitShortcutLayout.SHORTCUTS -> setOf(DpSize(250.dp, 40.dp), DpSize(280.dp, 60.dp))
        OrbitShortcutLayout.DASHBOARD -> setOf(DpSize(250.dp, 110.dp), DpSize(300.dp, 146.dp), DpSize(320.dp, 176.dp))
    })
    override suspend fun provideGlance(context: Context, id: GlanceId) {
        if (!OperitApplication.isMainDataAccessAllowed(context)) return
        val profile = OrbitPreferences.getInstance(context).settingsFlow.map(OrbitWidgetIdentity::from).distinctUntilChanged()
        suspend fun render(identity: OrbitWidgetIdentity) = identity to avatarThumbnail(context, identity)
        val initial = render(profile.first())
        coroutineScope {
            // A responsive widget composes more than one size. Decode each avatar once per session.
            val pictures = profile.map { if (it == initial.first) initial else render(it) }
                .stateIn(this, SharingStarted.Lazily, initial)
            provideContent {
                val rendered by pictures.collectAsState()
                WidgetContent(context, layout, rendered.first, rendered.second)
            }
        }
    }
}

/** A still image of at most 144 × 144 pixels crosses the launcher binder, including for a live pet. */
internal suspend fun avatarThumbnail(context: Context, profile: OrbitWidgetIdentity): Bitmap = withContext(Dispatchers.IO) {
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
    if (drawable != null && drawable.intrinsicWidth > 0 && drawable.intrinsicHeight > 0) {
        canvas.drawCircle(radius, radius, radius, paint)
        val width = drawable.intrinsicWidth
        val height = drawable.intrinsicHeight
        val scale = if (profile.pet) side * 0.84f / maxOf(width, height) else side.toFloat() / minOf(width, height)
        canvas.clipPath(Path().apply { addCircle(radius, radius, radius, Path.Direction.CW) })
        canvas.translate((side - width * scale) / 2, (side - height * scale) / 2)
        canvas.scale(scale, scale)
        drawable.mutate().setBounds(0, 0, width, height)
        drawable.draw(canvas)
    } else {
        canvas.scale(side / 32f, side / 32f)
        canvas.translate(4f, 4f)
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

/** The same ink as the widget's XML parts, by day and by night: the launcher switches between them itself. */
private fun widgetInk(context: Context): ColorProvider {
    fun shade(id: Int) = androidx.compose.ui.graphics.Color(context.getColor(id))
    return ColorProvider(day = shade(R.color.orbit_widget_ink_day), night = shade(R.color.orbit_widget_ink_night))
}

@OptIn(ExperimentalGlanceApi::class)
@Composable
internal fun WidgetContent(context: Context, layout: OrbitShortcutLayout, profile: OrbitWidgetIdentity, avatar: Bitmap) {
    fun click(action: OrbitWidgetAction) = actionStartActivity(OrbitWidgetLaunch(action, profile.id).intent(context))
    val open = click(if (profile.id == null) OrbitWidgetAction.OPEN else OrbitWidgetAction.CHAT)
    val card = GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.orbit_widget_card), ContentScale.FillBounds)
    val name = if (profile.id != null) profile.name.ifBlank { context.getString(R.string.nav_orbit) }
        else context.getString(if (profile.paused) R.string.orbit_run_paused else R.string.orbit_create)
    val size = LocalSize.current
    val height = size.height
    val dashboard = layout == OrbitShortcutLayout.DASHBOARD
    val roomy = when (layout) {
        OrbitShortcutLayout.SHORTCUTS -> height >= 60.dp && size.width >= 280.dp
        OrbitShortcutLayout.PORTRAIT -> height >= 146.dp
        OrbitShortcutLayout.DASHBOARD -> height >= 146.dp && size.width >= 300.dp
    }
    val tallPanel = dashboard && height >= 176.dp && size.width >= 320.dp
    val nameSize = if (roomy) 20 else 17
    val style = TextStyle(color = widgetInk(context), fontSize = nameSize.sp,
        fontWeight = FontWeight.Bold)
    if (layout == OrbitShortcutLayout.PORTRAIT || profile.id == null) {
        if (layout == OrbitShortcutLayout.SHORTCUTS) {
            Row(card.clickable(open).padding(horizontal = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                WidgetAvatar(avatar, if (roomy) 48 else 36)
                Spacer(GlanceModifier.width(8.dp))
                Text(name, style = style, maxLines = 1)
            }
        } else {
            Box(card.clickable(open).padding(6.dp), contentAlignment = Alignment.Center) {
                // The launcher measures the name first, including after a font change with the app closed.
                val portrait = RemoteViews(context.packageName, R.layout.orbit_widget_portrait).apply {
                    setImageViewBitmap(R.id.orbit_widget_portrait_image, avatar)
                    setTextViewText(R.id.orbit_widget_portrait_name, name)
                    setTextViewTextSize(R.id.orbit_widget_portrait_name, TypedValue.COMPLEX_UNIT_SP, nameSize.toFloat())
                }
                AndroidRemoteViews(portrait, GlanceModifier.fillMaxWidth().height(if (roomy) 128.dp else 91.dp))
            }
        }
        return
    }
    val face = when { tallPanel -> 68; roomy && dashboard -> 58; roomy -> 48; else -> 36 }
    val buttonSize = if (tallPanel) 48.dp else if (roomy) 44.dp else 36.dp
    val target = if (tallPanel) 56 else if (roomy) 52 else 40
    val inset = if (dashboard && roomy) 16.dp else 12.dp
    val vertical = when { !dashboard -> 0.dp; tallPanel -> 18.dp; roomy -> 16.dp; else -> 8.dp }
    Column(card.padding(horizontal = inset, vertical = vertical), verticalAlignment = Alignment.CenterVertically) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(GlanceModifier.defaultWeight().height(maxOf(face, target).dp).clickable(open), verticalAlignment = Alignment.CenterVertically) {
                WidgetAvatar(avatar, face)
                Spacer(GlanceModifier.width(if (roomy) 10.dp else 8.dp))
                Text(name, style = style, maxLines = 1)
            }
            for (button in listOf(Shortcut.Voice, Shortcut.Write)) {
                Box(GlanceModifier.size((target + 2).dp, target.dp).clickable(click(button.action)), contentAlignment = Alignment.Center) {
                    Box(GlanceModifier.size(buttonSize).background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds),
                        contentAlignment = Alignment.Center) {
                        Image(ImageProvider(button.icon), context.getString(button.label), GlanceModifier.size(if (roomy) 23.dp else 20.dp))
                    }
                }
            }
        }
        if (dashboard) {
            Spacer(GlanceModifier.defaultWeight())
            Row(GlanceModifier.fillMaxWidth().height(if (tallPanel) 56.dp else if (roomy) 52.dp else 42.dp)
                .background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds)) {
                for (tab in listOf(Shortcut.Chat, Shortcut.Feed, Shortcut.Ideas, Shortcut.Goals, Shortcut.Builds)) {
                    Box(GlanceModifier.defaultWeight().fillMaxHeight().clickable(click(tab.action)), contentAlignment = Alignment.Center) {
                        Image(ImageProvider(tab.icon), context.getString(tab.label), GlanceModifier.size(if (roomy) 25.dp else 21.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun WidgetAvatar(avatar: Bitmap, size: Int) {
    Box(GlanceModifier.size(size.dp).background(ImageProvider(R.drawable.orbit_widget_avatar_plate), ContentScale.FillBounds),
        contentAlignment = Alignment.Center) {
        Image(ImageProvider(avatar), null, GlanceModifier.fillMaxSize())
    }
}
