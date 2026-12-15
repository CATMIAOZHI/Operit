package com.ai.assistance.operit.features.orbit

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitNotificationWatchTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private fun ok(source: String) = runCatching { OrbitWatchSources.validate(source) }.isSuccess

    @Test fun watchSourcesTakeAppsAndWords() {
        assertTrue(ok("notifications"))
        assertTrue(ok("notifications:com.tencent.mm,com.eg.android.AlipayGphone"))
        assertTrue(ok("notifications?match=快递|取件码"))
        assertTrue(ok("notifications:com.tencent.mm?match=张三 发票&skip=广告"))
        assertTrue(ok("notifications?skip=广告|推广"))
        assertFalse(ok("notifications:../x"))
        assertFalse(ok("notifications?match="))
        assertFalse(ok("notifications?words=快递"))
        assertFalse(ok("notifications?match=a&match=b"))
        assertFalse(ok("notifications?match=" + (1..11).joinToString(" ") { "w$it" }))
        // A watch takes any number of packages, as it did before.
        assertTrue(ok("notifications:" + (1..12).joinToString(",") { "com.app$it" }))
        assertFalse(OrbitNotificationWatch.isNotifications("notificationsx"))
        assertEquals(OrbitNotificationWatch.Spec(listOf("com.tencent.mm"), "张三 发票", "广告"),
            OrbitNotificationWatch.parse("notifications:com.tencent.mm?match=张三 发票&skip=广告"))
    }

    @Test fun theCursorOnlyComesFromAWatchFingerprint() {
        assertNull(OrbitNotificationWatch.cursor(""))
        assertNull(OrbitNotificationWatch.cursor("3f2a9c")) // a digest from the tray reading that came before
        assertEquals(42L, OrbitNotificationWatch.cursor(OrbitNotificationWatch.fingerprint(42)))
    }

    @Test fun theHistoryIsFilteredByAppsAndWords() {
        val now = System.currentTimeMillis()
        val before = OrbitNotificationHistory.latestId(context)
        OrbitNotificationHistory.insertForTest(context, now - 5000, "com.tencent.mm", "微信", "张三", "你的快递到了")
        OrbitNotificationHistory.insertForTest(context, now - 4000, "com.tencent.mm", "微信", "李四", "晚上吃饭吗")
        OrbitNotificationHistory.insertForTest(context, now - 3000, "com.taobao", "淘宝", "物流", "取件码 1234")
        OrbitNotificationHistory.insertForTest(context, now - 2000, "com.taobao", "淘宝", "推广", "快递优惠广告")
        val latest = OrbitNotificationHistory.latestId(context)
        fun titles(filter: OrbitNotificationHistory.Filter) =
            OrbitNotificationHistory.newestAfter(context, before, latest, filter, 10).map { it.title }

        assertEquals(listOf("推广", "物流", "李四", "张三"), titles(OrbitNotificationHistory.Filter()))
        assertEquals(listOf("推广", "物流", "张三"), titles(OrbitNotificationHistory.Filter(query = "快递|取件码")))
        assertEquals(listOf("物流", "张三"), titles(OrbitNotificationHistory.Filter(query = "快递|取件码", exclude = "广告")))
        assertEquals(listOf("张三"), titles(OrbitNotificationHistory.Filter(query = "张三 快递")))
        assertEquals(listOf("李四", "张三"), titles(OrbitNotificationHistory.Filter(apps = listOf("com.tencent.mm"))))
        // An app name matches words in the name; several apps are any of them.
        assertEquals(listOf("推广", "物流", "李四", "张三"), titles(OrbitNotificationHistory.Filter(apps = listOf("淘宝", "微信"))))
        // Rows already passed are not read again.
        assertEquals(listOf("推广"), OrbitNotificationHistory.newestAfter(context, latest - 1, latest,
            OrbitNotificationHistory.Filter(), 10).map { it.title })
        val counts = OrbitNotificationHistory.countAfter(context, before, latest, OrbitNotificationHistory.Filter(query = "快递|取件码"))
        assertEquals(mapOf("com.taobao" to 2, "com.tencent.mm" to 1), counts.associate { it.pkg to it.count })

        val page = OrbitNotificationHistory.search(context, now - 10_000, OrbitNotificationHistory.Filter(apps = listOf("微信")),
            10, null, until = now - 4500)
        assertEquals(listOf("张三"), page.items.map { it.title })

        // A watch's apps are packages, matched exactly even without a dot.
        OrbitNotificationHistory.insertForTest(context, now - 1000, "android", "Android 系统", "系统", "存储空间不足")
        val all = OrbitNotificationHistory.latestId(context)
        val watch = OrbitNotificationWatch.parse("notifications:android").filter
        assertEquals(listOf("系统"), OrbitNotificationHistory.newestAfter(context, before, all, watch, 10).map { it.title })
        // A first check looks only from its start time.
        assertEquals(listOf("系统", "推广"), OrbitNotificationHistory.newestAfter(context, 0, all, OrbitNotificationHistory.Filter(), 10,
            since = now - 2500).map { it.title })
    }

    private fun item(id: Long, pkg: String, app: String, title: String, body: String) =
        OrbitNotificationHistory.Item(id, 1_700_000_000_000L + id * 60_000, pkg, app, title, body, body.length)

    @Test fun nothingNewWakesOnlyWhenEveryCheckIsReported() {
        val spec = OrbitNotificationWatch.Spec(emptyList(), "", "")
        val quiet = OrbitNotificationWatch.describe(spec, always = false, latest = 9, counts = emptyList(), newest = emptyList())
        assertFalse(quiet.wake)
        assertEquals(OrbitNotificationWatch.fingerprint(9), quiet.fingerprint)
        assertTrue(OrbitNotificationWatch.describe(spec, always = true, latest = 9, counts = emptyList(), newest = emptyList()).wake)
        val first = OrbitNotificationWatch.describe(spec, false, 9, emptyList(), emptyList(), startedAt = 1_700_000_000_000L)
        assertTrue(first.observation, first.observation.startsWith("No new notifications since 2023-"))
    }

    @Test fun whatDoesNotFitIsCountedPerAppAndTheCheckStillReachesTheEnd() {
        val spec = OrbitNotificationWatch.Spec(emptyList(), "", "")
        val long = "字".repeat(500)
        val newest = (30 downTo 1).map { item(it.toLong(), "com.tencent.mm", "微信", "群$it", long) }
        val result = OrbitNotificationWatch.describe(spec, false, 30,
            listOf(OrbitNotificationHistory.AppCount("com.tencent.mm", "微信", 30, 0)), newest)
        assertTrue(result.wake)
        assertEquals(OrbitNotificationWatch.fingerprint(30), result.fingerprint)
        val text = result.observation
        assertTrue(text, text.contains("New notifications since the last check: 30; the newest"))
        assertTrue(text, text.contains("Earlier ones not listed: 微信 "))
        assertTrue(text.contains("群30") && !text.contains("群1:"))
        // Oldest first among those listed.
        assertTrue(text.indexOf("群29") < text.indexOf("群30"))
        assertTrue(text.length < 6000)
    }

    @Test fun manyAppsLeftOutStayInsideWhatTheChatShows() {
        val spec = OrbitNotificationWatch.Spec(emptyList(), "", "")
        val newest = (40 downTo 1).map { item(it.toLong(), "com.app$it", "很长很长的应用名字".repeat(8) + it, "标题$it", "字".repeat(500)) }
        val counts = (1..40).map { OrbitNotificationHistory.AppCount("com.app$it", "很长很长的应用名字".repeat(8) + it, 5, 0) }
        val text = OrbitNotificationWatch.describe(spec, false, 40, counts, newest).observation
        assertTrue(text.length.toString(), text.length < 6000)
        assertTrue(text, text.contains("other apps") && text.endsWith("notifications.search."))
    }
}
