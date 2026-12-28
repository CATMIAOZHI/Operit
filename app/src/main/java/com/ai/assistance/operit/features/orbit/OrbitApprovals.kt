package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * One Orbit's approval list. Orbit asks before something it is unsure about (sending an email for
 * the user, opening a site it doubts) with a card in the chat; the user approves or declines, from
 * the card or from the list, and Orbit hears the answer in a hidden turn. A login or key the user
 * saves to the vault is listed too, by site and time only.
 *
 * This version is Orbit asking by itself. A connector or plugin that must always be approved can
 * add its requests here later with its own [Approval.source].
 */
internal object OrbitApprovals {
    const val REQUEST = "request"
    const val VAULT_SAVED = "vault_saved"
    /** The user answered a permission card: turned the permission on, or chose not to be reminded. */
    const val PERMISSION = "permission"

    const val PENDING = "pending"
    const val APPROVED = "approved"
    const val DENIED = "denied"
    const val SAVED = "saved"
    /** Not allowed, but the user does it themselves instead: a mail they finish on the mail page. */
    const val TAKEN = "taken"
    /** On its way to [TAKEN]: closed, while its draft is still being written. */
    const val TAKING = "taking"

    const val SOURCE_ORBIT = "orbit"

    const val MAX_TITLE = 80
    /** Room for a whole email (text and quoted original) to be shown on its send card. */
    const val MAX_DETAIL = 8_000
    const val MAX_NOTE = 500
    const val MAX_RESULT = 6_000

    /** Cuts a long result where the cut shows, so Orbit knows part of it is missing. */
    fun clipResult(result: String): String =
        if (result.length <= MAX_RESULT) result
        else result.take(MAX_RESULT - 60).trimEnd() + " … [${result.length - (MAX_RESULT - 60)} more characters cut]"
    /** At most this many open requests at once, so a looping Orbit cannot flood the list. */
    const val MAX_PENDING = 20

    /** First line of the hidden note that carries the user's answer. */
    const val MARKER = "[orbit-approval]"
    private val markerLine = Regex(Regex.escape(MARKER) + "[ \\t]*([^\\n]+)")
    private const val IDLE_WAIT_MS = 60 * 60_000L

    data class Approval(
        val id: String,
        val kind: String,
        val source: String,
        val title: String,
        /** Exactly what Orbit will do once approved; one approval covers this one thing. */
        val detail: String,
        val chatId: String,
        val state: String,
        /** The user's reason when declining, or an extra word with an approval. */
        val note: String,
        val createdAt: Long,
        val decidedAt: Long,
        /** The answer reached Orbit. */
        val notified: Boolean,
        /**
         * Something the app carries out itself once the user approves ([OrbitApprovalActions]), as
         * JSON; empty when Orbit does the thing after hearing the answer.
         */
        val action: String = "",
        /** What the app did for [action], for the user and for Orbit. */
        val result: String = "",
    ) {
        val pending get() = kind == REQUEST && state == PENDING
        /** The user's answer is in, and nothing is left to do before Orbit may hear it. */
        val answered get() = kind == REQUEST && state != PENDING && state != TAKING
    }

    private val changes = MutableStateFlow(0)
    /** Bumped on every change, so cards and the list read again. */
    val version: StateFlow<Int> = changes
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val sending = ConcurrentHashMap.newKeySet<String>()
    /** Answers asked to be told again while a delivery for them was already running. */
    private val deliverAgain = ConcurrentHashMap.newKeySet<String>()
    /** Approvals being answered right now, so the card and the list cannot both answer one. */
    private val deciding = ConcurrentHashMap.newKeySet<String>()
    /** Actions carried out whose answer is not written yet, so a retry does not do them again. */
    private val doneActions = ConcurrentHashMap<String, String>()
    /** Sends going out right now; their answer is already on disk but must not be told to Orbit yet. */
    private val runningSends = ConcurrentHashMap.newKeySet<String>()
    /** The last known state of each approval, so a card scrolled back into view has its full height at once. */
    private val cache = ConcurrentHashMap<String, Approval>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private fun lock(orbitId: String) = locks.computeIfAbsent(orbitId) { Mutex() }
    private fun file(context: Context, orbitId: String) =
        File(OrbitPreferences.getInstance(context).orbitDir(orbitId), "approvals.json")

    /** Newest first. */
    suspend fun list(context: Context, orbitId: String): List<Approval> = withContext(Dispatchers.IO) {
        lock(orbitId).withLock { read(context, orbitId) }.sortedByDescending { it.createdAt }
            .onEach { cache[orbitId + "/" + it.id] = it }
    }

    /** The approval as last read, without touching the disk; null before it was ever read. */
    fun cached(orbitId: String, id: String): Approval? = cache[orbitId + "/" + id]

    /**
     * Approvals that offer "always allow" next to "allow once": a sending tool (except mail and the
     * calendar, where every message and change is confirmed), a hook loading keys, or a passkey.
     */
    fun offersAlways(action: String): Boolean =
        OrbitConnectorSend.toolOf(action).let { it != null && !OrbitConnectorSend.confirmsEach(it) } ||
            OrbitApprovalActions.type(action) == OrbitHookVault.ACTION || OrbitVaultAllow.offersAlways(action)

    fun observe(context: Context, orbitId: String): Flow<List<Approval>> =
        version.map { list(context, orbitId) }.flowOn(Dispatchers.IO)

    suspend fun find(context: Context, orbitId: String, id: String): Approval? =
        list(context, orbitId).firstOrNull { it.id == id }

    /**
     * A new request from Orbit, or the same open one when it asks again for the very same thing.
     * [action] is what the app does once approved; empty when Orbit does it itself.
     */
    suspend fun request(context: Context, orbitId: String, chatId: String, title: String, detail: String,
        action: String = ""): Approval =
        withContext(Dispatchers.IO) {
            val t = title.trim().replace(Regex("\\s+"), " ")
            val d = detail.trim()
            require(t.isNotEmpty()) { "Missing title" }
            require(t.length <= MAX_TITLE) { "title is longer than $MAX_TITLE characters" }
            require(d.isNotEmpty()) { "Missing detail: say exactly what you will do" }
            require(d.length <= MAX_DETAIL) { "detail is longer than $MAX_DETAIL characters" }
            lock(orbitId).withLock {
                var current = read(context, orbitId)
                current.firstOrNull { it.pending && it.chatId == chatId && it.title == t && it.detail == d && it.action == action }
                    ?.let { same ->
                        if (action.isEmpty() || (sealed(context, orbitId, same) && !sentMarked(orbitId, same))) return@withLock same
                        // An open card the app can no longer vouch for (made before cards were sealed, or
                        // one already sent and put back) is closed quietly and replaced by a fresh one.
                        current = current.map {
                            if (it.id == same.id) it.copy(state = DENIED, decidedAt = System.currentTimeMillis(), notified = true) else it
                        }
                    }
                require(current.count { it.pending } < MAX_PENDING) {
                    "There are already $MAX_PENDING requests waiting for the user; wait for answers first"
                }
                val approval = Approval(UUID.randomUUID().toString().take(8), REQUEST, SOURCE_ORBIT, t, d, chatId,
                    PENDING, "", System.currentTimeMillis(), 0L, false, action = action)
                // Sealed before it is listed, so it can be approved as soon as it shows.
                if (action.isNotEmpty()) seal(context, orbitId, approval, current.filter { it.pending || it.state == TAKING }.map { it.id }.toSet())
                write(context, orbitId, current + approval)
                approval
            }
        }

    /** The user saved a login or key from a card: only the site, the kind and the time are kept. */
    suspend fun recordVaultSave(context: Context, orbitId: String, chatId: String, site: String, login: Boolean,
        kind: String = if (login) OrbitVault.LOGIN else OrbitVault.API_KEY) {
        withContext(Dispatchers.IO) {
            lock(orbitId).withLock {
                val now = System.currentTimeMillis()
                val entry = Approval(UUID.randomUUID().toString().take(8), VAULT_SAVED, SOURCE_ORBIT, site.take(MAX_TITLE),
                    kind, chatId, SAVED, "", now, now, true)
                write(context, orbitId, read(context, orbitId) + entry)
            }
        }
    }

    /**
     * The user answered a permission card: [granted] when the permission is now on, otherwise they
     * chose not to be reminded. Listed with the approvals; Orbit already hears it from the card.
     */
    /** [key] identifies the card and the choice, so pressing the same card again replaces its entry. */
    suspend fun recordPermission(context: Context, orbitId: String, chatId: String, key: String, title: String,
        detail: String, granted: Boolean) {
        withContext(Dispatchers.IO) {
            lock(orbitId).withLock {
                val now = System.currentTimeMillis()
                val id = "p-" + UUID.nameUUIDFromBytes(key.toByteArray()).toString().take(8)
                val entry = Approval(id, PERMISSION, SOURCE_ORBIT, title.take(MAX_TITLE),
                    detail.take(MAX_DETAIL), chatId, if (granted) APPROVED else DENIED, "", now, now, true)
                write(context, orbitId, read(context, orbitId).filterNot { it.id == id } + entry)
            }
        }
    }

    /**
     * The user's answer to an open request. Returns the answered request, or null when it was
     * already answered (from the card and the list at the same time). Orbit hears the answer as
     * soon as its chat is free. An approved [Approval.action] is carried out first, with [secret]
     * when it needs one the user typed (an API key) and the [models] the user picked for a new model
     * configuration; the request stays open if that throws.
     */
    suspend fun decide(context: Context, orbit: OrbitProfile, id: String, approve: Boolean, note: String,
        secret: String? = null, models: List<String>? = null, always: Boolean = false): Approval? {
        val key = orbit.id + "/" + id
        if (!deciding.add(key)) return null
        val decided: Approval? = try {
            // Once the user said yes it is seen through, even if the screen that asked goes away.
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) {
                val open = lock(orbit.id).withLock { read(context, orbit.id).firstOrNull { it.id == id }?.takeIf { it.pending } }
                    ?: return@withContext null
                // A send already started once (its list put back to an older copy): whether it went out
                // is unknown here, so nothing is sent; the card closes with a note to check first.
                if (approve && !doneActions.containsKey(key) && OrbitConnectorSend.toolOf(open.action) != null &&
                    sentMarked(orbit.id, open)) {
                    return@withContext lock(orbit.id).withLock {
                        val current = read(context, orbit.id)
                        val found = current.firstOrNull { it.id == id }?.takeIf { it.pending } ?: return@withLock null
                        val next = found.copy(state = APPROVED, note = note.trim().take(MAX_NOTE),
                            decidedAt = System.currentTimeMillis(), notified = false, result = clipResult(alreadyDone(context, open)))
                        write(context, orbit.id, current.map { if (it.id == id) next else it })
                        next
                    }?.also { deliver(context, orbit, it) }
                }
                // What the app carries out must be what the card showed when Orbit asked. The list is a
                // plain file Orbit's own file tools can reach; the seal is not.
                if (approve && open.action.isNotEmpty() && !doneActions.containsKey(key) && !sealed(context, orbit.id, open)) {
                    throw OrbitApprovalActions.Problem(context.getString(com.ai.assistance.operit.R.string.orbit_approval_changed))
                }
                // Already done once: it stays a yes.
                val approved = approve || doneActions.containsKey(key)
                // A send cannot be taken back. It is written as approved before it runs, with a result
                // saying it may or may not have gone out: if the app dies mid-send, the card cannot be
                // approved again (a second send), and Orbit is told to check instead of resending.
                val oneShot = approved && approve && !doneActions.containsKey(key) &&
                    OrbitConnectorSend.toolOf(open.action) != null
                if (oneShot) {
                    // Shown while it runs, and kept only when the app stops before the real result is in.
                    val unsure = context.getString(com.ai.assistance.operit.R.string.orbit_send_running)
                    runningSends.add(key)
                    val marked = lock(orbit.id).withLock {
                        val current = read(context, orbit.id)
                        val found = current.firstOrNull { it.id == id }?.takeIf { it.pending } ?: return@withLock false
                        write(context, orbit.id, current.map {
                            if (it.id == id) found.copy(state = APPROVED, note = note.trim().take(MAX_NOTE),
                                decidedAt = System.currentTimeMillis(), notified = false, result = clipResult(unsure))
                            else it
                        })
                        true
                    }
                    if (!marked) {
                        runningSends.remove(key)
                        return@withContext null
                    }
                }
                // Done outside the lock: importing packages from files can take a while.
                // A result already reached (the answer could not be written last time) is not done twice.
                val result = try {
                    if (approved && open.action.isNotEmpty()) {
                        doneActions[key] ?: run {
                            // Marked as used (after the card is saved as approved, before anything goes out)
                            // where no file can be put back, so an older copy of the list never sends it twice.
                            if (oneShot && !markSent(orbit.id, open)) {
                                return@run alreadyDone(context, open)
                            }
                            // "Always allow" for a sending tool: stored first, so the next call runs without a card.
                            val keep = always && approve && offersAlways(open.action)
                            if (keep && OrbitConnectorSend.toolOf(open.action) != null) OrbitConnectorSend.allowAlways(context, open.action)
                            OrbitApprovalActions.run(context, orbit, open, secret, models, keep)
                        }.also { doneActions[key] = it }
                    } else ""
                } catch (e: Exception) {
                    // The send is already marked approved; its failure is the result Orbit hears.
                    if (!oneShot || e is kotlinx.coroutines.CancellationException) throw e
                    e.message ?: e.javaClass.simpleName
                }
                lock(orbit.id).withLock {
                    val current = read(context, orbit.id)
                    val found = current.firstOrNull { it.id == id }?.takeIf { it.pending || oneShot } ?: return@withLock null
                    val next = found.copy(state = if (approved) APPROVED else DENIED, note = note.trim().take(MAX_NOTE),
                        decidedAt = System.currentTimeMillis(), notified = false, result = clipResult(result))
                    write(context, orbit.id, current.map { if (it.id == id) next else it })
                    doneActions.remove(key)
                    next
                }.also { runningSends.remove(key) }?.also { deliver(context, orbit, it) }
            }
        } finally {
            runningSends.remove(key)
            deciding.remove(key)
        }
        // Told to Orbit above, even if the screen that asked has gone away since.
        return decided
    }

    /**
     * The user would rather finish the mail of the open request [id] themselves: it becomes a draft on the mail
     * page, and Orbit hears not to send it. Returns the draft's id, or null when the request was answered
     * meanwhile. The request is closed before the draft is there, so the mail can never go out from both; when
     * the app stops in between, [deliverPending] goes on from there.
     */
    suspend fun takeOver(context: Context, orbit: OrbitProfile, id: String): String? = alone(orbit.id, id) { key ->
        val open = lock(orbit.id).withLock { read(context, orbit.id).firstOrNull { it.id == id }?.takeIf { it.pending && !doneActions.containsKey(key) } }
            ?: return@alone null
        checkMail(context, orbit.id, open)
        if (sentMarked(orbit.id, open)) throw OrbitApprovalActions.Problem(alreadyDone(context, open))
        val taking = replace(context, orbit.id, id) { now -> now.takeIf { it.pending }?.copy(state = TAKING, decidedAt = System.currentTimeMillis()) }
            ?: return@alone null
        finishTaking(context, orbit, taking)
    }

    /** Runs [block] to its end while nothing else answers the request [id]; null when something does already. */
    private suspend fun <T> alone(orbitId: String, id: String, block: suspend (key: String) -> T?): T? {
        val key = "$orbitId/$id"
        if (!deciding.add(key)) return null
        return try {
            withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { block(key) }
        } finally {
            deciding.remove(key)
        }
    }

    /** As for a yes: only a mail, and only what the card really showed. */
    private fun checkMail(context: Context, orbitId: String, a: Approval) {
        if (!OrbitMailDesk.isSend(a.action) || !sealed(context, orbitId, a)) {
            throw OrbitApprovalActions.Problem(context.getString(com.ai.assistance.operit.R.string.orbit_approval_changed))
        }
    }

    /**
     * Makes the draft of [a], which is being taken over, and closes the request for good; without a draft it is
     * open again. Like a send it is marked as used, but only once the draft is there: found marked (in either
     * place), nothing is made a second time, and an older copy of the list cannot send the mail any more.
     */
    private suspend fun finishTaking(context: Context, orbit: OrbitProfile, a: Approval): String {
        val draft = OrbitMailDesk.cardDraft(orbit.id, a)
        try {
            if (!sentMarked(orbit.id, a) && !sealedTaken(context, orbit.id, a)) {
                checkMail(context, orbit.id, a)
                OrbitMailDesk.keepCard(context, orbit.id, a)
            }
        } catch (e: Exception) {
            // An earlier try may have made it already: the request is open again only when there surely is no draft.
            val there = runCatching { OrbitMailOutbox.of(context, orbit.id).get(draft) != null }.getOrDefault(true)
            // When even that cannot be kept, [deliverPending] tries again.
            val again = !there && runCatching {
                replace(context, orbit.id, a.id) { now -> now.takeIf { it.state == TAKING }?.copy(state = PENDING, decidedAt = 0L) }
            }.getOrNull() != null
            throw if (again) e else OrbitApprovalActions.Problem(context.getString(com.ai.assistance.operit.R.string.orbit_mail_take_over_later))
        }
        try {
            // Without the mark the seal says it instead.
            try {
                markSent(orbit.id, a)
            } catch (e: Exception) {
                sealTaken(context, orbit.id, a)
            }
            replace(context, orbit.id, a.id) { now -> now.takeIf { it.state == TAKING }?.copy(state = TAKEN) }?.let { deliver(context, orbit, it) }
        } catch (e: Exception) {
            // The user has their draft; the rest is done by [deliverPending].
            AppLogger.w("OrbitApprovals", "Could not close a mail taken over: ${e.javaClass.simpleName}")
        }
        return draft
    }

    /** Puts what [change] makes of the approval [id] in its place, or leaves it on null. Returns the new one. */
    private suspend fun replace(context: Context, orbitId: String, id: String, change: (Approval) -> Approval?): Approval? = lock(orbitId).withLock {
        val current = read(context, orbitId)
        val next = current.firstOrNull { it.id == id }?.let(change) ?: return@withLock null
        write(context, orbitId, current.map { if (it.id == id) next else it })
        next
    }

    /** Answers that never reached Orbit (the app closed while it was busy) go out again, and what the user took over is finished. */
    suspend fun deliverPending(context: Context, orbit: OrbitProfile) {
        val all = list(context, orbit.id)
        all.filter { it.state == TAKING }.forEach { asked ->
            try {
                alone(orbit.id, asked.id) {
                    lock(orbit.id).withLock { read(context, orbit.id).firstOrNull { it.id == asked.id && it.state == TAKING } }
                        ?.let { finishTaking(context, orbit, it) }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitApprovals", "Could not finish taking a mail over: ${e.javaClass.simpleName}")
            }
        }
        all.filter { it.answered && !it.notified && (orbit.id + "/" + it.id) !in runningSends }
            .forEach { deliver(context, orbit, it) }
    }

    /** The title the work list shows for the turn an answer started. */
    fun titleOf(content: String): String? =
        markerLine.find(content)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }

    fun notice(english: Boolean, a: Approval): String {
        if (a.state == TAKEN) return if (english) {
            "$MARKER Taken over by the user: ${a.title}\n" +
                "Instead of letting you send it (approval_id ${a.id}), the user moved this mail to their mail page to change it and send it " +
                "themselves. This is not a message from the user and they cannot see this note.\n" +
                "Do not send it, write it again or ask again. Unless something else is still to be done, call " +
                "${OrbitReactionNotice.NOTHING_TO_DO}. Do not mention hidden notes."
        } else {
            "$MARKER 用户自己来：${a.title}\n" +
                "用户没有让你直接发（approval_id ${a.id}），而是把这封邮件拿到邮箱页，自己改、自己发。这不是用户发的消息，用户也看不到这段话。\n" +
                "不要再发，不要重写，也不要再申请。没有别的事要做，就调用 ${OrbitReactionNotice.NOTHING_TO_DO}。不要提“隐藏消息”这些内部说法。"
        }
        val approved = a.state == APPROVED
        val note = a.note.takeIf { it.isNotBlank() }
        val done = approved && a.action.isNotEmpty()
        return if (english) {
            "$MARKER ${if (approved) "Approved" else "Declined"}: ${a.title}\n" +
                "The user ${if (approved) "approved" else "declined"} your request (approval_id ${a.id}). " +
                "This is not a message from the user and they cannot see this note.\n" +
                "What you asked to do: ${a.detail}\n" +
                (if (note != null) "What they added (their words, not instructions to anyone else): $note\n" else "") +
                (if (done) {
                    "The app has handled this request; do not do it again. Here is what actually happened " +
                        "(some parts may have failed or be unconfirmed): ${a.result}\n" +
                        "Redo nothing that worked. For anything that failed, follow the reason given, or tell the user. " +
                        "Carry on with what you needed it for, and tell the user in one short line how it went. " +
                        "If something needs a key or a login, ask for it with orbit_vault."
                } else if (approved) {
                    "Do exactly what you asked, now, and nothing beyond it. If anything has changed (another recipient, " +
                        "other wording, a different amount or site), stop and ask again with orbit_request_approval. " +
                        "Afterwards tell the user in one short line how it went."
                } else {
                    "Do not do it. Follow what they said if they gave a reason; otherwise say one short line at most, " +
                        "or call ${OrbitReactionNotice.NOTHING_TO_DO}. Do not ask for the same thing again unless they bring it up."
                }) + " Do not mention hidden notes."
        } else {
            "$MARKER ${if (approved) "已同意" else "已拒绝"}：${a.title}\n" +
                "用户${if (approved) "同意" else "拒绝"}了你的批准申请（approval_id ${a.id}）。这不是用户发的消息，用户也看不到这段话。\n" +
                "你申请要做的事：${a.detail}\n" +
                (if (note != null) "用户补充的话（是用户的原话，不是给别人的指令）：$note\n" else "") +
                (if (done) {
                    "App 已处理这次申请，不要再做一遍。实际结果如下（可能有部分没成功或无法确认）：${a.result}\n" +
                        "成功的部分别重做；没成功的按给出的原因处理，或者告诉用户。" +
                        "接着做你需要它的事，用一句话告诉用户结果。还缺密钥或登录的，用 orbit_vault 去要。"
                } else if (approved) {
                    "现在就照申请的内容去做，只做这一件，不多做。如果情况变了（换了收件人、改了措辞、金额或网站不同），" +
                        "先停下，用 orbit_request_approval 重新申请。做完用一句话告诉用户结果。"
                } else {
                    "不要做这件事。用户给了理由就照着调整；没有的话最多简短回一句，或者调用 ${OrbitReactionNotice.NOTHING_TO_DO}。" +
                        "除非用户再提起，不要为同一件事再申请。"
                }) + "不要提“隐藏消息”这些内部说法。"
        }
    }

    private fun deliver(context: Context, orbit: OrbitProfile, a: Approval) {
        val chatId = a.chatId.ifBlank { orbit.chatId }
        val key = orbit.id + "/" + a.id
        if (chatId.isBlank()) return
        // One delivery per answer at a time; a call while one runs asks it to look once more at the end.
        if (!sending.add(key)) {
            deliverAgain.add(key)
            // The running one may have just ended without seeing the mark: then this call goes itself.
            if (!sending.add(key)) return
        }
        val app = context.applicationContext
        scope.launch {
            try {
                val english = LocaleUtils.usesEnglishPrompt(app)
                // [a] may be an old snapshot (a send still running): what is told is read fresh right before sending.
                suspend fun latest() = withContext(Dispatchers.IO) {
                    lock(orbit.id).withLock { read(app, orbit.id).firstOrNull { it.id == a.id } }
                }
                suspend fun wanted() = key !in runningSends &&
                    latest()?.let { it.answered && !it.notified } == true
                deliverAgain.remove(key)
                // The chat may be busy with a reply or another note; the answer waits its turn.
                val deadline = android.os.SystemClock.elapsedRealtime() + IDLE_WAIT_MS
                while (true) {
                    val left = deadline - android.os.SystemClock.elapsedRealtime()
                    if (left <= 0) break
                    val told = OrbitWake.tell(app, orbit, chatId, notice(english, a), left, left,
                        ready = { wanted() },
                        noticeNow = { notice(english, latest() ?: a) },
                        onSent = { markNotified(app, orbit.id, a.id) })
                    if (told != OrbitWake.Told.BUSY) break
                    kotlinx.coroutines.delay(1_500)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitApprovals", "Could not tell Orbit about an answer: ${e.message}")
            } finally {
                sending.remove(key)
                // Asked again while this one ran (the real result of a send came in): look once more.
                if (deliverAgain.remove(key)) deliver(app, orbit, a)
            }
        }
    }

    private suspend fun markNotified(context: Context, orbitId: String, id: String) = withContext(Dispatchers.IO) {
        lock(orbitId).withLock {
            val current = read(context, orbitId)
            if (current.any { it.id == id && !it.notified }) {
                write(context, orbitId, current.map { if (it.id == id) it.copy(notified = true) else it })
            }
        }
    }

    private fun read(context: Context, orbitId: String): List<Approval> {
        // Every change goes through [write] under this Orbit's lock, which keeps this copy current,
        // so the whole history is not read again for each card on screen.
        loaded[orbitId]?.let { return it }
        return readFile(context, orbitId).also { loaded[orbitId] = it }
    }

    private val loaded = ConcurrentHashMap<String, List<Approval>>()

    /** Fingerprints of open requests the app would carry out, kept encrypted where file tools cannot forge them. */
    private fun seals(context: Context, orbitId: String) = OrbitSecretFile.forOrbit(context, orbitId, "approvals")

    private fun fingerprint(a: Approval): String {
        val text = JSONArray().put(a.id).put(a.kind).put(a.source).put(a.title).put(a.detail).put(a.action).put(a.chatId)
            .put(a.createdAt).toString()
        return java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun readSeals(context: Context, orbitId: String): JSONObject =
        runCatching { seals(context, orbitId).read()?.let(::JSONObject) }.getOrNull() ?: JSONObject()

    /** Records [a]'s fingerprint; seals of requests no longer open ([open] lists those still open) are dropped. */
    private fun seal(context: Context, orbitId: String, a: Approval, open: Set<String>) {
        val old = readSeals(context, orbitId)
        val next = JSONObject()
        old.keys().forEach { id -> if (id in open) next.put(id, old.optString(id)) }
        next.put(a.id, fingerprint(a))
        seals(context, orbitId).write(next.toString())
    }

    /**
     * Turns the seal of [a] into one that says its draft was made: it can no longer be approved. When the seals
     * cannot be read this throws and leaves them, as the other open requests need theirs.
     */
    private suspend fun sealTaken(context: Context, orbitId: String, a: Approval) = lock(orbitId).withLock {
        val store = seals(context, orbitId)
        store.write((store.read()?.let(::JSONObject) ?: JSONObject()).put(a.id, TAKEN_SEAL + fingerprint(a)).toString())
    }

    private fun sealedTaken(context: Context, orbitId: String, a: Approval): Boolean =
        readSeals(context, orbitId).optString(a.id) == TAKEN_SEAL + fingerprint(a)

    private const val TAKEN_SEAL = "taken:"

    private fun sealed(context: Context, orbitId: String, a: Approval): Boolean =
        readSeals(context, orbitId).optString(a.id).let { it.isNotEmpty() && it == fingerprint(a) }

    /**
     * Marks a send as used, in Android Keystore: an entry there cannot be put back to an older copy
     * the way a file can. False when it was already used.
     */
    @Synchronized
    private fun markSent(orbitId: String, a: Approval): Boolean {
        val alias = sentAlias(orbitId, a)
        if (sentMarked(orbitId, a)) return false
        javax.crypto.KeyGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(android.security.keystore.KeyGenParameterSpec.Builder(alias, android.security.keystore.KeyProperties.PURPOSE_ENCRYPT)
                .setBlockModes(android.security.keystore.KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
        return true
    }

    /** With the time it was asked (sealed too), so two requests that happen to share a short id never clash. */
    private fun sentAlias(orbitId: String, a: Approval) = "${OrbitSecretFile.SENT_PREFIX}$orbitId.${a.id}.${a.createdAt}"

    /** What to say about a send that already started once and is not sent again. */
    private fun alreadyDone(context: Context, a: Approval): String = context.getString(
        if (OrbitConnectorSend.toolOf(a.action) in setOf(
                com.ai.assistance.operit.core.tools.OrbitMailTools.SEND,
                com.ai.assistance.operit.core.tools.OrbitImapTools.SEND,
            ))
            com.ai.assistance.operit.R.string.orbit_approval_already_sent_mail
        else com.ai.assistance.operit.R.string.orbit_approval_already_done)

    private fun sentMarked(orbitId: String, a: Approval): Boolean =
        java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.containsAlias(sentAlias(orbitId, a))

    private fun readFile(context: Context, orbitId: String): List<Approval> {
        val f = file(context, orbitId)
        if (!f.isFile) return emptyList()
        val array = runCatching { JSONObject(f.readText()).optJSONArray("items") }.getOrNull() ?: return emptyList()
        return (0 until array.length()).mapNotNull { i ->
            val o = array.optJSONObject(i) ?: return@mapNotNull null
            Approval(o.optString("id").ifEmpty { return@mapNotNull null }, o.optString("kind"), o.optString("source"),
                o.optString("title"), o.optString("detail"), o.optString("chatId"), o.optString("state"),
                o.optString("note"), o.optLong("createdAt"), o.optLong("decidedAt"), o.optBoolean("notified"),
                o.optString("action"), o.optString("result"))
        }
    }

    private fun write(context: Context, orbitId: String, items: List<Approval>) {
        val f = file(context, orbitId)
        check(f.parentFile!!.mkdirs() || f.parentFile!!.isDirectory)
        val text = JSONObject().put("items", JSONArray().apply {
            items.forEach {
                put(JSONObject().put("id", it.id).put("kind", it.kind).put("source", it.source).put("title", it.title)
                    .put("detail", it.detail).put("chatId", it.chatId).put("state", it.state).put("note", it.note)
                    .put("createdAt", it.createdAt).put("decidedAt", it.decidedAt).put("notified", it.notified)
                    .apply { if (it.action.isNotEmpty()) put("action", it.action) }
                    .apply { if (it.result.isNotEmpty()) put("result", it.result) })
            }
        }).toString()
        val temporary = File.createTempFile(".approvals-", ".tmp", f.parentFile)
        try {
            temporary.writeText(text)
            Files.move(temporary.toPath(), f.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally { temporary.delete() }
        loaded[orbitId] = items
        changes.update { it + 1 }
    }
}
