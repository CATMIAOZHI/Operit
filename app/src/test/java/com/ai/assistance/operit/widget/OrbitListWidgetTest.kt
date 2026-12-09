package com.ai.assistance.operit.widget

import android.app.Application
import android.content.Intent
import android.os.Parcel
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitGoalEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.stats.JdbcSQLiteDriver
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository.Board
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository.Item
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitListWidgetTest {
    private val context: Application get() = ApplicationProvider.getApplicationContext()
    private fun idea(id: String, time: Long) = Item(id, id, "summary", "", "OPEN", 0, time, time, 0, emptyList())

    @Test fun ideasFollowPageVisibilityAndNewestThree() {
        val items = listOf(idea("old", 1), idea("latest", 9), idea("expired", 10).copy(expiresAt = 99),
            idea("liked", 8).copy(vote = 1, expiresAt = 99), idea("third", 6), idea("built", 12).copy(state = "BUILT"))
        assertEquals(listOf("latest", "liked", "third"), widgetBoardRows(Board.IDEAS, items, 100).map { it.id })
    }

    @Test fun feedHidesCardReferencesAndRowsHaveDistinctLaunchIntents() {
        val items = listOf(idea("One", 1).copy(body = "News.\n```a2ui-ref\ncard\n```"), idea("Two", 2))
        val rows = widgetBoardRows(Board.FEED, items, 0)
        assertEquals("News.", rows.last().summary)
        val intents = rows.map { OrbitWidgetLaunch(OrbitWidgetAction.FEED, "owner", it.id).intent(context) }
        assertFalse(Intent.FilterComparison(intents[0]) == Intent.FilterComparison(intents[1]))
        assertEquals("Two", OrbitWidgetLaunch.from(intents.first())?.itemId)
    }

    @Test fun goalRowsAreActiveOwnerScopedAndCountOnlyTheirOwnSteps() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setDriver(JdbcSQLiteDriver.forRobolectric()).build()
        try {
            val dao = db.orbitTaskDao()
            val base = OrbitGoalEntity("one", "owner", "Title", "a".repeat(300), "ACTIVE", 1, 1, 1)
            dao.insertGoal(base)
            dao.insertGoal(base.copy(id = "two", updatedAt = 2))
            dao.insertGoal(base.copy(id = "three", updatedAt = 3))
            dao.insertGoal(base.copy(id = "four", updatedAt = 4))
            dao.insertGoal(base.copy(id = "paused", state = "PAUSED", updatedAt = 5))
            dao.insertGoal(base.copy(id = "foreign", orbitId = "other", updatedAt = 6))
            val step = OrbitTaskEntity("step", "owner", "", "", "", "ONCE", "", 0, 0, "ALWAYS", "DONE",
                1, 0, "", "", 0, 0, goalId = "four")
            dao.insertTask(step)
            dao.insertTask(step.copy(id = "pending", state = "ACTIVE"))
            dao.insertTask(step.copy(id = "foreign-step", orbitId = "other"))
            val goals = dao.observeWidgetGoals("owner").first()
            assertEquals(listOf("four", "three", "two"), goals.map { it.id })
            assertEquals(1 to 2, goals.first().let { it.done to it.steps })
            assertEquals(0, goals.last().steps)
            assertEquals(180, goals.last().plan.length)
        } finally {
            db.close()
        }
    }

    @OptIn(ExperimentalGlanceRemoteViewsApi::class)
    @Test fun launcherInflatesCardsAndLockRemovesAllRowText() = runBlocking {
        val rows = (1..3).map { WidgetRow("id-$it", "Private title $it", "Private summary $it") }
        for (locked in listOf(false, true)) {
            val panel = GlanceRemoteViews().compose(context, DpSize(250.dp, 180.dp)) {
                OrbitListContent(context, OrbitListKind.IDEAS, WidgetAccess("owner", locked, false), rows, 100)
            }.remoteViews
            val parcel = Parcel.obtain()
            val views = try {
                panel.writeToParcel(parcel, 0)
                parcel.setDataPosition(0)
                RemoteViews.CREATOR.createFromParcel(parcel).apply(context, FrameLayout(context))
            } finally {
                parcel.recycle()
            }
            fun labels(view: View): List<String> = when (view) {
                is TextView -> listOf(view.text.toString())
                is ViewGroup -> (0 until view.childCount).flatMap { labels(view.getChildAt(it)) }
                else -> emptyList()
            }
            val text = labels(views)
            for (row in rows) {
                assertEquals(!locked, row.title in text)
                assertEquals(!locked, row.summary in text)
            }
        }
    }
}
