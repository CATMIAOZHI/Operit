package com.ai.assistance.operit.features.orbit

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.core.graphics.drawable.toBitmap
import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.jsoup.Jsoup

/**
 * The icons of the websites and services the vault's entries belong to, asked from each service's own website
 * (no icon service in between, so nobody else learns which services the user has) and kept on the
 * phone. Requests follow Orbit's proxy; without an icon the caller shows the name's first letter.
 */
object OrbitSiteIcons {
    private const val FOLDER = "orbit-site-icons"
    private const val MAX_HTML = 256L * 1024
    private const val MAX_ICON = 512L * 1024
    private const val MAX_SIDE = 4096
    private const val MAX_HOPS = 5
    /** Icons are shown at up to 64dp; larger ones are read at half size until they are near this. */
    private const val KEEP_SIDE = 144
    private const val FRESH_MS = 90L * 24 * 3600 * 1000
    private const val NONE_MS = 24L * 3600 * 1000
    private const val RETRY_MS = 10L * 60 * 1000
    /** One site's requests together, redirects included. */
    private const val SITE_MS = 15_000L
    private const val CALL_MS = 8_000L
    private const val USER_AGENT =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"

    /** API domains whose website is another domain. */
    private val websites = mapOf(
        "googleapis.com" to "google.com",
        "aliyuncs.com" to "aliyun.com",
        "volces.com" to "volcengine.com",
        "volcengineapi.com" to "volcengine.com",
        "tencentcloudapi.com" to "cloud.tencent.com",
        "myqcloud.com" to "cloud.tencent.com",
        "baidubce.com" to "cloud.baidu.com",
        "amazonaws.com" to "aws.amazon.com",
        "githubusercontent.com" to "github.com",
        "notion.so" to "notion.com",
    )

    /**
     * Services by the name on the entry, for those that carry no host: keys used only in the
     * terminal or a tool package, and two-step codes, which are named by their issuer.
     */
    private val names = listOf(
        "openrouter" to "openrouter.ai",
        "openai" to "openai.com",
        "chatgpt" to "openai.com",
        "anthropic" to "anthropic.com",
        "claude" to "anthropic.com",
        "deepseek" to "deepseek.com",
        "深度求索" to "deepseek.com",
        "gemini" to "google.com",
        "google" to "google.com",
        "谷歌" to "google.com",
        "github" to "github.com",
        "gitlab" to "gitlab.com",
        "gitee" to "gitee.com",
        "siliconflow" to "siliconflow.cn",
        "硅基流动" to "siliconflow.cn",
        "moonshot" to "moonshot.cn",
        "kimi" to "moonshot.cn",
        "月之暗面" to "moonshot.cn",
        "bigmodel" to "bigmodel.cn",
        "zhipu" to "bigmodel.cn",
        "智谱" to "bigmodel.cn",
        "aliyun" to "aliyun.com",
        "dashscope" to "aliyun.com",
        "阿里云" to "aliyun.com",
        "百炼" to "aliyun.com",
        "volcengine" to "volcengine.com",
        "火山" to "volcengine.com",
        "豆包" to "volcengine.com",
        "minimax" to "minimaxi.com",
        "tavily" to "tavily.com",
        "groq" to "groq.com",
        "mistral" to "mistral.ai",
        "hugging face" to "huggingface.co",
        "huggingface" to "huggingface.co",
        "ollama" to "ollama.com",
        "binance" to "binance.com",
        "币安" to "binance.com",
        "okx" to "okx.com",
        "telegram" to "telegram.org",
        "discord" to "discord.com",
        "slack" to "slack.com",
        "notion" to "notion.com",
        "cloudflare" to "cloudflare.com",
        "vercel" to "vercel.com",
        "netlify" to "netlify.com",
        "stripe" to "stripe.com",
        "elevenlabs" to "elevenlabs.io",
        "microsoft" to "microsoft.com",
        "微软" to "microsoft.com",
        "outlook" to "microsoft.com",
        "apple" to "apple.com",
        "amazon web services" to "aws.amazon.com",
        "aws" to "aws.amazon.com",
        "amazon" to "amazon.com",
        "facebook" to "facebook.com",
        "instagram" to "instagram.com",
        "twitter" to "x.com",
        "linkedin" to "linkedin.com",
        "reddit" to "reddit.com",
        "twitch" to "twitch.tv",
        "steam" to "steampowered.com",
        "epic games" to "epicgames.com",
        "nintendo" to "nintendo.com",
        "ubisoft" to "ubisoft.com",
        "paypal" to "paypal.com",
        "coinbase" to "coinbase.com",
        "kraken" to "kraken.com",
        "bybit" to "bybit.com",
        "bitget" to "bitget.com",
        "dropbox" to "dropbox.com",
        "bitwarden" to "bitwarden.com",
        "1password" to "1password.com",
        "proton" to "proton.me",
        "figma" to "figma.com",
        "atlassian" to "atlassian.com",
        "bitbucket" to "bitbucket.org",
        "npm" to "npmjs.com",
        "npmjs" to "npmjs.com",
        "pypi" to "pypi.org",
        "docker" to "docker.com",
        "digitalocean" to "digitalocean.com",
        "namecheap" to "namecheap.com",
        "godaddy" to "godaddy.com",
        "腾讯云" to "cloud.tencent.com",
        "华为云" to "huaweicloud.com",
        "小米" to "mi.com",
    )

    /** A name written as a website's address: with https://, or ending like one. "OpenAI.production" is not. */
    private val ADDRESS = Regex(
        "https?://\\S+|([\\p{L}\\p{N}-]+\\.)+([a-z]{2}|com|net|org|dev|app|xyz|info|cloud|tech|site|top|online|pro)(/\\S*)?",
        RegexOption.IGNORE_CASE,
    )

    /** Names that only mean something on the user's own network. */
    private val localEnds = setOf("local", "localhost", "lan", "home", "internal", "intranet", "corp", "arpa", "test", "invalid")

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Semaphore(3)
    private val running = ConcurrentHashMap<String, Deferred<Found>>()
    /** How many rows on screen wait for each site; one nobody waits for any more is not asked. */
    private val waiting = ConcurrentHashMap<String, Int>()
    /** When a site could not be reached; asked again after [RETRY_MS]. */
    private val unreachable = ConcurrentHashMap<String, Long>()
    /** The website of each name and hosts asked for; empty for none. */
    private val domains = ConcurrentHashMap<Pair<String, List<String>>, String>()
    private val memory = object : LruCache<String, Bitmap>(4 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }

    private val client: OkHttpClient by lazy {
        val orbit = OrbitNet.client(OrbitNet.Feature.OTHER)
        orbit.newBuilder()
            .connectTimeout(4, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            // [get] follows them itself, so each address is checked before anything connects to it.
            .followRedirects(false)
            // A public name that leads to the user's own network is not connected to either. Other
            // names here can only be the phone's own proxy.
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> {
                    val found = orbit.dns.lookup(hostname)
                    if (!isPublic(hostname)) return found
                    return found.filterNot(::isLocal).ifEmpty { throw UnknownHostException(hostname) }
                }
            })
            .build()
    }

    /** What a lookup came to: [asked] is false when it was dropped because nobody waited for it. */
    private class Found(val icon: Bitmap?, val asked: Boolean = true)

    /** The site answered that it cannot now (busy, broken); it may later. */
    private class BusyException(code: Int) : IOException("HTTP $code")

    /**
     * The website of a key named [name] that may be sent to [hosts]: from the hosts, else the name
     * when it is an address, else a known service in the name. Null when nothing public is known.
     */
    internal fun websiteOf(name: String, hosts: List<String>): String? {
        val address = name.trim().takeIf(ADDRESS::matches)
        (hosts + listOfNotNull(address)).forEach { host -> publicDomain(host)?.let { return it } }
        val lower = name.lowercase()
        return names.firstOrNull { (word, _) -> containsWord(lower, word) }?.second
    }

    private fun publicDomain(host: String): String? {
        val text = host.trim().removePrefix("*.")
        val url = (if (text.contains("://")) text else "https://$text").toHttpUrlOrNull() ?: return null
        if (!isPublic(url.host)) return null
        return websites.entries.firstOrNull { (api, _) -> url.host == api || url.host.endsWith(".$api") }?.value
            ?: url.topPrivateDomain()
    }

    /** A name on the internet: no bare IP address, and nothing that only the user's own network knows. */
    private fun isPublic(host: String): Boolean =
        ':' !in host && '.' in host && host.substringAfterLast('.').let { end ->
            end !in localEnds && end.any(Char::isLetter)
        }

    private fun isLocal(address: InetAddress): Boolean =
        address.isLoopbackAddress || address.isAnyLocalAddress || address.isLinkLocalAddress || address.isSiteLocalAddress ||
            // fc00::/7, IPv6's private range.
            address.address.let { it.size == 16 && (it[0].toInt() and 0xfe) == 0xfc }

    /** [word] in [text] and not inside a longer Latin word ("groq" is not in "groqui"). */
    private fun containsWord(text: String, word: String): Boolean {
        if (word[0] !in 'a'..'z') return text.contains(word)
        var at = text.indexOf(word)
        while (at >= 0) {
            if (text.getOrNull(at - 1) !in 'a'..'z' && text.getOrNull(at + word.length) !in 'a'..'z') return true
            at = text.indexOf(word, at + 1)
        }
        return false
    }

    /** The icon of an installed app, if it is already in memory. */
    fun cachedApp(packageName: String): Bitmap? = memory.get("app:$packageName")

    /** The icon of an app on this phone as it is now; null when it is not installed (any more). */
    suspend fun loadApp(context: Context, packageName: String): Bitmap? = withContext(Dispatchers.IO) {
        val icon = runCatching { context.packageManager.getApplicationIcon(packageName).toBitmap(KEEP_SIDE, KEEP_SIDE) }.getOrNull()
        if (icon == null) memory.remove("app:$packageName") else memory.put("app:$packageName", icon)
        icon
    }

    /** The icon if it is already in memory, for the first frame. */
    fun cached(name: String, hosts: List<String>): Bitmap? =
        domains[name to hosts]?.takeIf { it.isNotEmpty() }?.let { memory.get(it) }

    /** The icon, from the phone or the service's website; null when there is none to show. */
    suspend fun load(context: Context, name: String, hosts: List<String>): Bitmap? {
        val app = context.applicationContext
        val domain = withContext(Dispatchers.IO) {
            domains.getOrPut(name to hosts) { runCatching { websiteOf(name, hosts) }.getOrNull().orEmpty() }
        }
        if (domain.isEmpty()) return null
        memory.get(domain)?.let { return it }
        // Several keys of one service ask once; leaving the page does not throw a started one away.
        waiting.merge(domain, 1, Int::plus)
        try {
            while (true) {
                val job = running.computeIfAbsent(domain) {
                    scope.async {
                        (runCatching { find(app, domain) }.getOrNull() ?: Found(null))
                            .also { found -> found.icon?.let { memory.put(domain, it) } }
                    }
                }
                job.invokeOnCompletion { running.remove(domain, job) }
                val found = job.await()
                running.remove(domain, job)
                // Dropped just before this row came: ask again.
                if (found.asked) return found.icon
            }
        } finally {
            waiting.computeIfPresent(domain) { _, count -> if (count > 1) count - 1 else null }
        }
    }

    private suspend fun find(app: Context, domain: String): Found {
        val folder = File(app.cacheDir, FOLDER)
        val file = File(folder, fileName(domain))
        val none = File(folder, file.name + ".none")
        val now = System.currentTimeMillis()
        val kept = if (file.isFile) decode(file.readBytes()) else null
        if (kept != null && now - file.lastModified() in 0 until FRESH_MS) return Found(kept)
        if (now - none.lastModified() in 0 until NONE_MS) return Found(kept)
        if (now - (unreachable[domain] ?: 0L) in 0 until RETRY_MS) return Found(kept)
        return gate.withPermit {
            if (!waiting.containsKey(domain)) return@withPermit Found(null, asked = false)
            try {
                val found = fetch(domain)
                folder.mkdirs()
                if (found == null) {
                    none.delete()
                    none.createNewFile()
                    return@withPermit Found(kept)
                }
                val part = File(folder, file.name + ".part")
                part.writeBytes(found.first)
                part.renameTo(file)
                none.delete()
                Found(found.second)
            } catch (e: IOException) {
                // The site may well have an icon. A proxy that is not ready yet costs nothing to ask again.
                if (e !is OrbitNet.BlockedException) unreachable[domain] = System.currentTimeMillis()
                Found(kept)
            }
        }
    }

    /** The bytes and picture of [domain]'s icon; null when it has none. Throws when it cannot be reached. */
    private fun fetch(domain: String): Pair<ByteArray, Bitmap>? {
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SITE_MS)
        val home = "https://$domain/".toHttpUrlOrNull() ?: return null
        var failure: IOException? = null
        val (page, base) = try {
            get(home, MAX_HTML, cut = true, until)
        } catch (e: BusyException) {
            failure = e
            null to home
        }
        val candidates = page?.let { iconLinks(it, base.toString()) }.orEmpty().take(2) + listOfNotNull(base.resolve("/favicon.ico"))
        for (url in candidates.distinct()) {
            val bytes = try {
                get(url, MAX_ICON, cut = false, until).first
            } catch (e: IOException) {
                failure = e
                null
            }
            val bitmap = bytes?.let(::decode) ?: continue
            return bytes to bitmap
        }
        failure?.let { throw it }
        return null
    }

    /**
     * A picture at a public https address, under the same rules as the icons: no cookies, no address on the
     * user's own network, every redirect checked. Null when it is not there or larger than [limit].
     */
    internal fun picture(url: String, limit: Long): ByteArray? = url.toHttpUrlOrNull()?.let {
        get(it, limit, cut = false, until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SITE_MS)).first
    }

    /** The body (null unless 200; [cut] keeps the start of a longer one, else it is null) and where it came from. */
    private fun get(url: HttpUrl, limit: Long, cut: Boolean, until: Long): Pair<ByteArray?, HttpUrl> {
        var from = url
        repeat(MAX_HOPS) {
            if (!from.isHttps || from.port != 443 || !isPublic(from.host)) return null to from
            val request = Request.Builder().url(from).header("User-Agent", USER_AGENT).build()
            val left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())
            if (left <= 0) throw IOException("Took too long")
            val call = client.newCall(request)
            call.timeout().timeout(minOf(left, CALL_MS), TimeUnit.MILLISECONDS)
            call.execute().use { response ->
                if (response.isRedirect) {
                    from = response.header("Location")?.let(from::resolve) ?: return null to from
                    return@repeat
                }
                if (response.code == 408 || response.code == 429 || response.code >= 500) throw BusyException(response.code)
                val source = response.body?.source()?.takeIf { response.code == 200 } ?: return null to from
                val longer = source.request(limit + 1)
                if (longer && !cut) return null to from
                return source.buffer.readByteArray(minOf(source.buffer.size, limit)) to from
            }
        }
        return null to from
    }

    /** The icons a page names, the sharpest first; SVGs and dark-mode ones left out. */
    internal fun iconLinks(page: ByteArray, base: String): List<HttpUrl> =
        Jsoup.parse(ByteArrayInputStream(page), null, base).select("link[rel][href]").mapNotNull { link ->
            val rel = link.attr("rel").lowercase().split(' ')
            val touch = rel.any { it.startsWith("apple-touch-icon") }
            if (!touch && "icon" !in rel) return@mapNotNull null
            if (link.attr("media").contains("dark", ignoreCase = true)) return@mapNotNull null
            val url = link.absUrl("href").toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return@mapNotNull null
            if (link.attr("type").contains("svg", ignoreCase = true) || url.encodedPath.endsWith(".svg", ignoreCase = true)) {
                return@mapNotNull null
            }
            val side = link.attr("sizes").lowercase().split(' ').mapNotNull { it.substringBefore('x').toIntOrNull() }.maxOrNull()
                ?: if (touch) 180 else if (url.encodedPath.endsWith(".ico", ignoreCase = true)) 32 else 64
            url to minOf(side, 180)
        }.sortedByDescending { it.second }.map { it.first }.distinct()

    /** What the bytes show, whatever the server called them; null when they are not a picture. */
    private fun decode(bytes: ByteArray): Bitmap? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        val side = minOf(options.outWidth, options.outHeight)
        if (side < 16 || maxOf(options.outWidth, options.outHeight) > MAX_SIDE) return null
        options.inJustDecodeBounds = false
        options.inSampleSize = 1
        while (side / (options.inSampleSize * 2) >= KEEP_SIDE) options.inSampleSize *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun fileName(domain: String): String =
        MessageDigest.getInstance("SHA-256").digest(domain.toByteArray()).take(16).joinToString("") { "%02x".format(it) }
}
