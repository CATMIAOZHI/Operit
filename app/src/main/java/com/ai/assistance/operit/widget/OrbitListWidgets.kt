package com.ai.assistance.operit.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.GlanceRemoteViews
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.application.OperitApplication
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository.Board
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

internal enum class OrbitListKind(
    val tab: OrbitWidgetAction, val title: Int, val empty: Int, val icon: Int,
    val receiver: Class<out AppWidgetProvider>,
) {
    IDEAS(OrbitWidgetAction.IDEAS, R.string.orbit_tab_ideas, R.string.orbit_widget_no_ideas, R.drawable.orbit_widget_ideas, OrbitIdeasReceiver::class.java),
    FEED(OrbitWidgetAction.FEED, R.string.orbit_tab_feed, R.string.orbit_widget_no_posts, R.drawable.orbit_widget_feed, OrbitFeedReceiver::class.java),
    GOALS(OrbitWidgetAction.GOALS, R.string.orbit_tab_goals, R.string.orbit_widget_no_goals, R.drawable.orbit_widget_goals, OrbitGoalsReceiver::class.java),
}

internal data class WidgetRow(val id: String, val title: String, val summary: String, val emoji: String = "", val expiresAt: Long = 0)
internal data class WidgetAccess(val owner: String?, val locked: Boolean, val paused: Boolean) {
    companion object {
        fun from(settings: OrbitSettings) = WidgetAccess(settings.active?.takeUnless { it.deleting }?.id,
            settings.appLock, settings.orbits.isNotEmpty())
    }
}

internal fun widgetBoardRows(board: Board, items: List<OrbitBoardRepository.Item>, now: Long): List<WidgetRow> =
    items.asSequence().filter {
        board == Board.FEED || it.state == "OPEN" && (it.liked || it.expiresAt == 0L || it.expiresAt > now)
    }.sortedByDescending { it.createdAt }.take(3).map {
        val body = if (board == Board.FEED) OrbitBoardRepository.withoutCardFences(it.body) else it.body
        WidgetRow(it.id, it.title, body.trim().take(180).replace(Regex("\\s+"), " "), it.emoji,
            if (board == Board.IDEAS && !it.liked) it.expiresAt else 0)
    }.toList()

class OrbitIdeasReceiver : OrbitListReceiver()
class OrbitFeedReceiver : OrbitListReceiver()
class OrbitGoalsReceiver : OrbitListReceiver()

abstract class OrbitListReceiver : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!OperitApplication.isMainDataAccessAllowed(context)) return
        val kind = OrbitListKind.entries.first { it.receiver == javaClass }
        when (intent.action) {
            AppWidgetManager.ACTION_APPWIDGET_UPDATE, AppWidgetManager.ACTION_APPWIDGET_OPTIONS_CHANGED,
            AppWidgetManager.ACTION_APPWIDGET_DELETED, AppWidgetManager.ACTION_APPWIDGET_RESTORED,
            AppWidgetManager.ACTION_APPWIDGET_DISABLED, REFRESH -> {
                val pending = goAsync()
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        // A button press also works after process death. Keep the receiver alive
                        // through publication, within Android's broadcast time limit.
                        withTimeoutOrNull(8_000L) { OrbitListWidgets.refresh(context.applicationContext, kind) }
                    } finally {
                        pending.finish()
                    }
                }
            }
            else -> super.onReceive(context, intent)
        }
    }

    companion object {
        const val REFRESH = "com.ai.assistance.operit.widget.REFRESH_ORBIT_LIST"
    }
}

/** Only placed panels subscribe to their board/Room query. Each kind publishes in order. */
internal object OrbitListWidgets {
    private class Updates {
        val requested = MutableStateFlow(0L)
        val published = MutableStateFlow(-1L)
    }
    private val updates = OrbitListKind.entries.associateWith { Updates() }

    // Locale and theme changes also affect panels whose data is empty or private.
    fun configurationChanged() {
        updates.values.forEach { state -> state.requested.update { it + 1 } }
    }

    suspend fun refresh(context: Context, kind: OrbitListKind) {
        OrbitPreferences.getInstance(context)
        val state = updates.getValue(kind)
        val request = state.requested.updateAndGet { it + 1 }
        state.published.first { it >= request }
    }

    @OptIn(androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi::class)
    fun observe(context: Context, preferences: OrbitPreferences, scope: CoroutineScope) {
        for ((kind, updates) in updates) scope.launch {
            val manager = AppWidgetManager.getInstance(context)
            val component = ComponentName(context, kind.receiver)
            val composer = GlanceRemoteViews()
            updates.requested.collectLatest { request ->
                try {
                    val ids = manager.getAppWidgetIds(component)
                    if (ids.isEmpty() || !OperitApplication.isMainDataAccessAllowed(context)) {
                        if (kind == OrbitListKind.IDEAS) scheduleIdeasExpiry(context, null)
                        updates.published.value = request
                        return@collectLatest
                    }
                    preferences.settingsFlow.map(WidgetAccess::from).distinctUntilChanged().collectLatest { access ->
                        val rows = if (access.locked || access.owner == null) flowOf(emptyList())
                            else flow { emitAll(rows(context, kind, access.owner)) }
                        rows.distinctUntilChanged().catch { error ->
                            AppLogger.w("OrbitWidget", "Could not read ${kind.name}", error)
                            emit(null)
                        }.collect { data ->
                            val time = System.currentTimeMillis()
                            val views = composer.compose(context, DpSize(250.dp, 180.dp)) {
                                OrbitListContent(context, kind, access, data, time)
                            }.remoteViews
                            // A slow file read/composition from before a pause or lock must never
                            // replace the new privacy card. No widget text is stored on disk here.
                            if (OperitApplication.isMainDataAccessAllowed(context) &&
                                WidgetAccess.from(preferences.current()) == access) {
                                manager.updateAppWidget(ids, views)
                                if (kind == OrbitListKind.IDEAS) scheduleIdeasExpiry(context, nextExpiry(data))
                                updates.published.value = request
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("OrbitWidget", "Could not update ${kind.name}", e)
                    updates.published.value = request
                }
            }
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun rows(context: Context, kind: OrbitListKind, owner: String): Flow<List<WidgetRow>?> {
        if (kind == OrbitListKind.GOALS) {
            return AppDatabase.getDatabase(context).orbitTaskDao().observeWidgetGoals(owner).map { goals ->
                goals.map { goal ->
                    val progress = context.getString(R.string.orbit_goal_progress, goal.done, goal.steps)
                    WidgetRow(goal.id, goal.title, if (goal.steps == 0 && goal.plan.isNotBlank()) goal.plan else progress)
                }
            }
        }
        val board = if (kind == OrbitListKind.FEED) Board.FEED else Board.IDEAS
        val repository = OrbitBoardRepository(context, owner, board)
        return repository.observe().onStart { repository.list() }.filterNotNull().transformLatest { items ->
            do {
                val now = System.currentTimeMillis()
                val shown = widgetBoardRows(board, items, now)
                val nextExpiry = nextExpiry(shown)
                emit(shown)
                if (nextExpiry == null) break
                delay((nextExpiry - now).coerceAtLeast(1L))
            } while (true)
        }
    }

    private fun nextExpiry(rows: List<WidgetRow>?): Long? =
        rows.orEmpty().asSequence().map { it.expiresAt }.filter { it > 0 }.minOrNull()

    /** Android keeps the next local refresh even when it reclaims our process. Never wake the device. */
    private fun scheduleIdeasExpiry(context: Context, at: Long?) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, OrbitIdeasReceiver::class.java).setAction(OrbitListReceiver.REFRESH)
        val flags = PendingIntent.FLAG_IMMUTABLE or if (at == null) PendingIntent.FLAG_NO_CREATE else PendingIntent.FLAG_UPDATE_CURRENT
        val operation = PendingIntent.getBroadcast(context, 1, intent, flags) ?: return
        if (at == null) alarms.cancel(operation) else alarms.set(AlarmManager.RTC, at, operation)
    }
}
