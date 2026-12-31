package com.ai.assistance.operit.ui.common.markdown

import org.junit.Assert.assertEquals
import org.junit.Test

/** The address a tapped or copied link of a chat message gives; the native splitter cuts the link out of the message. */
class LinkAddressTest {
    @Test fun aLinkGivesItsAddress() {
        assertEquals("https://a.test/x", extractLinkUrl("[文档](https://a.test/x)"))
        assertEquals("文档", extractLinkText("[文档](https://a.test/x)"))
        assertEquals("", extractLinkUrl("[空]()"))
    }

    @Test fun parenthesesInTheWordsAreNotTheAddress() {
        assertEquals("https://a.test", extractLinkUrl("[Orbit (测试版)](https://a.test)"))
    }

    @Test fun parenthesesInTheAddressStay() {
        assertEquals("https://a.test/Foo_(bar)", extractLinkUrl("[Foo](https://a.test/Foo_(bar))"))
        assertEquals("https://a.test/(a_(b))/c", extractLinkUrl("[x](https://a.test/(a_(b))/c)"))
        assertEquals("https://a.test/第(一)章.pdf", extractLinkUrl("[文档](https://a.test/第(一)章.pdf)"))
    }

    @Test fun aLinkWithoutItsOwnParenthesisLeavesTheRestOfTheLine() {
        assertEquals("[Foo](https://a.test/Foo_(bar))" to " 后面 (说明)", splitOpenLink("[Foo](https://a.test/Foo_(bar) 后面 (说明)"))
        assertEquals("[Foo](https://a.test/Foo_(bar))" to "", splitOpenLink("[Foo](https://a.test/Foo_(bar)"))
        assertEquals("[x](https://a.test/x(y(z)))" to " 后面", splitOpenLink("[x](https://a.test/x(y(z) 后面"))
        assertEquals("[Foo](https://a.test/Foo_(bar))" to "，后面", splitOpenLink("[Foo](https://a.test/Foo_(bar)，后面"))
        assertEquals("[Foo](https://a.test/Foo_(bar))" to ", then (more)", splitOpenLink("[Foo](https://a.test/Foo_(bar), then (more)"))
        // The path goes on after the parentheses.
        assertEquals("[x](https://a.test/(v2)/guide)" to " 后面", splitOpenLink("[x](https://a.test/(v2)/guide 后面"))
        // A ")" of the text does not end the link.
        assertEquals("[Foo](https://a.test/Foo_(bar))" to " 后面 :)", splitOpenLink("[Foo](https://a.test/Foo_(bar) 后面 :)"))
        assertEquals("[Foo](https://a.test/Foo_(bar))" to "\n", splitOpenLink("[Foo](https://a.test/Foo_(bar)\n"))
        // Whole, or not written that far yet: nothing to take apart.
        assertEquals(null, splitOpenLink("[Foo](https://a.test/Foo_(bar))"))
        assertEquals(null, splitOpenLink("[Foo (x)](https://a.test/(v2)/guide \"说明，再说 (一) 次\")"))
        assertEquals(null, splitOpenLink("[文档](https://a.test/第(一)章，上（修订版）.pdf)"))
        assertEquals(null, splitOpenLink("[文档](/sdcard/报告(1) 终稿.pdf)"))
        assertEquals(null, splitOpenLink("[x](https://a.test/(b)  )"))
        assertEquals(null, splitOpenLink("[Foo](https://a.test/Foo_(ba"))
    }

    @Test fun aTitleIsNotPartOfTheAddress() {
        assertEquals("https://a.test/x", extractLinkUrl("[x](https://a.test/x \"标题\")"))
        assertEquals("https://a.test/x", extractLinkUrl("[x](https://a.test/x '说明 (一) \"二\"')"))
        assertEquals("https://a.test/(v2)/guide", extractLinkUrl("[x](https://a.test/(v2)/guide \"说明\")"))
    }

    @Test fun aPictureThatIsALinkGoesWhereTheLinkGoes() {
        val link = "[![图](https://img.test/a)](https://site.test)"
        assertEquals("https://site.test", extractLinkUrl(link))
        assertEquals("图", extractLinkText(link))
        assertEquals("图 说明", extractLinkText("[![图](https://img.test/a) 说明](https://site.test)"))
        assertEquals("图和图", extractLinkText("[![图](https://img.test/a(1).png)和![图](https://img.test/b)](https://site.test)"))
        // A picture without words still leaves something to tap.
        assertEquals("https://site.test", extractLinkText("[![](https://img.test/a)](https://site.test)"))
        // The picture itself, for plain text.
        assertEquals("图", extractLinkText("![图](https://img.test/a)"))
    }

    @Test fun anUnfinishedLinkHasNoAddressYet() {
        assertEquals("", extractLinkUrl("[Foo (x)](https://a.te"))
        assertEquals("", extractLinkUrl("[![图](https://img.test/a)](https://si"))
    }
}
