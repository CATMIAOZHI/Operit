package com.ai.assistance.operit.ui.features.chat.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SummaryDetailsTest {
    private val markers = SummaryMarkers(
        review = setOf("对话回顾：", "Dialogue review:"),
        packages = setOf("【已激活包】", "【Activated Packages】"),
        packagesIntro = setOf("以下已激活包可以直接使用。", "The following activated packages can be used directly."),
        notes = setOf("【摘要之后】摘要是地图", "[After this summary] The summary is a map"),
        goOn = setOf("请你继续，如果任务完成，输出总结"),
    )

    private fun read(text: String) = summaryDetails(text.trimIndent(), markers)

    @Test
    fun orbitSummaryIsReadByMatterAndTheRestStaysApart() {
        val details = read(
            """
            ==========对话摘要==========

            【事项】
            - 结论：流程已测三轮。（12-19）
            - 关键标识：凭证 `de805cf9`（#158 12-19、#160 12-19）
            - 未决：等用户保存。

            - **结论**：代理四项操作已走完。
            - 决定：加一条规则
              再删一条
            - 备注：不再提
            - 未决：无。
            【用户与相处】
            - 纠正很直接
            - 范围说得很窄
              「不要做别的」

            ============================

            对话回顾：
            - user: 重新开个浏览器
            - Rainy: 好的


            【已激活包】
            以下已激活包可以直接使用。

            1. 包 browser（命中 3 次）
               【事项】

            【摘要之后】摘要是地图。

            请你继续，如果任务完成，输出总结
            """
        )
        assertEquals(listOf("事项", "用户与相处"), details.sections.map { it.title })
        val (first, second) = details.sections[0].blocks.map { it as SummaryMatter }
        assertEquals(listOf("结论", "关键标识", "未决"), first.fields.map { it.label })
        assertEquals("等用户保存。", first.waiting?.text)
        assertEquals(
            listOf("结论" to "代理四项操作已走完。", "决定" to "加一条规则\n再删一条", "" to "备注：不再提", "未决" to "无。"),
            second.fields.map { it.label to it.text },
        )
        assertNull(second.waiting)
        assertEquals(listOf("纠正很直接", "范围说得很窄\n「不要做别的」"), details.sections[1].blocks.map { (it as SummaryText).text })

        assertEquals(SummaryAttachment.Kind.entries.toList(), details.attached.map { it.kind })
        assertEquals("- user: 重新开个浏览器\n- Rainy: 好的", details.attached[0].text)
        assertTrue(details.attached[1].text.startsWith("以下已激活包"))
        assertEquals("【摘要之后】摘要是地图。\n\n请你继续，如果任务完成，输出总结", details.attached[2].text)
        assertTrue(details.text.startsWith("【事项】") && details.text.endsWith("「不要做别的」"))
    }

    @Test
    fun partsAreFoundWithoutTheClosingLineAndWithAReviewTitleOfTheUsersOwn() {
        val open = read("[Matters]\n- Conclusion: done\n- Open: none\n\n【Activated Packages】\nThe following activated packages can be used directly.\n\n[After this summary] The summary is a map.")
        assertNull((open.sections.single().blocks.single() as SummaryMatter).waiting)
        assertEquals(listOf(SummaryAttachment.Kind.PACKAGES, SummaryAttachment.Kind.NOTES), open.attached.map { it.kind })

        val titled = read("【关键信息】\n- 一\n============================\n\n执行回顾：\n- user: 你好")
        assertEquals("- user: 你好", titled.attached.single().text)
        // A message quoted in the review can hold such a line too.
        val barred = read("【关键信息】\n- 一\n============================\n\n对话回顾：\n- user: 你好\n==========\n- AI: 好")
        assertEquals("- user: 你好\n==========\n- AI: 好", barred.attached.single().text)
        assertEquals("- user: 你好", read("【关键信息】\n- 一\n\n执行回顾：\n- user: 你好").attached.single().text)
    }

    @Test
    fun theSummarysOwnTextIsNotTakenForAnAttachedPart() {
        val sameTitle = read("【已激活包】\n- browser\n【关键信息】\n- 一")
        assertEquals(listOf("已激活包", "关键信息"), sameTitle.sections.map { it.title })
        val quoted = read("【互动】\n原话：\n- user: 你好\n【关键信息】\n- 一\n\n关键点：\n- 模式: rule")
        assertEquals(listOf("互动", "关键信息"), quoted.sections.map { it.title })
        assertTrue(sameTitle.attached.isEmpty() && quoted.attached.isEmpty())
        val named = read("【摘要之后】\n- 继续\n原话：\n- user: 你好\n```\n对话回顾：\n- 一\n```\n============================\n\n【摘要之后】摘要是地图。")
        assertEquals(listOf("摘要之后"), named.sections.map { it.title })
        assertTrue(named.text.contains("- user: 你好") && named.text.endsWith("```"))
        assertEquals("【摘要之后】摘要是地图。", named.attached.single().text)
        val conflict = read("【关键信息】\n```\n一\n=======\n二\n```\n处理结果：\n- 文件: README.md")
        assertTrue(conflict.attached.isEmpty() && conflict.text.contains("=======") && conflict.text.endsWith("README.md"))
        // Two titles in a row: neither goes missing.
        assertEquals(listOf("状态", "已完成"), read("【状态】\n[已完成]").sections.map { it.title })
    }

    @Test
    fun boldIsTakenFromTheLabelOnly() {
        val fields = (read("- **结论：**好了\n- **决定**：**要改**\n- 未决：**等回复**\n- **约束：别急** 慢慢来").sections.single().blocks.single() as SummaryMatter).fields
        assertEquals(listOf("好了", "**要改**", "**等回复**", "**别急** 慢慢来"), fields.map { it.text })
    }

    @Test
    fun longTextIsCutIntoPieces() {
        val long = List(30) { "字".repeat(3000) }.joinToString("\n")
        assertTrue(rawChunks(long).all { it.length < 8000 })
        assertEquals(long, rawChunks(long).joinToString("\n"))
        val blocks = read("- 结论：${"字".repeat(9000)}\n- 决定：改").sections.single().blocks.map { it as SummaryText }
        assertTrue(blocks.all { it.text.length < 8000 })
        assertEquals("决定：改", blocks.last().text)
        assertEquals(3001, read("- 结论：完成\n" + List(3000) { "- A" }.joinToString("\n")).sections.single().blocks.size)
    }

    @Test
    fun mattersTakeTheNameAboveThem() {
        val blocks = read(
            """
            【事项】
            1. **保险箱**
               - 结论：测完了
               - 未决：无
            ### 代理

            - 结论：能用
            - 约束：重连几秒
            """
        ).sections.single().blocks
        assertEquals(listOf("保险箱", "代理"), blocks.map { (it as SummaryMatter).title })
        val numbered = read("【事项】\n1. 保险箱\n   - 结论：完成\n   - 未决：无\n2. 代理\n   - 结论：待测\n   - 未决：等结果").sections.single().blocks
        assertEquals(listOf("保险箱" to 2, "代理" to 2), numbered.map { (it as SummaryMatter).title to it.fields.size })
    }

    @Test
    fun otherTextIsKeptAsItIs() {
        val blocks = read(
            """
            随便写的一段
            第二行

            1. 第一
              - 里面
            - 结论：只有一行

            ```
            - 结论：代码

            【事项】
            ```
            """
        ).sections.single().blocks.map { it as SummaryText }
        assertEquals(
            listOf("" to "随便写的一段\n第二行", "1." to "第一", "•" to "里面", "•" to "结论：只有一行\n```\n- 结论：代码\n\n【事项】\n```"),
            blocks.map { it.marker to it.text },
        )
        assertEquals(1, blocks[2].indent)
        assertTrue(read("").sections.isEmpty())
    }

    @Test
    fun aLineEndsBeforeItsSource() {
        val text = "旧凭证要换（见说明）。（#158 12-19、#160 12-19）"
        assertEquals("旧凭证要换（见说明）。", text.substring(0, summarySourceStart(text)))
        assertEquals(5, summarySourceStart("批一次（做"))
    }
}
