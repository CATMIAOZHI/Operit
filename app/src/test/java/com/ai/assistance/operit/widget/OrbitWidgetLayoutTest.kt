package com.ai.assistance.operit.widget

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Rect
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.glance.appwidget.ExperimentalGlanceRemoteViewsApi
import androidx.glance.appwidget.GlanceRemoteViews
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalGlanceRemoteViewsApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitWidgetLayoutTest {
    private suspend fun inflate(context: Context, width: Int, height: Int, content: @Composable () -> Unit): FrameLayout {
        val views = GlanceRemoteViews().compose(context, DpSize(width.dp, height.dp), content = content).remoteViews
        return host(context, width, height, views)
    }

    private fun host(context: Context, width: Int, height: Int, views: RemoteViews): FrameLayout =
        FrameLayout(context).apply {
            addView(views.apply(context, this))
            val density = context.resources.displayMetrics.density
            measure(View.MeasureSpec.makeMeasureSpec((width * density).toInt(), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec((height * density).toInt(), View.MeasureSpec.EXACTLY))
            layout(0, 0, measuredWidth, measuredHeight)
        }

    private fun FrameLayout.bounds(view: View): Rect = Rect(0, 0, view.width, view.height).also {
        offsetDescendantRectToMyCoords(view, it)
    }

    private fun children(view: View): Sequence<View> = sequence {
        yield(view)
        if (view is ViewGroup) for (index in 0 until view.childCount) yieldAll(children(view.getChildAt(index)))
    }

    private fun FrameLayout.preview(directory: File?, name: String) {
        if (directory == null) return
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        draw(Canvas(bitmap))
        directory.mkdirs()
        val file = File(directory, "$name.png")
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test @GraphicsMode(GraphicsMode.Mode.LEGACY)
    fun launcherSizesKeepControlsVisibleAndEmptyContentCentered() = runBlocking { checkLayouts(null) }

    @Test @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun renderWidgetPreviews() = runBlocking {
        val output = System.getProperty("orbit.readme.shots")
        assumeTrue("Use the project's native screenshot runtime", output != null)
        checkLayouts(File(requireNotNull(output)))
    }

    private suspend fun checkLayouts(directory: File?) {
        for (night in listOf(false, true)) {
            RuntimeEnvironment.setQualifiers("zh-rCN-${if (night) "night" else "notnight"}-xhdpi")
            val context = ApplicationProvider.getApplicationContext<Context>()
            val suffix = if (night) "night" else "day"
            val profile = OrbitWidgetIdentity("sample", "读书伴侣", null, false, null, null, false)
            val avatar = avatarThumbnail(context, profile)
            for (layout in OrbitShortcutLayout.entries) {
                val sizes = when (layout) {
                    OrbitShortcutLayout.PORTRAIT -> listOf(110 to 110, 164 to 190)
                    OrbitShortcutLayout.SHORTCUTS -> listOf(250 to 40, 280 to 60, 356 to 88)
                    OrbitShortcutLayout.DASHBOARD -> listOf(250 to 110, 250 to 146, 300 to 146, 320 to 176, 356 to 190)
                }
                for ((width, height) in sizes) {
                    val card = inflate(context, width, height) { WidgetContent(context, layout, profile, avatar) }
                    val texts = children(card).filterIsInstance<TextView>()
                    val name = texts.first { it.text.toString() == profile.name }
                    val label = card.bounds(name)
                    assertTrue("$layout $height name $label", label.height() > 0 && label.bottom <= card.height)
                    assertTrue("$layout $width × $height name is clipped", name.layout.getEllipsisCount(0) == 0)
                    if (layout == OrbitShortcutLayout.DASHBOARD) {
                        val nav = children(card).first { it.contentDescription?.toString() == context.getString(R.string.orbit_tab_goals) }
                        val bounds = card.bounds(nav)
                        assertTrue("dashboard bottom navigation $bounds", bounds.centerY() > card.height * 0.60 && bounds.bottom <= card.height)
                    }
                    if (sizes.last() == (width to height)) card.preview(directory, "${layout.name.lowercase()}-$suffix")
                }
            }
            val access = WidgetAccess("sample", false, false)
            for (kind in OrbitListKind.entries) {
                for (height in listOf(180, 294)) {
                    val width = if (height == 180) 250 else 356
                    val empty = inflate(context, width, height) { OrbitListContent(context, kind, access, emptyList(), 0) }
                    val label = empty.bounds(empty.findViewById(R.id.orbit_widget_state_title))
                    val action = empty.bounds(empty.findViewById(R.id.orbit_widget_state_action))
                    assertTrue("empty title $height $label in ${empty.height}", label.centerY() in empty.height / 2..empty.height * 4 / 5)
                    assertTrue("empty action $action", action.height() > 0 && action.bottom < empty.height)
                    if (height == 294 && kind == OrbitListKind.GOALS) empty.preview(directory, "goals-empty-$suffix")
                }
                val items = when (kind) {
                    OrbitListKind.IDEAS -> listOf(
                        WidgetRow("1", "周末散步计划", "从家附近的河堤出发，沿着树荫走一段，再找个安静的地方停下来。", "🌿"),
                        WidgetRow("2", "做一张阅读地图", "把喜欢的段落和新的问题放在一起。", "📚"),
                        WidgetRow("3", "厨房里的小实验", "用冰箱里已有的食材试一道新菜。", "🥕"))
                    OrbitListKind.FEED -> listOf(
                        WidgetRow("1", "社区书店的新书到了", "周末的读书会上，大家会聊到这本刚刚上架的散文集。", "📖"),
                        WidgetRow("2", "河畔的步道重新开放", "沿岸的树荫和长椅都保留了下来。", "🌳"),
                        WidgetRow("3", "给照片做个备份", "上周拍的风景已经整理成一本相册。", "🌄"))
                    OrbitListKind.GOALS -> listOf(
                        WidgetRow("1", "完成本月读书计划", "已完成 2 / 5 步"),
                        WidgetRow("2", "把阳台整理成花园", "已完成 1 / 4 步"),
                        WidgetRow("3", "规划周末远足", "已完成 3 / 6 步"))
                }
                for ((width, height) in listOf(250 to 180, 356 to 294)) {
                    val card = inflate(context, width, height) { OrbitListContent(context, kind, access, items, 0) }
                    val labels = children(card).filterIsInstance<TextView>().associateBy { it.text.toString() }
                    for (row in items) {
                        val title = card.bounds(labels.getValue(row.title))
                        val body = card.bounds(labels.getValue(row.summary))
                        assertTrue("$kind $height row $title $body", title.height() > 0 && body.height() > 0 &&
                            body.top >= title.bottom && body.bottom <= card.height)
                    }
                    if (height == 294) card.preview(directory, "${kind.name.lowercase()}-$suffix")
                }
            }
        }
        val fontScale = RuntimeEnvironment.getFontScale()
        try {
            val context = ApplicationProvider.getApplicationContext<Context>()
            val profile = OrbitWidgetIdentity("sample", "gyp", null, false, null, null, false)
            val avatar = avatarThumbnail(context, profile)
            val cached = listOf(110 to 110, 136 to 148).associateWith { (width, height) ->
                GlanceRemoteViews().compose(context, DpSize(width.dp, height.dp)) {
                    WidgetContent(context, OrbitShortcutLayout.PORTRAIT, profile, avatar)
                }.remoteViews
            }
            RuntimeEnvironment.setFontScale(2f)
            for ((size, views) in cached) {
                val (width, height) = size
                val card = host(context, width, height, views)
                val name = children(card).filterIsInstance<TextView>().first { it.text.toString() == profile.name }
                assertTrue("200% font at $height", name.layout.getLineBottom(0) <= name.height)
            }
        } finally {
            RuntimeEnvironment.setFontScale(fontScale)
        }
    }
}
