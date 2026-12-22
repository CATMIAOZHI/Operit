package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.features.orbit.OrbitBrowserWatch
import com.ai.assistance.operit.features.orbit.credentials.OrbitCredentialCaller
import com.ai.assistance.operit.features.orbit.credentials.OrbitPagePasskeys
import com.ai.assistance.operit.features.orbit.credentials.OrbitPagePasskeys.Answer
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/*
 * A page's passkey requests (navigator.credentials) go to Orbit's vault first, on both engines; what
 * is not for it goes on to the engine's own passkeys, as if this were not here.
 */

private const val PASSKEYS_TAG = "BrowserPasskeys"
private const val PASSKEYS_CHANNEL = "__orbitPasskeys"
/** Requests one tab may have open at once; a page asks one at a time. */
private const val MAX_OPEN_REQUESTS = 4
/** The page's script checks this too, and says so in place of sending more. */
private const val MAX_REQUEST_CHARS = 200_000
/** The page stops waiting after this, whatever became of its request. */
private const val PAGE_TIMEOUT_MS = 10 * 60_000
private val passkeyScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

/** Who answers a request: the user on a sheet, Orbit's own permissions, or nobody (the tab is out of sight). */
private enum class PasskeyRoute { USER, ORBIT, NOBODY }

/** Main thread, right after the tab is made and before it loads anything. */
internal fun StandardBrowserSessionTools.attachPasskeysOnMain(session: BrowserToolSession) {
    runCatching {
        /** Open requests by the page's id for them. Main thread. */
        val open = HashMap<String, Job>()
        val listening = session.page.addMessageListener(PASSKEYS_CHANNEL) { message, isMainFrame, source, reply ->
            // Frames keep the engine's own passkeys: their site must first be let in by the page around them.
            if (!isMainFrame || message.length > MAX_REQUEST_CHARS) return@addMessageListener
            // Two short lines, the page's id and what it wants, then the request. Only those are read
            // here; the request, which can be long, is parsed off the main thread once it has a place.
            val idEnd = message.indexOf('\n').takeIf { it in 1..64 } ?: return@addMessageListener
            val opEnd = message.indexOf('\n', idEnd + 1).takeIf { it in idEnd + 2..idEnd + 17 } ?: return@addMessageListener
            val id = message.substring(0, idEnd)
            val op = message.substring(idEnd + 1, opEnd)
            if (op == "cancel") {
                open.remove(id)?.cancel()
                return@addMessageListener
            }
            if (id in open) return@addMessageListener
            fun send(answer: JSONObject) = reply.postMessage(answer.put("id", id).toString())
            val page = OrbitPagePasskeys.pageOf(source)?.takeUnless { session.hasSslError }
            // Decided as the request comes in: control may change hands while it is answered.
            val route = passkeyRoute(session)
            if (page == null || open.size >= MAX_OPEN_REQUESTS) {
                return@addMessageListener send(if (route == PasskeyRoute.USER) JSONObject().put("elsewhere", true) else refusal(notAllowed))
            }
            val samePage = siteQuestionStillWanted(session)
            val task = session.browserTaskId
            // The page is the same and still in the same hands; a tab of Orbit's, also still its current one.
            val stillWanted = {
                samePage() && (task == null || route == PasskeyRoute.NOBODY || taskHands(task, session.id) == route)
            }
            val job = passkeyScope.launch {
                val answer = try {
                    answerPasskeyRequest(session, op, message.substring(opEnd + 1), page, route, stillWanted)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(PASSKEYS_TAG, "A page's passkey request failed: ${e.javaClass.simpleName}")
                    refusal(Answer.Refused("UnknownError", "The passkey request failed."))
                }
                // Signed, but the page changed hands meanwhile: it does not get the sign-in.
                withContext(Dispatchers.Main) { send(if (answer.has("credential") && !stillWanted()) refusal(notAllowed) else answer) }
            }
            open[id] = job
            job.invokeOnCompletion { StandardBrowserSessionTools.mainHandler.post { open.remove(id, job) } }
        }
        if (listening) session.page.addDocumentStartScript(PASSKEYS_SCRIPT)
    }.onFailure { AppLogger.w(PASSKEYS_TAG, "Passkeys from the vault are off in a tab: ${it.message}") }
}

private val notAllowed = Answer.Refused("NotAllowedError", "The operation either timed out or was not allowed.")

/**
 * Who has tab [sessionId] of [task] in hand: Orbit only while it works there and on its current tab (another
 * one must not take a sign-in meant for this), not once it stopped or the user is taking over.
 */
private fun taskHands(task: String, sessionId: String): PasskeyRoute {
    val work = OrbitBrowserWatch.works.value[task] ?: return PasskeyRoute.NOBODY
    return when {
        work.stopping -> PasskeyRoute.NOBODY
        work.control == OrbitBrowserWatch.Control.USER -> PasskeyRoute.USER
        work.control == OrbitBrowserWatch.Control.NONE && !work.finished &&
            StandardBrowserSessionTools.lastActiveByTask[task] == sessionId -> PasskeyRoute.ORBIT
        else -> PasskeyRoute.NOBODY
    }
}

/** Main thread. */
private fun passkeyRoute(session: BrowserToolSession): PasskeyRoute {
    session.browserTaskId?.let { taskHands(it, session.id) }?.let { if (it != PasskeyRoute.USER) return it }
    val inFront = StandardBrowserSessionTools.browserHost?.isExpanded() == true && StandardBrowserSessionTools.activeSessionId == session.id
    return if (inFront) PasskeyRoute.USER else PasskeyRoute.NOBODY
}

private suspend fun StandardBrowserSessionTools.answerPasskeyRequest(
    session: BrowserToolSession,
    op: String,
    body: String,
    page: OrbitPagePasskeys.Page,
    route: PasskeyRoute,
    stillWanted: () -> Boolean,
): JSONObject {
    val app = context.applicationContext
    val task = session.browserTaskId
    // A task's page belongs to its own Orbit; the user's own tabs use the one in use.
    val orbit = if (task == null) OrbitCredentialCaller.orbit(app) else {
        val orbitId = OrbitBrowserWatch.works.value[task]?.takeUnless { it.stopping }?.orbitId
        OrbitPreferences.getInstance(app).current().orbits.firstOrNull { it.id == orbitId && !it.deleting }
    }
    if (op == "available") {
        return JSONObject().put("ok", orbit != null && (route == PasskeyRoute.ORBIT || OrbitPagePasskeys.userCanBeChecked(app)))
    }
    val create = op == "create"
    // Empty when the page's script found it too long to send.
    val request = body.takeIf { runCatching { JSONObject(it) }.isSuccess }
    if (request == null || !create && op != "get") {
        if (route == PasskeyRoute.USER) return JSONObject().put("elsewhere", true)
        if (stillWanted()) session.passkeyNote = "${page.host} sent a passkey request that is too long or cannot be read; refused"
        return refusal(notAllowed)
    }
    val answer = when (route) {
        PasskeyRoute.USER ->
            if (orbit == null) Answer.Elsewhere else OrbitPagePasskeys.forUser(app, orbit, page, request, create, stillWanted)
        PasskeyRoute.ORBIT ->
            if (orbit == null || task == null) notAllowed else {
                val subagent = CollaborationCoordinator.getInstance(app).isAgent(task)
                val result = OrbitPagePasskeys.forOrbit(app, orbit, task, page, request, create, subagent, stillWanted)
                // Told with the page's state, unless the page already went on to another.
                if (stillWanted()) session.passkeyNote = result.note
                result.answer
            }
        PasskeyRoute.NOBODY -> {
            if (stillWanted()) session.passkeyNote = "${page.host} asked for a passkey while neither you nor the user was using this tab; " +
                "refused. With this tab as your current one, press its passkey button again if it is still needed"
            notAllowed
        }
    }
    return when (answer) {
        is Answer.Done -> JSONObject().put("credential", JSONObject(answer.credential))
        Answer.Elsewhere -> JSONObject().put("elsewhere", true)
        is Answer.Refused -> refusal(answer)
    }
}

private fun refusal(answer: Answer.Refused): JSONObject =
    JSONObject().put("error", answer.name).put("message", answer.message)

/**
 * Puts Orbit's vault in front of the page's own navigator.credentials. It only carries requests: who
 * asks is told by the engine and what may be used is decided in the app, so a page gains nothing by
 * changing it. Sign-ins offered in a text box's suggestions (`conditional`) stay the engine's.
 */
private val PASSKEYS_SCRIPT = """
(function () {
    'use strict';
    if (window.top !== window || location.protocol !== 'https:') return;
    var channel = window.$PASSKEYS_CHANNEL, Container = window.CredentialsContainer, Key = window.PublicKeyCredential;
    if (!channel || !Container || !Key || !navigator.credentials || window.__orbitPasskeysReady) return;
    Object.defineProperty(window, '__orbitPasskeysReady', { value: true });
    var nativeGet = Container.prototype.get, nativeCreate = Container.prototype.create;
    var nativeAvailable = Key.isUserVerifyingPlatformAuthenticatorAvailable;
    var waiting = new Map(), tag = Math.random().toString(36).slice(2, 12), count = 0;

    function encode(value) {
        var bytes = ArrayBuffer.isView(value)
            ? new Uint8Array(value.buffer, value.byteOffset, value.byteLength) : new Uint8Array(value);
        var text = '';
        for (var i = 0; i < bytes.length; i++) text += String.fromCharCode(bytes[i]);
        return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
    }
    function decode(value) {
        var text = atob(value.replace(/-/g, '+').replace(/_/g, '/')), bytes = new Uint8Array(text.length);
        for (var i = 0; i < text.length; i++) bytes[i] = text.charCodeAt(i);
        return bytes.buffer;
    }
    function ids(list) {
        return Array.from(list || []).map(function (item) { return { type: 'public-key', id: encode(item.id) }; });
    }
    function ask(op, request, signal) {
        return new Promise(function (resolve, reject) {
            var id = tag + '-' + (++count), timer = 0;
            function send(what, body) { channel.postMessage(id + '\n' + what + '\n' + body); }
            // Nothing of a request stays behind, however it ends. False when it already ended.
            function end() {
                if (!waiting.delete(id)) return false;
                clearTimeout(timer);
                if (signal) signal.removeEventListener('abort', stop);
                return true;
            }
            function drop(error) {
                if (!end()) return;
                try { send('cancel', ''); } catch (e) { }
                reject(error);
            }
            function stop() {
                drop(signal.reason || new DOMException('The operation was aborted.', 'AbortError'));
            }
            if (signal) {
                if (signal.aborted) { reject(signal.reason || new DOMException('The operation was aborted.', 'AbortError')); return; }
                signal.addEventListener('abort', stop, { once: true });
            }
            waiting.set(id, function (answer) {
                if (end()) resolve(answer);
            });
            timer = setTimeout(function () {
                drop(new DOMException('The operation either timed out or was not allowed.', 'NotAllowedError'));
            }, $PAGE_TIMEOUT_MS);
            try {
                var body = request ? JSON.stringify(request) : '';
                // Too long for the app: it is told so without the request, and says who answers it.
                send(op, body.length > $MAX_REQUEST_CHARS - 200 ? '' : body);
            } catch (e) {
                if (end()) resolve({ elsewhere: true });
            }
        });
    }
    channel.addEventListener('message', function (event) {
        var answer;
        try { answer = JSON.parse(event.data); } catch (e) { return; }
        var done = answer && waiting.get(answer.id);
        if (done) done(answer);
    });
    function shaped(type, fields) {
        var object = Object.create(type ? type.prototype : Object.prototype);
        Object.keys(fields).forEach(function (name) {
            Object.defineProperty(object, name, { value: fields[name], enumerable: typeof fields[name] !== 'function' });
        });
        return object;
    }
    function credential(json) {
        var r = json.response, response;
        if (r.attestationObject) {
            response = shaped(window.AuthenticatorAttestationResponse, {
                clientDataJSON: decode(r.clientDataJSON),
                attestationObject: decode(r.attestationObject),
                getAuthenticatorData: function () { return decode(r.authenticatorData); },
                getPublicKey: function () { return decode(r.publicKey); },
                getPublicKeyAlgorithm: function () { return r.publicKeyAlgorithm; },
                getTransports: function () { return r.transports.slice(); }
            });
        } else {
            response = shaped(window.AuthenticatorAssertionResponse, {
                clientDataJSON: decode(r.clientDataJSON),
                authenticatorData: decode(r.authenticatorData),
                signature: decode(r.signature),
                userHandle: r.userHandle ? decode(r.userHandle) : null
            });
        }
        return shaped(Key, {
            id: json.id, rawId: decode(json.rawId), type: json.type,
            authenticatorAttachment: json.authenticatorAttachment, response: response,
            getClientExtensionResults: function () { return JSON.parse(JSON.stringify(json.clientExtensionResults)); },
            toJSON: function () { return JSON.parse(JSON.stringify(json)); }
        });
    }
    function handled(options) {
        var mediation = options && options.mediation;
        return !!(options && options.publicKey && (!mediation || mediation === 'optional' || mediation === 'required'));
    }
    function run(op, request, signal, native) {
        return ask(op, request, signal).then(function (answer) {
            if (answer.credential) return credential(answer.credential);
            if (answer.error) throw new DOMException(answer.message || '', answer.error);
            return native();
        });
    }
    function replace(owner, name, method) {
        Object.defineProperty(owner, name, { value: method, writable: true, enumerable: true, configurable: true });
    }
    replace(Container.prototype, 'get', function get(options) {
        var self = this, args = arguments, request;
        function native() { return nativeGet.apply(self, args); }
        if (!handled(options)) return native();
        try {
            var asked = options.publicKey;
            request = { challenge: encode(asked.challenge), allowCredentials: ids(asked.allowCredentials) };
            if (asked.rpId) request.rpId = String(asked.rpId);
            if (asked.userVerification) request.userVerification = String(asked.userVerification);
        } catch (e) { return native(); }
        return run('get', request, options.signal, native);
    });
    replace(Container.prototype, 'create', function create(options) {
        var self = this, args = arguments, request;
        function native() { return nativeCreate.apply(self, args); }
        if (!handled(options)) return native();
        try {
            var asked = options.publicKey, choice = asked.authenticatorSelection || {};
            request = {
                challenge: encode(asked.challenge),
                rp: { name: String(asked.rp.name || '') },
                user: { id: encode(asked.user.id), name: String(asked.user.name || ''), displayName: String(asked.user.displayName || '') },
                pubKeyCredParams: Array.from(asked.pubKeyCredParams).map(function (p) { return { type: 'public-key', alg: Number(p.alg) }; }),
                excludeCredentials: ids(asked.excludeCredentials),
                authenticatorSelection: choice.authenticatorAttachment
                    ? { authenticatorAttachment: String(choice.authenticatorAttachment) } : {}
            };
            if (asked.rp.id) request.rp.id = String(asked.rp.id);
        } catch (e) { return native(); }
        return run('create', request, options.signal, native);
    });
    replace(Key, 'isUserVerifyingPlatformAuthenticatorAvailable', function isUserVerifyingPlatformAuthenticatorAvailable() {
        return ask('available').then(function (answer) {
            return answer.ok === true || (nativeAvailable ? nativeAvailable.call(Key) : false);
        });
    });
})();
""".trimIndent()
