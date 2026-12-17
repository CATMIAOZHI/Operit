package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.sun.mail.imap.IMAPFolder
import com.sun.mail.imap.IMAPStore
import com.sun.mail.iap.Argument
import com.sun.mail.imap.protocol.IMAPResponse
import com.sun.mail.imap.protocol.SearchSequence
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.Socket
import java.net.SocketException
import java.nio.charset.Charset
import java.util.Base64
import java.util.Date
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.mail.Address
import javax.mail.AuthenticationFailedException
import javax.mail.FetchProfile
import javax.mail.Flags
import javax.mail.Folder
import javax.mail.Message
import javax.mail.Multipart
import javax.mail.Part
import javax.mail.Session
import javax.mail.Store
import javax.mail.UIDFolder
import javax.mail.internet.ContentType
import javax.mail.internet.InternetAddress
import javax.mail.internet.MimeMessage
import javax.mail.internet.MimeUtility
import javax.mail.search.AndTerm
import javax.mail.search.BodyTerm
import javax.mail.search.FlagTerm
import javax.mail.search.FromStringTerm
import javax.mail.search.OrTerm
import javax.mail.search.SearchTerm
import javax.mail.search.SubjectTerm
import javax.net.SocketFactory
import javax.net.ssl.SSLSocketFactory

/**
 * Generic IMAP/SMTP mailbox backend for QQ, 163, iCloud, enterprise and custom mail servers.
 * Connects directly to the user's mail server over TLS (SSL or required STARTTLS); passwords stay
 * in [OrbitServiceAccounts] and never appear in logs, errors, or tool results.
 */
internal object OrbitImapBox {
    const val CONNECTOR_ID = "imap"
    private const val TIMEOUT_MS = "20000"
    private const val MAX_SCAN_MESSAGES = 600
    private const val SEARCH_WINDOW_SIZE = 200
    private const val MAX_MIME_DEPTH = 12
    private const val MAX_MIME_PARTS = 128
    private const val MAX_ATTACHMENTS = 50

    private val cancelExecutor = Executors.newCachedThreadPool { r ->
        Thread(r, "orbit-imap-cancel").apply { isDaemon = true }
    }

    /** Tracks raw sockets opened by JavaMail so coroutine cancellation can abort blocking reads/connects immediately. */
    private class TrackedSockets {
        val cancelled = AtomicBoolean(false)
        val finished = AtomicBoolean(false)
        private val sockets = CopyOnWriteArrayList<Socket>()

        fun checkActive() {
            if (cancelled.get()) throw CancellationException("IMAP/SMTP operation cancelled")
        }

        fun cancel() {
            if (cancelled.compareAndSet(false, true)) {
                cancelExecutor.execute {
                    for (s in sockets) runCatching { s.close() }
                    sockets.clear()
                }
            }
        }

        private fun register(socket: Socket): Socket {
            if (cancelled.get()) {
                runCatching { socket.close() }
                throw SocketException("Cancelled")
            }
            sockets.add(socket)
            if (cancelled.get()) {
                sockets.remove(socket)
                runCatching { socket.close() }
                throw SocketException("Cancelled")
            }
            return socket
        }

        val plainFactory: SocketFactory = object : SocketFactory() {
            private val delegate by lazy { getDefault() }
            override fun createSocket(): Socket = register(delegate.createSocket())
            override fun createSocket(host: String, port: Int): Socket = register(delegate.createSocket(host, port))
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                register(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress, port: Int): Socket = register(delegate.createSocket(host, port))
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                register(delegate.createSocket(address, port, localAddress, localPort))
        }

        val sslFactory: SSLSocketFactory = object : SSLSocketFactory() {
            private val delegate by lazy { getDefault() as SSLSocketFactory }
            override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
            override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
            override fun createSocket(): Socket = register(delegate.createSocket())
            override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
                register(delegate.createSocket(s, host, port, autoClose))
            override fun createSocket(host: String, port: Int): Socket = register(delegate.createSocket(host, port))
            override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
                register(delegate.createSocket(host, port, localHost, localPort))
            override fun createSocket(host: InetAddress, port: Int): Socket = register(delegate.createSocket(host, port))
            override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
                register(delegate.createSocket(address, port, localAddress, localPort))
        }
    }

    private suspend fun <T> runCancellableIo(
        sockets: TrackedSockets,
        block: () -> T,
    ): T = coroutineScope {
        val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!sockets.finished.get()) sockets.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                ensureActive()
                sockets.checkActive()
                block()
            }
        } finally {
            sockets.finished.set(true)
            watcher.cancel()
        }
    }

    data class Preset(
        val id: String,
        val imapHost: String,
        val imapPort: Int,
        val imapSsl: Boolean,
        val smtpHost: String,
        val smtpPort: Int,
        val smtpSsl: Boolean,
    )

    val PRESETS = listOf(
        Preset("qq", "imap.qq.com", 993, true, "smtp.qq.com", 465, true),
        Preset("163", "imap.163.com", 993, true, "smtp.163.com", 465, true),
        Preset("icloud", "imap.mail.me.com", 993, true, "smtp.mail.me.com", 587, false),
    )

    data class ServerConfig(
        val email: String,
        val username: String,
        val imapHost: String,
        val imapPort: Int,
        val imapSsl: Boolean,
        val smtpHost: String,
        val smtpPort: Int,
        val smtpSsl: Boolean,
    ) {
        fun toConfigMap(): Map<String, String> = mapOf(
            "email" to email,
            "username" to username,
            "imap_host" to imapHost,
            "imap_port" to imapPort.toString(),
            "imap_ssl" to imapSsl.toString(),
            "smtp_host" to smtpHost,
            "smtp_port" to smtpPort.toString(),
            "smtp_ssl" to smtpSsl.toString(),
        )

        companion object {
            private val HOST_RE = Regex("^[A-Za-z0-9.-]{1,253}$")

            fun validated(
                email: String,
                username: String,
                imapHost: String,
                imapPort: Int,
                imapSsl: Boolean,
                smtpHost: String,
                smtpPort: Int,
                smtpSsl: Boolean,
            ): ServerConfig {
                val cleanEmail = email.trim()
                require(OrbitMailAuth.isAddress(cleanEmail)) { "Not a valid email address" }
                val cleanUser = username.trim().ifEmpty { cleanEmail }
                val cleanImap = imapHost.trim().lowercase()
                val cleanSmtp = smtpHost.trim().lowercase()
                require(HOST_RE.matches(cleanImap) && '.' in cleanImap) { "Invalid IMAP server host" }
                require(HOST_RE.matches(cleanSmtp) && '.' in cleanSmtp) { "Invalid SMTP server host" }
                require(imapPort in 1..65535) { "Invalid IMAP port" }
                require(smtpPort in 1..65535) { "Invalid SMTP port" }
                return ServerConfig(cleanEmail, cleanUser, cleanImap, imapPort, imapSsl, cleanSmtp, smtpPort, smtpSsl)
            }

            fun fromAccount(account: OrbitServiceAccount): ServerConfig {
                val c = account.config
                return validated(
                    email = c["email"].orEmpty().ifEmpty { account.label },
                    username = c["username"].orEmpty().ifEmpty { account.label },
                    imapHost = c["imap_host"].orEmpty(),
                    imapPort = c["imap_port"]?.toIntOrNull() ?: 993,
                    imapSsl = c["imap_ssl"]?.toBooleanStrictOrNull() ?: true,
                    smtpHost = c["smtp_host"].orEmpty(),
                    smtpPort = c["smtp_port"]?.toIntOrNull() ?: 465,
                    smtpSsl = c["smtp_ssl"]?.toBooleanStrictOrNull() ?: true,
                )
            }
        }
    }

    internal fun encodeId(folder: String, uid: Long): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(folder.toByteArray(Charsets.UTF_8)) + ":" + uid

    internal fun decodeId(id: String): Pair<String, Long> {
        val sep = id.lastIndexOf(':')
        require(sep > 0 && sep < id.lastIndex) { "Invalid message id" }
        val folder = runCatching {
            String(Base64.getUrlDecoder().decode(id.substring(0, sep)), Charsets.UTF_8)
        }.getOrElse { throw IllegalArgumentException("Invalid message id") }
        val uid = id.substring(sep + 1).toLongOrNull() ?: throw IllegalArgumentException("Invalid message id")
        require(folder.isNotEmpty() && uid > 0L) { "Invalid message id" }
        return folder to uid
    }

    private fun imapProperties(cfg: ServerConfig, sockets: TrackedSockets): Properties = Properties().apply {
        val proto = if (cfg.imapSsl) "imaps" else "imap"
        put("mail.store.protocol", proto)
        put("mail.$proto.host", cfg.imapHost)
        put("mail.$proto.port", cfg.imapPort.toString())
        put("mail.$proto.connectiontimeout", TIMEOUT_MS)
        put("mail.$proto.timeout", TIMEOUT_MS)
        put("mail.$proto.writetimeout", TIMEOUT_MS)
        put("mail.$proto.peek", "true")
        put("mail.$proto.ssl.checkserveridentity", "true")
        // Track the raw TCP socket for every protocol (including IMAPS) so SocketFetcher uses
        // plainFactory.createSocket() before connect() and never falls back to untracked sockets.
        put("mail.$proto.socketFactory", sockets.plainFactory)
        put("mail.$proto.socketFactory.fallback", "false")
        throughOrbitProxy(proto)
        if (!cfg.imapSsl) {
            put("mail.imap.ssl.socketFactory", sockets.sslFactory)
            put("mail.imap.starttls.enable", "true")
            put("mail.imap.starttls.required", "true")
        }
    }

    private fun smtpProperties(cfg: ServerConfig, sockets: TrackedSockets): Properties = Properties().apply {
        val proto = if (cfg.smtpSsl) "smtps" else "smtp"
        put("mail.transport.protocol", proto)
        put("mail.$proto.host", cfg.smtpHost)
        put("mail.$proto.port", cfg.smtpPort.toString())
        put("mail.$proto.auth", "true")
        put("mail.$proto.connectiontimeout", TIMEOUT_MS)
        put("mail.$proto.timeout", TIMEOUT_MS)
        put("mail.$proto.writetimeout", TIMEOUT_MS)
        put("mail.$proto.ssl.checkserveridentity", "true")
        put("mail.$proto.socketFactory", sockets.plainFactory)
        put("mail.$proto.socketFactory.fallback", "false")
        throughOrbitProxy(proto)
        if (!cfg.smtpSsl) {
            put("mail.smtp.ssl.socketFactory", sockets.sslFactory)
            put("mail.smtp.starttls.enable", "true")
            put("mail.smtp.starttls.required", "true")
        }
        put("mail.alternates", cfg.email)
    }

    /** With Orbit Proxy on, mail goes through its open door (an HTTP tunnel), or not at all. */
    private fun Properties.throughOrbitProxy(proto: String) {
        val net = com.ai.assistance.operit.features.orbit.proxy.OrbitNet
        if (!net.active) return
        val address = net.openProxy()?.address() as? java.net.InetSocketAddress
        if (net.mode !is com.ai.assistance.operit.features.orbit.proxy.OrbitNet.Mode.Ready || address == null) {
            throw com.ai.assistance.operit.features.orbit.proxy.OrbitNet.BlockedException(net.blockedMessage())
        }
        put("mail.$proto.proxy.host", "127.0.0.1")
        put("mail.$proto.proxy.port", address.port.toString())
    }

    /** Verifies both IMAP inbox access and SMTP login handshake (without sending mail). */
    suspend fun verify(cfg: ServerConfig, password: String) {
        require(password.isNotEmpty()) { "Password or authorization code is required" }
        val sockets = TrackedSockets()
        runCancellableIo(sockets) {
            try {
                val imapSession = Session.getInstance(imapProperties(cfg, sockets))
                val imapProto = if (cfg.imapSsl) "imaps" else "imap"
                val store = imapSession.getStore(imapProto)
                sockets.checkActive()
                store.connect(cfg.imapHost, cfg.imapPort, cfg.username, password)
                if (store is IMAPStore) {
                    runCatching { store.id(mapOf("name" to "Orbit", "version" to "1.0", "vendor" to "Orbit")) }
                }
                try {
                    sockets.checkActive()
                    val inbox = store.getFolder("INBOX")
                    inbox.open(Folder.READ_ONLY)
                    inbox.close(false)
                } finally {
                    runCatching { store.close() }
                }

                sockets.checkActive()
                val smtpSession = Session.getInstance(smtpProperties(cfg, sockets))
                val smtpProto = if (cfg.smtpSsl) "smtps" else "smtp"
                val transport = smtpSession.getTransport(smtpProto)
                try {
                    transport.connect(cfg.smtpHost, cfg.smtpPort, cfg.username, password)
                } finally {
                    runCatching { transport.close() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (sockets.cancelled.get()) throw CancellationException("Cancelled", e)
                throw e
            }
        }
    }

    private suspend fun <T> withStore(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        block: (Store, ServerConfig, () -> Unit) -> T,
    ): T {
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, account.id)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val cfg = ServerConfig.fromAccount(loaded.account)
        val password = loaded.secret("password")
        val sockets = TrackedSockets()
        return try {
            runCancellableIo(sockets) {
                val imapSession = Session.getInstance(imapProperties(cfg, sockets))
                val imapProto = if (cfg.imapSsl) "imaps" else "imap"
                val store = imapSession.getStore(imapProto)
                try {
                    sockets.checkActive()
                    store.connect(cfg.imapHost, cfg.imapPort, cfg.username, password)
                    if (store is IMAPStore) {
                        runCatching { store.id(mapOf("name" to "Orbit", "version" to "1.0", "vendor" to "Orbit")) }
                    }
                    sockets.checkActive()
                    block(store, cfg, sockets::checkActive)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (sockets.cancelled.get()) throw CancellationException("Cancelled", e)
                    throw e
                } finally {
                    runCatching { store.close() }
                }
            }
        } catch (e: AuthenticationFailedException) {
            if (sockets.cancelled.get()) throw CancellationException("Cancelled", e)
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, loaded.account.id, loaded.account.revision)
            throw OrbitServiceSignInNeeded(
                "${loaded.account.label} rejected the saved password or auth code. Ask the user to reconnect it in Settings → Connectors."
            )
        }
    }

    private fun allFolders(store: Store): List<Folder> =
        runCatching { store.defaultFolder.list("*").toList() }.getOrElse { listOf(store.getFolder("INBOX")) }
            .filter { runCatching { (it.type and Folder.HOLDS_MESSAGES) != 0 }.getOrDefault(false) }

    private fun resolveFolder(store: Store, name: String?): Folder {
        val wanted = name?.trim().orEmpty().ifEmpty { "inbox" }
        val lower = wanted.lowercase()
        if (lower == "inbox") return store.getFolder("INBOX")
        val folders = allFolders(store)
        folders.firstOrNull { it.fullName.equals(wanted, ignoreCase = true) || it.name.equals(wanted, ignoreCase = true) }
            ?.let { return it }
        val aliases = when (lower) {
            "sent" -> listOf("sent", "sent messages", "sent mail", "已发送")
            "drafts" -> listOf("drafts", "draft", "草稿箱", "草稿")
            "trash" -> listOf("trash", "deleted", "deleted messages", "已删除", "垃圾箱")
            "spam", "junk" -> listOf("junk", "spam", "垃圾邮件")
            "archive", "all" -> listOf("archive", "all mail", "归档", "所有邮件")
            else -> emptyList()
        }
        if (aliases.isNotEmpty()) {
            folders.firstOrNull { f ->
                val fn = f.name.lowercase()
                val full = f.fullName.lowercase()
                aliases.any { a -> fn == a || full.endsWith("/$a") || full.endsWith(".$a") }
            }?.let { return it }
            if (store is IMAPStore) {
                val attr = when (lower) {
                    "sent" -> "\\Sent"
                    "drafts" -> "\\Drafts"
                    "trash" -> "\\Trash"
                    "spam", "junk" -> "\\Junk"
                    "archive" -> "\\Archive"
                    "all" -> "\\All"
                    else -> null
                }
                if (attr != null) {
                    folders.filterIsInstance<IMAPFolder>().firstOrNull { f ->
                        runCatching { f.attributes.any { it.equals(attr, ignoreCase = true) } }.getOrDefault(false)
                    }?.let { return it }
                }
            }
        }
        if (lower == "all") return store.getFolder("INBOX")
        throw IllegalArgumentException("Folder not found: $wanted")
    }

    suspend fun folders(context: Context, orbitId: String, account: OrbitServiceAccount): JSONArray =
        withStore(context, orbitId, account) { store, _, checkActive ->
            checkActive()
            JSONArray().apply {
                allFolders(store).take(60).forEach { f ->
                    checkActive()
                    val o = JSONObject().put("name", f.fullName)
                    runCatching {
                        o.put("total", f.messageCount).put("unread", f.unreadMessageCount)
                    }
                    put(o)
                }
            }
        }

    private fun formatAddresses(addresses: Array<Address>?): String =
        addresses.orEmpty().joinToString(", ") { addr ->
            if (addr is InternetAddress) {
                val personal = addr.personal?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }
                if (!personal.isNullOrBlank()) "$personal <${addr.address}>" else addr.address.orEmpty()
            } else addr.toString()
        }

    private fun summaryJson(folderName: String, uid: Long, msg: Message): JSONObject = JSONObject()
        .put("id", encodeId(folderName, uid))
        .put("from", formatAddresses(msg.from))
        .put("subject", msg.subject.orEmpty())
        .put("date", msg.sentDate?.let { OrbitMailBox.dateFormat.format(it) }.orEmpty())
        .put("unread", !msg.isSet(Flags.Flag.SEEN))

    /**
     * Finds the largest sequence number in 1..[count] whose UID is strictly less than [beforeUid].
     * Uses an O(1) UID lookup when the cursor message still exists, falling back to O(log N) binary
     * search on strictly ascending IMAP UIDs when the cursor message was deleted.
     */
    private fun findUpperSeqBeforeUid(
        folder: Folder,
        uidFolder: UIDFolder,
        count: Int,
        beforeUid: Long,
        checkActive: () -> Unit,
    ): Int {
        if (count <= 0) return 0
        checkActive()
        val pivot = try {
            uidFolder.getMessageByUID(beforeUid)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (pivot != null && pivot.messageNumber in 1..count) return pivot.messageNumber - 1
        var lo = 1
        var hi = count
        var best = 0
        while (lo <= hi) {
            checkActive()
            val mid = lo + (hi - lo) / 2
            val uid = uidFolder.getUID(folder.getMessage(mid))
            if (uid in 1L until beforeUid) {
                best = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return best
    }

    private data class WindowSearchPage(
        val pairs: List<Pair<Long, Message>>,
        val nextBefore: Long?,
        val headersOnlyFallback: Boolean,
    )

    /**
     * Executes RFC 3501 `UID SEARCH UID minUid:maxUid <term>` directly on the server so results
     * are immutable UIDs unaffected by concurrent EXPUNGEs, and never triggers JavaMail's unbounded
     * client-side `BodyTerm` (`Part.getContent()`) fallback. Returns null if the server rejects SEARCH.
     */
    private fun serverUidSearch(
        imapFolder: IMAPFolder,
        minUid: Long,
        maxUid: Long,
        term: SearchTerm,
        checkActive: () -> Unit,
    ): Set<Long>? {
        checkActive()
        return try {
            @Suppress("UNCHECKED_CAST")
            imapFolder.doCommand { protocol ->
                val ascii = SearchSequence.isAscii(term)
                val charset = if (ascii) null else "UTF-8"
                val args = Argument()
                if (charset != null) {
                    args.writeAtom("CHARSET")
                    args.writeAtom(charset)
                }
                args.writeAtom("UID")
                args.writeAtom("$minUid:$maxUid")
                args.append(SearchSequence(protocol).generateSequence(term, charset))
                val responses = protocol.command("UID SEARCH", args)
                val uids = LinkedHashSet<Long>()
                for (i in responses.indices) {
                    val r = responses[i] as? IMAPResponse ?: continue
                    if (r.isUnTagged && r.keyEquals("SEARCH")) {
                        var uid = r.readLong()
                        while (uid != -1L) {
                            if (uid in minUid..maxUid) uids += uid
                            uid = r.readLong()
                        }
                        responses[i] = null
                    }
                }
                val last = responses.lastOrNull()
                protocol.notifyResponseHandlers(responses)
                if (last != null) protocol.handleResult(last)
                uids
            } as? Set<Long>
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            checkActive()
            null
        }
    }

    /**
     * Evaluates [term] over bounded descending windows ending before [beforeUid], mapping matches
     * exclusively by immutable IMAP UIDs, capping total scanned messages per call, and advancing
     * `next_before` even across sparse matches.
     */
    private fun searchWindowed(
        folder: Folder,
        uidFolder: UIDFolder,
        term: SearchTerm,
        unreadOnly: Boolean,
        query: String?,
        beforeUid: Long?,
        max: Int,
        checkActive: () -> Unit,
    ): WindowSearchPage {
        val count = folder.messageCount
        if (count <= 0) return WindowSearchPage(emptyList(), null, false)
        val endSeq = if (beforeUid == null) count else findUpperSeqBeforeUid(folder, uidFolder, count, beforeUid, checkActive)
        if (endSeq <= 0) return WindowSearchPage(emptyList(), null, false)
        val collected = ArrayList<Pair<Long, Message>>(max + 1)
        val uidProfile = FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) }
        val uidFlagsProfile = FetchProfile().apply {
            add(UIDFolder.FetchProfileItem.UID)
            add(FetchProfile.Item.FLAGS)
        }
        val envelopeProfile = FetchProfile().apply {
            add(FetchProfile.Item.ENVELOPE)
            if (unreadOnly) add(FetchProfile.Item.FLAGS)
        }
        var hi = endSeq
        var scanned = 0
        var oldestScannedUid: Long? = null
        var headersOnlyFallback = false
        while (hi >= 1 && collected.size <= max && scanned < MAX_SCAN_MESSAGES) {
            checkActive()
            val budget = MAX_SCAN_MESSAGES - scanned
            val windowSize = SEARCH_WINDOW_SIZE.coerceAtMost(budget)
            val lo = (hi - windowSize + 1).coerceAtLeast(1)
            scanned += (hi - lo + 1)
            val window = folder.getMessages(lo, hi)
            folder.fetch(window, if (query == null && unreadOnly) uidFlagsProfile else uidProfile)
            val byUid = LinkedHashMap<Long, Message>(window.size)
            var minUid = Long.MAX_VALUE
            var maxUid = Long.MIN_VALUE
            for (msg in window) {
                val uid = uidFolder.getUID(msg)
                if (uid <= 0L) continue
                if (oldestScannedUid == null || uid < oldestScannedUid) oldestScannedUid = uid
                if (beforeUid != null && uid >= beforeUid) continue
                byUid[uid] = msg
                if (uid < minUid) minUid = uid
                if (uid > maxUid) maxUid = uid
            }
            if (byUid.isNotEmpty()) {
                val matchedUids: List<Long> = if (query == null && unreadOnly) {
                    byUid.entries.filter { (_, m) -> !m.isSet(Flags.Flag.SEEN) }.map { it.key }
                } else {
                    val serverUids = (folder as? IMAPFolder)?.let {
                        serverUidSearch(it, minUid, maxUid, term, checkActive)
                    }
                    if (serverUids != null) {
                        byUid.keys.filter { it in serverUids }
                    } else {
                        // Server rejected UID SEARCH (e.g., unsupported charset): match Subject/From
                        // via one bounded ENVELOPE FETCH and mark search_scope=headers_only.
                        headersOnlyFallback = true
                        checkActive()
                        val candidates = byUid.values.toTypedArray()
                        folder.fetch(candidates, envelopeProfile)
                        val needle = query.orEmpty()
                        byUid.entries.filter { (_, msg) ->
                            (!unreadOnly || !msg.isSet(Flags.Flag.SEEN)) &&
                                (msg.subject.orEmpty().contains(needle, ignoreCase = true) ||
                                    formatAddresses(msg.from).contains(needle, ignoreCase = true))
                        }.map { it.key }
                    }
                }
                for (uid in matchedUids.sortedDescending()) {
                    byUid[uid]?.let { collected += uid to it }
                    if (collected.size > max) break
                }
            }
            hi = lo - 1
        }
        val page = collected.take(max)
        val nextBefore = when {
            collected.size > max -> page.lastOrNull()?.first?.takeIf { it > 1L }
            hi >= 1 -> {
                listOfNotNull(page.lastOrNull()?.first, oldestScannedUid?.takeIf { it > 0L })
                    .minOrNull()
                    ?.takeIf { it > 1L && (beforeUid == null || it < beforeUid) }
            }
            else -> null
        }
        return WindowSearchPage(page, nextBefore, headersOnlyFallback)
    }

    suspend fun list(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        folderName: String?,
        limit: Int,
        unreadOnly: Boolean,
        before: String?,
    ): JSONObject = withStore(context, orbitId, account) { store, _, checkActive ->
        val max = limit.coerceIn(1, OrbitMailBox.MAX_LIST)
        val folder = resolveFolder(store, folderName)
        folder.open(Folder.READ_ONLY)
        try {
            val uidFolder = folder as? UIDFolder ?: error("Server does not support IMAP UIDs")
            val beforeUid = before?.trim()?.toLongOrNull()
            val (pagePairs, nextBefore) = if (unreadOnly) {
                val res = searchWindowed(folder, uidFolder, FlagTerm(Flags(Flags.Flag.SEEN), false), unreadOnly = true, query = null, beforeUid, max, checkActive)
                res.pairs to res.nextBefore
            } else {
                val count = folder.messageCount
                val endSeq = if (beforeUid == null) count else findUpperSeqBeforeUid(folder, uidFolder, count, beforeUid, checkActive)
                if (endSeq <= 0) emptyList<Pair<Long, Message>>() to null
                else {
                    checkActive()
                    val startSeq = (endSeq - max + 1).coerceAtLeast(1)
                    val slice = folder.getMessages(startSeq, endSeq)
                    val uidProfile = FetchProfile().apply { add(UIDFolder.FetchProfileItem.UID) }
                    folder.fetch(slice, uidProfile)
                    val pairs = ArrayList<Pair<Long, Message>>(slice.size)
                    for (i in slice.indices.reversed()) {
                        val uid = uidFolder.getUID(slice[i])
                        if (uid > 0L && (beforeUid == null || uid < beforeUid)) pairs += uid to slice[i]
                    }
                    val next = if (startSeq > 1) pairs.lastOrNull()?.first?.takeIf { it > 1L } else null
                    pairs to next
                }
            }
            val page = pagePairs.map { it.second }
            if (page.isNotEmpty()) {
                checkActive()
                val fp = FetchProfile().apply {
                    add(FetchProfile.Item.ENVELOPE)
                    add(FetchProfile.Item.FLAGS)
                }
                folder.fetch(page.toTypedArray(), fp)
            }
            val items = JSONArray()
            pagePairs.forEach { (uid, m) ->
                items.put(summaryJson(folder.fullName, uid, m))
            }
            JSONObject().put("folder", folder.fullName).put("messages", items).apply {
                if (nextBefore != null) put("next_before", nextBefore.toString())
            }
        } finally {
            runCatching { folder.close(false) }
        }
    }

    suspend fun search(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        query: String,
        folderName: String?,
        limit: Int,
        unreadOnly: Boolean,
        before: String?,
    ): JSONObject = withStore(context, orbitId, account) { store, _, checkActive ->
        val max = limit.coerceIn(1, OrbitMailBox.MAX_LIST)
        val q = query.trim()
        require(q.isNotEmpty()) { "search needs query" }
        val folder = resolveFolder(store, folderName)
        folder.open(Folder.READ_ONLY)
        try {
            val uidFolder = folder as? UIDFolder ?: error("Server does not support IMAP UIDs")
            var term: SearchTerm = OrTerm(arrayOf(SubjectTerm(q), FromStringTerm(q), BodyTerm(q)))
            if (unreadOnly) term = AndTerm(term, FlagTerm(Flags(Flags.Flag.SEEN), false))
            val beforeUid = before?.trim()?.toLongOrNull()
            val searchPage = searchWindowed(folder, uidFolder, term, unreadOnly = unreadOnly, query = q, beforeUid, max, checkActive)
            val pagePairs = searchPage.pairs
            val nextBefore = searchPage.nextBefore
            if (pagePairs.isNotEmpty()) {
                checkActive()
                val fp = FetchProfile().apply {
                    add(FetchProfile.Item.ENVELOPE)
                    add(FetchProfile.Item.FLAGS)
                }
                folder.fetch(pagePairs.map { it.second }.toTypedArray(), fp)
            }
            val items = JSONArray()
            pagePairs.forEach { (uid, m) ->
                items.put(summaryJson(folder.fullName, uid, m))
            }
            JSONObject().put("folder", folder.fullName).put("messages", items).apply {
                if (nextBefore != null) put("next_before", nextBefore.toString())
                if (searchPage.headersOnlyFallback) {
                    put("search_scope", "headers_only")
                    put("note", "IMAP server rejected full-text UID SEARCH; matched Subject and From headers only.")
                }
            }
        } finally {
            runCatching { folder.close(false) }
        }
    }

    private class Extracted(
        var plain: OrbitMailBox.Text? = null,
        var html: OrbitMailBox.Text? = null,
        val attachments: MutableList<Pair<Part, String>> = mutableListOf(),
        var partsVisited: Int = 0,
    )

    internal fun charsetOf(contentType: String?): Charset {
        val raw = runCatching { contentType?.let { ContentType(it).getParameter("charset") } }.getOrNull()?.trim()
        if (raw.isNullOrEmpty()) return Charsets.UTF_8
        val normalized = when (raw.lowercase()) {
            "gb2312", "gb_2312", "gbk" -> "GB18030"
            else -> raw
        }
        return runCatching { Charset.forName(normalized) }.getOrDefault(Charsets.UTF_8)
    }

    private fun readBounded(stream: InputStream, maxBytes: Int, charset: Charset, checkActive: () -> Unit): OrbitMailBox.Text {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        var cut = false
        stream.use { input ->
            while (true) {
                checkActive()
                val n = input.read(buf)
                if (n < 0) break
                val take = (maxBytes - total).coerceAtMost(n)
                if (take > 0) {
                    out.write(buf, 0, take)
                    total += take
                }
                if (take < n) {
                    cut = true
                    break
                }
            }
        }
        return OrbitMailBox.Text(String(out.toByteArray(), charset), cut)
    }

    private fun extractPart(part: Part, out: Extracted, includeBody: Boolean, checkActive: () -> Unit, depth: Int = 0) {
        if (depth > MAX_MIME_DEPTH || out.partsVisited >= MAX_MIME_PARTS) return
        checkActive()
        out.partsVisited++
        val disposition = runCatching { part.disposition }.getOrNull().orEmpty()
        val rawName = runCatching { part.fileName }.getOrNull()
            ?.let { runCatching { MimeUtility.decodeText(it) }.getOrDefault(it) }
        val isAttachment = disposition.equals(Part.ATTACHMENT, true) ||
            (!rawName.isNullOrBlank() && !part.isMimeType("text/plain") && !part.isMimeType("text/html"))
        if (isAttachment) {
            if (out.attachments.size < MAX_ATTACHMENTS) {
                out.attachments += part to (rawName?.takeIf { it.isNotBlank() } ?: "attachment-${out.attachments.size + 1}")
            }
            return
        }
        when {
            part.isMimeType("multipart/*") -> {
                if (depth >= MAX_MIME_DEPTH) return
                val mp = try {
                    part.content as? Multipart
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                } ?: return
                for (i in 0 until mp.count) {
                    if (out.partsVisited >= MAX_MIME_PARTS) break
                    extractPart(mp.getBodyPart(i), out, includeBody, checkActive, depth + 1)
                }
            }
            includeBody && part.isMimeType("text/plain") && out.plain == null -> {
                val cs = charsetOf(runCatching { part.contentType }.getOrNull())
                out.plain = try {
                    readBounded(part.inputStream, OrbitMailBox.MAX_TEXT_BYTES, cs, checkActive)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
            includeBody && part.isMimeType("text/html") && out.html == null -> {
                val cs = charsetOf(runCatching { part.contentType }.getOrNull())
                out.html = try {
                    readBounded(part.inputStream, OrbitMailBox.MAX_TEXT_BYTES, cs, checkActive)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    suspend fun read(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        id: String,
        startChar: Int,
        maxChars: Int,
    ): JSONObject = withStore(context, orbitId, account) { store, _, checkActive ->
        val (folderName, uid) = decodeId(id)
        val folder = store.getFolder(folderName)
        folder.open(Folder.READ_ONLY)
        try {
            val msg = (folder as? UIDFolder)?.getMessageByUID(uid)
                ?: throw IllegalArgumentException("Message not found")
            val extracted = Extracted()
            extractPart(msg, extracted, includeBody = true, checkActive = checkActive)
            val full = OrbitMailBox.text(extracted.plain, extracted.html)
            val begin = (startChar - 1).coerceIn(0, full.value.length)
            val end = (begin + maxChars).coerceAtMost(full.value.length)
            val slice = full.value.substring(begin, end)
            val attachments = JSONArray()
            extracted.attachments.forEachIndexed { idx, (part, name) ->
                attachments.put(JSONObject()
                    .put("index", idx + 1)
                    .put("name", name)
                    .put("size", part.size.coerceAtLeast(0))
                    .put("type", part.contentType.substringBefore(';').trim()))
            }
            JSONObject()
                .put("id", id)
                .put("folder", folderName)
                .put("from", formatAddresses(msg.from))
                .put("to", formatAddresses(msg.getRecipients(Message.RecipientType.TO)))
                .put("cc", formatAddresses(msg.getRecipients(Message.RecipientType.CC)))
                .put("subject", msg.subject.orEmpty())
                .put("date", msg.sentDate?.let { OrbitMailBox.dateFormat.format(it) }.orEmpty())
                .put("unread", !msg.isSet(Flags.Flag.SEEN))
                .put("body", slice)
                .put("total_chars", full.value.length)
                .put("attachments", attachments)
                .apply {
                    if (end < full.value.length) put("next_start_char", end + 1)
                    if (full.truncated) put("truncated", true)
                }
        } finally {
            runCatching { folder.close(false) }
        }
    }

    suspend fun saveAttachment(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        id: String,
        index: Int,
    ): JSONObject = withStore(context, orbitId, account) { store, _, checkActive ->
        val (folderName, uid) = decodeId(id)
        val folder = store.getFolder(folderName)
        folder.open(Folder.READ_ONLY)
        try {
            val msg = (folder as? UIDFolder)?.getMessageByUID(uid)
                ?: throw IllegalArgumentException("Message not found")
            val extracted = Extracted()
            extractPart(msg, extracted, includeBody = false, checkActive = checkActive)
            val (part, name) = extracted.attachments.getOrNull(index - 1)
                ?: throw IllegalArgumentException("Attachment $index not found")
            val target = OrbitMailBox.attachmentFile(context, orbitId, name, index)
            var written = 0L
            try {
                part.inputStream.use { input ->
                    target.outputStream().use { output ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            checkActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            written += n
                            check(written <= OrbitMailBox.MAX_ATTACHMENT_BYTES) {
                                "Attachment is larger than ${OrbitMailBox.MAX_ATTACHMENT_BYTES / (1024 * 1024)} MB"
                            }
                            output.write(buf, 0, n)
                        }
                    }
                }
            } catch (e: Exception) {
                target.delete()
                target.parentFile?.let { if (it.list().isNullOrEmpty()) it.delete() }
                throw e
            }
            JSONObject().put("path", target.absolutePath).put("name", target.name).put("bytes", written)
        } finally {
            runCatching { folder.close(false) }
        }
    }

    suspend fun mark(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        ids: List<String>,
        read: Boolean,
    ): Int = withStore(context, orbitId, account) { store, _, checkActive ->
        require(ids.isNotEmpty() && ids.size <= OrbitMailBox.MAX_IDS) { "Give 1-${OrbitMailBox.MAX_IDS} message ids" }
        val byFolder = ids.map(::decodeId).groupBy({ it.first }, { it.second })
        var changed = 0
        for ((folderName, uids) in byFolder) {
            checkActive()
            val folder = store.getFolder(folderName)
            folder.open(Folder.READ_WRITE)
            try {
                val uidFolder = folder as? UIDFolder ?: error("Server does not support IMAP UIDs")
                val messages = uidFolder.getMessagesByUID(uids.toLongArray()).filterNotNull()
                messages.forEach {
                    checkActive()
                    it.setFlag(Flags.Flag.SEEN, read)
                    changed++
                }
            } finally {
                runCatching { folder.close(false) }
            }
        }
        changed
    }

    suspend fun archive(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        ids: List<String>,
    ): Int = withStore(context, orbitId, account) { store, _, checkActive ->
        require(ids.isNotEmpty() && ids.size <= OrbitMailBox.MAX_IDS) { "Give 1-${OrbitMailBox.MAX_IDS} message ids" }
        val imapStore = store as? IMAPStore
        val supportsMove = imapStore?.let { runCatching { it.hasCapability("MOVE") }.getOrDefault(false) } == true
        val supportsUidPlus = imapStore?.let { runCatching { it.hasCapability("UIDPLUS") }.getOrDefault(false) } == true
        check(supportsMove || supportsUidPlus) {
            "This IMAP server does not support safe MOVE or UIDPLUS archive without affecting other deleted mail"
        }
        val archiveFolder = resolveFolder(store, "archive")
        val byFolder = ids.map(::decodeId).groupBy({ it.first }, { it.second })
        var moved = 0
        for ((folderName, uids) in byFolder) {
            checkActive()
            if (folderName.equals(archiveFolder.fullName, ignoreCase = true)) continue
            val folder = store.getFolder(folderName)
            folder.open(Folder.READ_WRITE)
            try {
                val imapFolder = folder as? IMAPFolder ?: error("Server does not support safe IMAP folder operations")
                val messages = imapFolder.getMessagesByUID(uids.toLongArray()).filterNotNull()
                if (messages.isNotEmpty()) {
                    val arr = messages.toTypedArray()
                    if (supportsMove) {
                        imapFolder.moveMessages(arr, archiveFolder)
                    } else {
                        imapFolder.copyMessages(arr, archiveFolder)
                        arr.forEach { it.setFlag(Flags.Flag.DELETED, true) }
                        // Targeted UID EXPUNGE removes only these exact messages, never unrelated \Deleted mail.
                        imapFolder.expunge(arr)
                    }
                    moved += messages.size
                }
            } finally {
                runCatching { folder.close(false) }
            }
        }
        moved
    }

    private fun fakeMailAccount(cfg: ServerConfig, account: OrbitServiceAccount) = OrbitMailAccount(
        id = account.id,
        provider = OrbitMailProvider.GMAIL,
        email = cfg.email,
        addedAt = account.addedAt,
        needsSignIn = account.needsSignIn,
        consumer = false,
        calendar = false,
    )

    suspend fun composeReply(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        id: String,
        all: Boolean,
        draft: OrbitMailBox.Draft,
        english: Boolean,
        needsRecipient: Boolean,
    ): OrbitMailBox.Composed = withStore(context, orbitId, account) { store, cfg, checkActive ->
        val (folderName, uid) = decodeId(id)
        val folder = store.getFolder(folderName)
        folder.open(Folder.READ_ONLY)
        try {
            val msg = (folder as? UIDFolder)?.getMessageByUID(uid)
                ?: throw IllegalArgumentException("Message not found")
            val extracted = Extracted()
            extractPart(msg, extracted, includeBody = true, checkActive = checkActive)
            val originalText = OrbitMailBox.text(extracted.plain, extracted.html).value
            val who = formatAddresses(msg.from).ifBlank { cfg.email }
            val whenSent = msg.sentDate?.let { OrbitMailBox.dateFormat.format(it) }.orEmpty()
            val quote = OrbitMailBox.quoted(originalText, who, whenSent, english)
            OrbitMailBox.checkRecipients(
                OrbitMailBox.replyTo(fakeMailAccount(cfg, account), msg, all, draft, quote, id),
                needsRecipient,
            )
        } finally {
            runCatching { folder.close(false) }
        }
    }

    suspend fun saveDraft(
        context: Context,
        orbitId: String,
        account: OrbitServiceAccount,
        composed: OrbitMailBox.Composed,
    ): JSONObject = withStore(context, orbitId, account) { store, cfg, checkActive ->
        checkActive()
        val drafts = resolveFolder(store, "drafts")
        val mime = OrbitMailBox.mime(OrbitMailBox.session(cfg.email), fakeMailAccount(cfg, account), composed)
        mime.setFlag(Flags.Flag.DRAFT, true)
        drafts.open(Folder.READ_WRITE)
        try {
            drafts.appendMessages(arrayOf(mime))
        } finally {
            runCatching { drafts.close(false) }
        }
        JSONObject().put("saved", true).put("folder", drafts.fullName).put("subject", composed.subject)
    }

    suspend fun send(
        context: Context,
        orbitId: String,
        accountId: String,
        expectedRevision: Long?,
        expectedFrom: String?,
        composed: OrbitMailBox.Composed,
    ): String {
        OrbitMailBox.checkRecipients(composed, needsRecipient = true)
        val loaded = OrbitServiceAccounts.loadWithSecrets(context, orbitId, CONNECTOR_ID, accountId, expectedRevision)
        check(!loaded.account.needsSignIn) {
            "${loaded.account.label} needs to be connected again in Orbit settings → Connectors"
        }
        val cfg = ServerConfig.fromAccount(loaded.account)
        if (!expectedFrom.isNullOrBlank()) {
            check(cfg.email.equals(expectedFrom, ignoreCase = true)) {
                "Sender address changed after the card was created; ask Orbit to request it again"
            }
        }
        val password = loaded.secret("password")
        val sockets = TrackedSockets()
        try {
            runCancellableIo(sockets) {
                val props = smtpProperties(cfg, sockets)
                val session = Session.getInstance(props)
                val mime = OrbitMailBox.mime(session, fakeMailAccount(cfg, loaded.account), composed)
                val proto = if (cfg.smtpSsl) "smtps" else "smtp"
                val transport = session.getTransport(proto)
                try {
                    sockets.checkActive()
                    transport.connect(cfg.smtpHost, cfg.smtpPort, cfg.username, password)
                    sockets.checkActive()
                    transport.sendMessage(mime, mime.allRecipients)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (sockets.cancelled.get()) throw CancellationException("Cancelled", e)
                    throw e
                } finally {
                    runCatching { transport.close() }
                }
            }
        } catch (e: AuthenticationFailedException) {
            if (sockets.cancelled.get()) throw CancellationException("Cancelled", e)
            OrbitServiceAccounts.markNeedsSignIn(context, orbitId, loaded.account.id, loaded.account.revision)
            throw OrbitServiceSignInNeeded(
                "${loaded.account.label} rejected SMTP authentication. Ask the user to reconnect it in Settings → Connectors."
            )
        }
        return cfg.email
    }
}
