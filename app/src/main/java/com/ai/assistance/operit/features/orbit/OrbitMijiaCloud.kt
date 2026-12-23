package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.features.orbit.proxy.OrbitNet
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.FormBody
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resumeWithException

/**
 * Xiaomi's account sign-in and the Mi Home cloud (mainland China) for the Mi Home connector. The
 * user signs in on Xiaomi's own page, so their password never reaches Orbit; what comes back is the
 * session kept in [OrbitServiceAccounts]. Requests and answers are signed and RC4-coded with the
 * session's key, on top of HTTPS. Nothing here logs an address, a token or an answer.
 */
internal object OrbitMijiaCloud {
    private const val SID = "mijia"
    private const val SERVICE_LOGIN = "https://account.xiaomi.com/pass/serviceLogin"
    private const val LOGIN_URL = "https://account.xiaomi.com/longPolling/loginUrl"
    private const val API = "https://api.mijia.tech/app"
    private const val MAX_BODY = 8L * 1024 * 1024
    private const val AGENT = "Orbit-Android"
    private val random = SecureRandom()

    /** What a signed-in account needs for its requests; kept encrypted, never shown or logged. */
    class Session(
        val userId: String,
        val cUserId: String,
        val serviceToken: String,
        val ssecurity: String,
        /** Signs in again without the user when [serviceToken] runs out. */
        val passToken: String,
        val deviceId: String,
    ) {
        fun toSecrets(): Map<String, String> = mapOf(
            "user_id" to userId, "c_user_id" to cUserId, "service_token" to serviceToken,
            "ssecurity" to ssecurity, "pass_token" to passToken, "device_id" to deviceId,
        ).filterValues { it.isNotEmpty() }

        companion object {
            fun from(loaded: OrbitLoadedServiceAccount) = Session(
                userId = loaded.secret("user_id"), cUserId = loaded.secrets["c_user_id"].orEmpty(),
                serviceToken = loaded.secret("service_token"), ssecurity = loaded.secret("ssecurity"),
                passToken = loaded.secret("pass_token"), deviceId = loaded.secret("device_id"),
            )
        }
    }

    /** A sign-in in progress: [url] is Xiaomi's page, to open here or show as a QR code. */
    class Login internal constructor(val url: String, internal val poll: HttpUrl, internal val deviceId: String, internal val until: Long)

    /** The sign-in page was not used in time. */
    class LoginExpired : IllegalStateException("The Xiaomi sign-in page expired")

    /** The cloud no longer accepts this session. */
    class SessionRefused : IllegalStateException("Mi Home refused this session")

    /** Xiaomi answered, but not with a finished sign-in. */
    class LoginUnfinished(message: String) : IllegalStateException(message)

    /** The cloud answered with an error of its own, told by its number only: its text may repeat what was sent. */
    class CloudError(val code: Long) : IllegalStateException("Mi Home error $code")

    /** The cloud's answer does not say whether it did what was asked. */
    class Unclear : IllegalStateException("Mi Home gave an answer Orbit cannot read")

    private val http: OkHttpClient by lazy {
        OrbitNet.builder(OrbitNet.Feature.TOOL).followRedirects(false).followSslRedirects(false)
            .connectTimeout(20, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS).build()
    }
    /** Xiaomi holds the sign-in request open for about five minutes. */
    private val waiting: OkHttpClient by lazy {
        http.newBuilder().readTimeout(330, TimeUnit.SECONDS).callTimeout(340, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS).build()
    }

    private class Reply(val status: Int, val body: String, val cookies: Map<String, String>, val location: String?)

    private suspend fun send(request: Request, client: OkHttpClient = http): Reply = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)
            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        val text = it.body?.source()?.let { source ->
                            source.request(MAX_BODY + 1)
                            check(source.buffer.size <= MAX_BODY) { "The answer is too large" }
                            source.readUtf8()
                        }.orEmpty()
                        Reply(it.code, text, cookies(it.headers("Set-Cookie")), it.header("Location"))
                    }
                })
            }
        })
    }

    /** The cookies an answer sets, without the ones it clears. */
    internal fun cookies(headers: List<String>): Map<String, String> = headers.mapNotNull { line ->
        val pair = line.substringBefore(';')
        val name = pair.substringBefore('=', "").trim()
        val value = pair.substringAfter('=', "").trim().trim('"')
        if (name.isEmpty() || value.isEmpty() || value == "EXPIRED" || value == "deleted") null else name to value
    }.toMap()

    /** Only Xiaomi's own HTTPS addresses are opened with, or for, a session. */
    internal fun xiaomiUrl(raw: String?): HttpUrl? = raw?.toHttpUrlOrNull()?.takeIf { url ->
        url.isHttps && url.port == 443 && listOf("xiaomi.com", "mijia.tech", "mi.com").any { url.host == it || url.host.endsWith(".$it") }
    }

    private fun accountJson(reply: Reply): JSONObject {
        if (reply.status !in 200..299) throw LoginUnfinished("Xiaomi sign-in answered HTTP ${reply.status}")
        return try {
            JSONObject(reply.body.removePrefix("&&&START&&&"))
        } catch (e: org.json.JSONException) {
            throw LoginUnfinished("Xiaomi sign-in gave an answer Orbit cannot read")
        }
    }

    private fun request(url: HttpUrl, cookie: String? = null): Request = Request.Builder().url(url)
        .header("User-Agent", AGENT).apply { if (cookie != null) header("Cookie", cookie) }.build()

    private fun serviceLogin(): HttpUrl = SERVICE_LOGIN.toHttpUrl().newBuilder()
        .addQueryParameter("_json", "true").addQueryParameter("sid", SID).addQueryParameter("_locale", "zh_CN").build()

    private fun newDeviceId(): String {
        val letters = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        return String(CharArray(16) { letters[random.nextInt(letters.length)] })
    }

    /** Asks Xiaomi for a sign-in page. */
    suspend fun startLogin(): Login {
        val deviceId = newDeviceId()
        val first = accountJson(send(request(serviceLogin(), "deviceId=$deviceId")))
        val page = xiaomiUrl(first.optString("location")) ?: throw LoginUnfinished("Xiaomi gave no sign-in page")
        val url = LOGIN_URL.toHttpUrl().newBuilder().apply {
            // "_json" makes the page answer with data instead of showing itself in a browser.
            page.queryParameterNames.filter { it != "_json" && it != "qs" }
                .forEach { addQueryParameter(it, page.queryParameter(it).orEmpty()) }
            setQueryParameter("qs", "%3Fsid%3D$SID%26_locale%3Dzh_CN")
            setQueryParameter("_hasLogo", "false")
            setQueryParameter("_qrsize", "240")
            setQueryParameter("_dc", System.currentTimeMillis().toString())
        }.build()
        val started = accountJson(send(request(url)))
        val open = xiaomiUrl(started.optString("loginUrl"))
        val poll = xiaomiUrl(started.optString("lp"))
        if (started.optInt("code", -1) != 0 || open == null || poll == null) throw LoginUnfinished("Xiaomi gave no sign-in page")
        val seconds = started.optLong("timeout", 300L).coerceIn(30L, 600L)
        return Login(open.toString(), poll, deviceId, System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds))
    }

    /** Waits until the user signed in on [login]'s page. A dropped connection is taken up again. */
    suspend fun awaitLogin(login: Login): Session {
        val left = TimeUnit.NANOSECONDS.toMillis(login.until - System.nanoTime())
        val reply = withTimeoutOrNull(left.coerceAtLeast(1)) { poll(login.poll) } ?: throw LoginExpired()
        // Nobody signed in for as long as Xiaomi waits.
        if (reply.status == 304) throw LoginExpired()
        val json = accountJson(reply)
        if (json.optInt("code", -1) != 0) throw LoginExpired()
        return session(json, login.deviceId, null)
    }

    private suspend fun poll(url: HttpUrl): Reply {
        var pause = 2_000L
        while (true) {
            try {
                return send(request(url), waiting)
            } catch (e: OrbitNet.BlockedException) {
                throw e
            } catch (e: IOException) {
                // The phone may drop the connection while the browser is in front.
                delay(pause)
                pause = (pause * 2).coerceAtMost(20_000L)
            }
        }
    }

    /** A new session for [old]'s account without the user, or null when Xiaomi wants them to sign in. */
    suspend fun renew(old: Session): Session? {
        val cookie = "deviceId=${old.deviceId}; passToken=${old.passToken}; userId=${old.userId}" +
            if (old.cUserId.isNotEmpty()) "; cUserId=${old.cUserId}" else ""
        val json = accountJson(send(request(serviceLogin(), cookie)))
        if (json.optInt("code", -1) != 0 || json.optString("ssecurity").isEmpty()) return null
        return session(json, old.deviceId, old)
    }

    /** Finishes a sign-in: visits the service's return address, which sets its token. */
    private suspend fun session(json: JSONObject, deviceId: String, old: Session?): Session {
        fun field(name: String, before: String?): String =
            if (json.isNull(name)) before.orEmpty() else json.optString(name).ifEmpty { before.orEmpty() }
        val cookies = HashMap<String, String>()
        var next = xiaomiUrl(json.optString("location"))
        var hops = 0
        while (next != null && hops++ < 5 && cookies["serviceToken"] == null) {
            val reply = send(request(next))
            cookies += reply.cookies
            next = if (reply.status in 300..399) reply.location?.let { next?.resolve(it) }?.let { xiaomiUrl(it.toString()) } else null
        }
        val userId = field("userId", old?.userId)
        val ssecurity = field("ssecurity", null)
        val passToken = field("passToken", old?.passToken)
        val token = cookies["serviceToken"].orEmpty()
        if (userId.isEmpty() || ssecurity.isEmpty() || passToken.isEmpty() || token.isEmpty()) {
            throw LoginUnfinished("Xiaomi did not finish the sign-in")
        }
        return Session(userId, cookies["cUserId"] ?: field("cUserId", old?.cUserId), token, ssecurity, passToken, deviceId)
    }

    /** A body the HTTP client may send only once, so it never repeats a command by itself. */
    internal class Once(private val body: RequestBody) : RequestBody() {
        override fun contentType() = body.contentType()
        override fun contentLength() = body.contentLength()
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink)
        override fun isOneShot() = true
    }

    /**
     * Calls [path] of the Mi Home cloud and returns its "result" (null when it gives none). With
     * [change] it is sent at most once, and only an answer that says it worked counts.
     */
    suspend fun call(session: Session, path: String, data: JSONObject, change: Boolean = false): Any? {
        val json = whole(session, path, data, change)
        if (codeOf(json) == null && (change || !json.has("result"))) throw Unclear()
        return json.opt("result").takeUnless { it == JSONObject.NULL }
    }

    /** As [call], but the whole answer: Xiaomi's router service puts what it tells beside the "code". */
    suspend fun whole(session: Session, path: String, data: JSONObject, change: Boolean = false): JSONObject {
        val nonce = nonce()
        val key = signedNonce(session.ssecurity, nonce)
        val form = FormBody.Builder().apply {
            signedForm(path, data.toString(), key, session.ssecurity, nonce).forEach { (name, value) -> add(name, value) }
        }.build()
        val cookie = listOf(
            "userId" to session.userId, "cUserId" to session.cUserId, "serviceToken" to session.serviceToken,
            "yetAnotherServiceToken" to session.serviceToken, "PassportDeviceId" to session.deviceId,
            "countryCode" to "CN", "locale" to "zh_CN",
        ).filter { it.second.isNotEmpty() }.joinToString("; ") { "${it.first}=${it.second}" }
        val reply = send(Request.Builder().url("$API$path").post(if (change) Once(form) else form)
            .header("User-Agent", AGENT)
            .header("Accept-Encoding", "identity")
            .header("miot-accept-encoding", "GZIP")
            .header("miot-encrypt-algorithm", "ENCRYPT-RC4")
            .header("x-xiaomi-protocal-flag-cli", "PROTOCAL-HTTP2")
            .header("Cookie", cookie).build())
        if (reply.status == 401) throw SessionRefused()
        val json = answer(reply.body, key) ?: throw if (reply.status in 200..299) Unclear() else CloudError(reply.status.toLong())
        val code = codeOf(json)
        if (code != null && code != 0L) {
            if ((code == 2L || code == 3L) && "auth" in json.optString("message").lowercase()) throw SessionRefused()
            throw CloudError(code)
        }
        if (reply.status !in 200..299) throw CloudError(reply.status.toLong())
        return json
    }

    /** The "code" of an answer, or null when it has none that is a whole number. */
    internal fun codeOf(json: JSONObject): Long? = json.opt("code")?.toString()?.toLongOrNull()

    // ---- request coding ----

    /** Eight random bytes and the minute, which the cloud checks against its clock. */
    private fun nonce(): String {
        val bytes = ByteArray(12)
        random.nextBytes(bytes)
        ByteBuffer.wrap(bytes).putInt(8, (System.currentTimeMillis() / 60_000L).toInt())
        return Base64.getEncoder().encodeToString(bytes)
    }

    /** The key one request and its answer are coded with. */
    internal fun signedNonce(ssecurity: String, nonce: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(Base64.getDecoder().decode(ssecurity))
        digest.update(Base64.getDecoder().decode(nonce))
        return Base64.getEncoder().encodeToString(digest.digest())
    }

    private fun signature(path: String, fields: List<Pair<String, String>>, key: String): String {
        val text = (listOf("POST", path) + fields.map { "${it.first}=${it.second}" } + key).joinToString("&")
        return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8)))
    }

    /** The form of one request: the data and its hash, both coded, then signed. */
    internal fun signedForm(path: String, data: String, key: String, ssecurity: String, nonce: String): List<Pair<String, String>> {
        val plain = listOf("data" to data)
        val coded = (plain + ("rc4_hash__" to signature(path, plain, key))).map { (name, value) ->
            name to Base64.getEncoder().encodeToString(rc4(key, value.toByteArray(Charsets.UTF_8)))
        }
        return coded + listOf("signature" to signature(path, coded, key), "ssecurity" to ssecurity, "_nonce" to nonce)
    }

    /** An answer as JSON, coded (and maybe zipped) or plain; null when it is neither. */
    internal fun answer(body: String, key: String): JSONObject? {
        fun json(text: String) = runCatching { JSONTokener(text).nextValue() as? JSONObject }.getOrNull()
        val text = body.trim()
        if (text.startsWith("{")) return json(text)
        val bytes = runCatching { rc4(key, Base64.getDecoder().decode(text)) }.getOrNull() ?: return null
        val zipped = bytes.size > 2 && bytes[0] == 0x1f.toByte() && bytes[1] == 0x8b.toByte()
        val plain = if (!zipped) bytes else runCatching {
            GZIPInputStream(ByteArrayInputStream(bytes)).use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buffer = ByteArray(16 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    check(out.size() + read <= 4 * MAX_BODY) { "The answer is too large" }
                    out.write(buffer, 0, read)
                }
                out.toByteArray()
            }
        }.getOrNull() ?: return null
        return json(String(plain, Charsets.UTF_8))
    }

    /** RC4 with the first 1024 bytes of its stream dropped; coding and decoding are the same. */
    internal fun rc4(key: String, input: ByteArray): ByteArray {
        val k = Base64.getDecoder().decode(key)
        val s = IntArray(256) { it }
        var j = 0
        for (i in 0 until 256) {
            j = (j + s[i] + (k[i % k.size].toInt() and 0xff)) and 0xff
            val t = s[i]; s[i] = s[j]; s[j] = t
        }
        val out = ByteArray(input.size)
        var a = 0
        var b = 0
        for (n in -1024 until input.size) {
            a = (a + 1) and 0xff
            b = (b + s[a]) and 0xff
            val t = s[a]; s[a] = s[b]; s[b] = t
            if (n >= 0) out[n] = (input[n].toInt() xor s[(s[a] + s[b]) and 0xff]).toByte()
        }
        return out
    }
}
