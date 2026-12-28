package com.ai.assistance.operit.features.orbit

import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode
import org.jsoup.safety.Cleaner
import org.jsoup.safety.Safelist
import java.net.IDN

/**
 * Makes a mail's HTML safe to show. Only known tags and attributes stay: no scripts, forms, frames,
 * outside styles or background pictures. Pictures never load by themselves: each gets a name of the
 * page's own (cid:p0, cid:r0 …) that the page looks up here, so the web view itself never needs the
 * network. Remote ones stay out until the user asks for them, as loading one tells the sender the
 * mail was opened.
 */
internal object OrbitMailHtml {
    class Page(
        val html: String,
        /** The page's names for pictures inside the mail, to their Content-ID. */
        val inside: Map<String, String>,
        /** The page's names for pictures on the web, to their address; empty until they are allowed. */
        val remote: Map<String, String>,
        /** Pictures on the web that were left out. */
        val blocked: Int,
        /** Links whose text names another site than the one they open, to the site they name. */
        val masked: Map<String, String>,
    )

    private const val MAX_REMOTE = 200

    private val safelist: Safelist = Safelist.none()
        .addTags("a", "abbr", "address", "article", "b", "big", "blockquote", "br", "caption", "center", "cite", "code", "col",
            "colgroup", "dd", "del", "div", "dl", "dt", "em", "figcaption", "figure", "font", "footer", "h1", "h2", "h3", "h4",
            "h5", "h6", "header", "hr", "i", "img", "ins", "li", "main", "mark", "ol", "p", "pre", "q", "s", "section", "small",
            "span", "strike", "strong", "sub", "sup", "table", "tbody", "td", "tfoot", "th", "thead", "tr", "tt", "u", "ul", "wbr")
        .addAttributes(":all", "style", "class", "id", "dir", "align", "valign", "bgcolor", "width", "height", "title", "lang")
        .addAttributes("a", "href")
        // Says that it is the mail being answered.
        .addAttributes("blockquote", "type")
        .addAttributes("img", "src", "alt", "border")
        .addAttributes("table", "border", "cellpadding", "cellspacing")
        .addAttributes("td", "colspan", "rowspan", "nowrap")
        .addAttributes("th", "colspan", "rowspan", "nowrap")
        .addAttributes("col", "span").addAttributes("colgroup", "span")
        .addAttributes("font", "face", "size", "color")
        .addAttributes("ol", "start", "type").addAttributes("ul", "type").addAttributes("li", "value")
        .addProtocols("a", "href", "http", "https", "mailto", "tel")

    /** Where mail apps put the mail being answered. */
    private const val QUOTES = "blockquote[type=cite], .gmail_quote, .gmail_quote_container, #divRplyFwdMsg, .moz-cite-prefix, " +
        ".yahoo_quoted, #isReplyContent, .protonmail_quote"

    private val DATA_PICTURE = Regex("^data:image/(png|jpe?g|gif|webp|bmp);base64,[A-Za-z0-9+/=\\s]+$", RegexOption.IGNORE_CASE)

    /** [quoteLabel] is the text on the fold over the quoted original. */
    fun page(raw: String, allowRemote: Boolean, quoteLabel: String): Page {
        val source = Jsoup.parse(raw)
        // Styles from the head matter for how it looks on a phone; each is checked like the inline ones.
        val styles = source.select("style").joinToString("\n") { safeCss(it.data()) }
        val doc = Cleaner(safelist).clean(source)
        val body = doc.body()

        body.select("[style]").forEach { element ->
            val css = safeCss(element.attr("style"))
            if (css.isBlank()) element.removeAttr("style") else element.attr("style", css)
        }
        val inside = LinkedHashMap<String, String>()
        val remote = LinkedHashMap<String, String>()
        var blocked = 0
        body.select("img").forEach { img ->
            val src = img.attr("src").trim()
            when {
                src.startsWith("cid:", true) -> {
                    val cid = decode(src.substring(4)).trim().removePrefix("<").removeSuffix(">")
                    if (cid.isEmpty()) img.remove()
                    else img.attr("src", "cid:" + (inside.entries.firstOrNull { it.value == cid }?.key ?: "p${inside.size}".also { inside[it] = cid }))
                }
                DATA_PICTURE.matches(src) -> Unit
                src.startsWith("http://", true) || src.startsWith("https://", true) || src.startsWith("//") -> when {
                    // One dot is there only to tell the sender the mail was opened.
                    tracks(img) -> img.remove()
                    allowRemote && remote.size < MAX_REMOTE ->
                        img.attr("src", "cid:" + "r${remote.size}".also { remote[it] = "https://" + src.substringAfter("//") })
                    else -> { blocked++; leaveOut(img) }
                }
                else -> leaveOut(img)
            }
        }
        val masked = LinkedHashMap<String, String>()
        body.select("a[href]").forEach { link ->
            val href = link.attr("href").trim()
            val named = siteIn(link.text())
            val real = hostOf(href)
            if (named != null && real != null && !sameSite(named, real)) masked[href] = named
        }
        foldQuote(body, quoteLabel)
        doc.outputSettings(Document.OutputSettings().prettyPrint(false))
        val html = "<!DOCTYPE html><html><head><meta charset=\"utf-8\">" +
            // No scale of its own: a mail made wider than the phone is then shown whole.
            "<meta name=\"viewport\" content=\"width=device-width\">" +
            "<style>$BASE_CSS</style><style>$styles</style></head><body><div style=\"${pageStyle(source.body())}\">${body.html()}</div></body></html>"
        return Page(html, inside, remote, blocked, masked)
    }

    private const val BASE_CSS = "html,body{margin:0;padding:0}body{font-family:sans-serif;font-size:16px;line-height:1.5;" +
        "overflow-wrap:break-word;word-wrap:break-word}img{max-width:100%!important;height:auto!important}" +
        "table{max-width:100%}pre{white-space:pre-wrap}blockquote{margin:0 0 0 8px;padding-left:10px;border-left:2px solid #c8c8c8}" +
        "summary{display:inline-block;list-style:none;padding:4px 14px;margin:8px 0;border-radius:14px;background:#ececec;color:#555}" +
        "summary::-webkit-details-marker{display:none}"

    /** The colors a mail sets for its whole page: text written for a dark page is not readable without it. */
    private fun pageStyle(body: Element): String {
        val color = body.attr("bgcolor").trim().takeIf { it.matches(Regex("#?[A-Za-z0-9]{3,20}")) }
        return listOfNotNull(color?.let { "background-color:$it" }, safeCss(body.attr("style")).ifEmpty { null })
            .joinToString(";").replace("\"", "'")
    }

    /** A picture left out: its words stay when it has some. */
    private fun leaveOut(img: Element) {
        val alt = img.attr("alt").trim()
        if (alt.isEmpty()) img.remove() else img.replaceWith(TextNode(alt))
    }

    private fun tracks(img: Element): Boolean {
        fun tiny(name: String) = img.attr(name).trim().removeSuffix("px").toFloatOrNull()?.let { it <= 2f } == true ||
            Regex("(?:^|;)\\s*$name\\s*:\\s*[0-2](?:\\.\\d+)?(?:px)?\\s*(?:!important\\s*)?(?:;|$)", RegexOption.IGNORE_CASE).containsMatchIn(img.attr("style"))
        val hidden = Regex("display\\s*:\\s*none|visibility\\s*:\\s*hidden", RegexOption.IGNORE_CASE).containsMatchIn(img.attr("style"))
        return hidden || (tiny("width") && tiny("height"))
    }

    /**
     * CSS without anything that reaches outside the mail or over it. Escapes go first: "\75rl(" is
     * "url(" to a browser.
     */
    internal fun safeCss(css: String): String {
        var text = css.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), " ")
        text = text.replace(Regex("\\\\([0-9a-fA-F]{1,6})\\s?")) { m ->
            m.groupValues[1].toInt(16).takeIf { it in 0x20..0xFFFF }?.toChar()?.toString().orEmpty()
        }.replace("\\", "")
        // A page made of several rounds of removing cannot be put together again by the removing itself.
        repeat(4) {
            val next = text
                .replace(Regex("@(import|charset|namespace|font-face)[^;{}]*(;|\\{[^}]*\\}|$)", RegexOption.IGNORE_CASE), "")
                .replace(Regex("(url|image-set|-webkit-image-set|image|element|cross-fade|expression|attr)\\s*\\([^)]*\\)?", RegexOption.IGNORE_CASE), "none")
                .replace(Regex("(behavior|-moz-binding)\\s*:[^;}]*", RegexOption.IGNORE_CASE), "")
                .replace(Regex("position\\s*:\\s*(fixed|sticky|absolute)", RegexOption.IGNORE_CASE), "position:static")
            if (next == text) return next.replace("<", "").trim()
            text = next
        }
        // Still changing: whatever this is, it is not a mail's style.
        return ""
    }

    /** Folds the quoted original under a reply, unless the mail has nothing else to say. */
    private fun foldQuote(body: Element, label: String) {
        val quote = body.select(QUOTES).firstOrNull() ?: return
        val own = body.clone().also { copy -> copy.select(QUOTES).firstOrNull()?.let { q -> followers(q).forEach { it.remove() }; q.remove() } }
        if (own.text().isBlank() && own.select("img").isEmpty()) return
        val details = Element("details")
        details.appendElement("summary").text(label)
        quote.before(details)
        val rest = listOf<org.jsoup.nodes.Node>(quote) + followers(quote)
        rest.forEach { details.appendChild(it) }
    }

    /** What stands after the start of the quote, beside it: Outlook marks only the quote's first lines. */
    private fun followers(quote: Element): List<org.jsoup.nodes.Node> =
        if (quote.id() == "divRplyFwdMsg" || quote.hasClass("moz-cite-prefix"))
            generateSequence(quote.nextSibling()) { it.nextSibling() }.toList()
        else emptyList()

    private fun decode(value: String): String = runCatching { java.net.URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)

    /** The site a link's text names ("paypal.com", "https://bank.cn/x"), or null when it is just words. */
    private fun siteIn(text: String): String? =
        Regex("^(?:https?://)?((?:[\\p{L}\\p{N}-]+\\.)+\\p{L}{2,})(?::\\d+)?(?:[/?#]\\S*)?$", RegexOption.IGNORE_CASE)
            .matchEntire(text.trim())?.groupValues?.get(1)?.let(::ascii)

    /** The site [url] opens, in the letters it is registered with, so a look-alike name shows. */
    fun hostOf(url: String): String? {
        val rest = Regex("^https?://", RegexOption.IGNORE_CASE).find(url)?.let { url.substring(it.range.last + 1) } ?: return null
        // Anything before an "@" is a user name, however much it looks like a site.
        val authority = rest.takeWhile { it !in "/?#\\" }.substringAfterLast('@')
        return ascii(authority.replace(Regex(":\\d*$"), "")).ifEmpty { null }
    }

    private fun ascii(host: String): String = runCatching { IDN.toASCII(host.trim().trimEnd('.')) }.getOrDefault(host).lowercase()

    private fun sameSite(a: String, b: String): Boolean {
        val x = a.removePrefix("www.")
        val y = b.removePrefix("www.")
        return x == y || x.endsWith(".$y") || y.endsWith(".$x")
    }
}
