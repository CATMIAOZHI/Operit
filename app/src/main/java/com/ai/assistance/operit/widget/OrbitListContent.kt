package com.ai.assistance.operit.widget

import android.content.Context
import android.content.Intent
import android.text.format.DateFormat
import android.util.TypedValue
import android.widget.RemoteViews
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ExperimentalGlanceApi
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.action.clickable
import androidx.glance.appwidget.AndroidRemoteViews
import androidx.glance.appwidget.action.actionSendBroadcast
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.background
import androidx.glance.layout.*
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import com.ai.assistance.operit.R
import java.util.Date

@Composable
@OptIn(ExperimentalGlanceApi::class)
internal fun OrbitListContent(context: Context, kind: OrbitListKind, access: WidgetAccess, rows: List<WidgetRow>?, updated: Long) {
    fun open(id: String? = null) = actionStartActivity(OrbitWidgetLaunch(kind.tab, access.owner, id).intent(context))
    val refresh = actionSendBroadcast(Intent(context, kind.receiver).setAction(OrbitListReceiver.REFRESH))
    val message = when {
        access.locked -> R.string.orbit_widget_locked
        access.owner == null -> if (access.paused) R.string.orbit_widget_resume else R.string.orbit_widget_start
        rows == null -> R.string.orbit_widget_load_error
        rows.isEmpty() -> kind.empty
        else -> null
    }
    Column(GlanceModifier.fillMaxSize().background(ImageProvider(R.drawable.orbit_widget_card), ContentScale.FillBounds)
        .clickable(open()).padding(horizontal = 14.dp, vertical = 8.dp)) {
        Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(GlanceModifier.defaultWeight()) {
                ListText(context, context.getString(kind.title), titleSize = 20)
                if (!access.locked && access.owner != null && rows != null) {
                    val time = DateFormat.getTimeFormat(context).format(Date(updated))
                    ListText(context, context.getString(R.string.orbit_widget_updated, time), lines = 1)
                }
            }
            if (!access.locked && access.owner != null) {
                Box(GlanceModifier.size(42.dp, 40.dp).clickable(refresh), contentAlignment = Alignment.Center) {
                    Box(GlanceModifier.size(34.dp).background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds),
                        contentAlignment = Alignment.Center) {
                        Image(ImageProvider(R.drawable.orbit_widget_refresh), context.getString(R.string.orbit_widget_refresh), GlanceModifier.size(17.dp))
                    }
                }
            }
        }
        if (message != null) {
            val hint = when {
                access.locked || (access.owner == null && access.paused) ->
                    context.getString(R.string.orbit_widget_open_tab, context.getString(R.string.nav_orbit))
                access.owner == null -> context.getString(R.string.orbit_create)
                rows == null -> context.getString(R.string.orbit_widget_refresh)
                else -> context.getString(R.string.orbit_widget_open_tab, context.getString(kind.title))
            }
            val state = RemoteViews(context.packageName, R.layout.orbit_widget_list_state).apply {
                setImageViewResource(R.id.orbit_widget_state_icon, if (access.locked) R.drawable.orbit_widget_lock else kind.icon)
                setTextViewText(R.id.orbit_widget_state_title, context.getString(message))
                setTextViewText(R.id.orbit_widget_state_action, hint)
            }
            AndroidRemoteViews(state, GlanceModifier.fillMaxWidth().defaultWeight()
                .clickable(if (message == R.string.orbit_widget_load_error) refresh else open()))
        } else {
            Spacer(GlanceModifier.height(3.dp))
            for (row in rows.orEmpty()) {
                Row(GlanceModifier.fillMaxWidth().defaultWeight().clickable(open(row.id)), verticalAlignment = Alignment.CenterVertically) {
                    Box(GlanceModifier.size(36.dp).background(ImageProvider(R.drawable.orbit_widget_pill), ContentScale.FillBounds),
                        contentAlignment = Alignment.Center) {
                        if (row.emoji.isBlank()) Image(ImageProvider(kind.icon), null, GlanceModifier.size(19.dp))
                        else Text(row.emoji, style = TextStyle(fontSize = 20.sp), maxLines = 1)
                    }
                    Spacer(GlanceModifier.width(10.dp))
                    Column(GlanceModifier.defaultWeight()) {
                        ListText(context, row.title, titleSize = 15)
                        if (row.summary.isNotBlank()) ListText(context, row.summary)
                    }
                }
            }
            repeat(3 - rows.orEmpty().size) { Spacer(GlanceModifier.defaultWeight()) }
        }
    }
}

/** XML color resources let the launcher apply the night palette even on Android 10 and 11. */
@Composable
private fun ListText(context: Context, text: String, titleSize: Int? = null, lines: Int = 2) {
    val layout = if (titleSize == null) R.layout.orbit_widget_list_summary else R.layout.orbit_widget_list_title
    val views = RemoteViews(context.packageName, layout).apply {
        setTextViewText(R.id.orbit_widget_text, text)
        if (titleSize != null) setTextViewTextSize(R.id.orbit_widget_text, TypedValue.COMPLEX_UNIT_SP, titleSize.toFloat())
        else setInt(R.id.orbit_widget_text, "setMaxLines", lines)
    }
    AndroidRemoteViews(views)
}
