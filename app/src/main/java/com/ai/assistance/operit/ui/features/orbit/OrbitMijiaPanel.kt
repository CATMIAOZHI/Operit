package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitMijiaBox
import com.ai.assistance.operit.features.orbit.OrbitMijiaHome
import com.ai.assistance.operit.features.orbit.OrbitMijiaRouter
import com.ai.assistance.operit.features.orbit.OrbitMijiaSpec
import com.ai.assistance.operit.features.orbit.OrbitServiceAccount
import com.ai.assistance.operit.features.orbit.OrbitServiceSignInNeeded
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.LocaleUtils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.io.IOException
import java.lang.ref.SoftReference

/**
 * What the Mi Home page shows of one account and does with it. A change shows at once and is taken
 * back when the device refuses it; what [OrbitMijiaSpec.guarded] names waits in [asking] for the
 * user's OK. Used on the main thread; reading and sending happen off it.
 */
@Stable
internal class OrbitMijiaPanel(
    private val context: Context,
    private val orbitId: String,
    private val account: OrbitServiceAccount,
    private val scope: CoroutineScope,
) {
    /** A guarded change the user has to OK. */
    class Asking(val lines: List<String>, val go: () -> Unit)
    private class Edit(val did: String, val id: String, val value: Any)
    private class Kept(val key: String, val at: Long, val listing: OrbitMijiaBox.Listing,
        val specs: Map<String, OrbitMijiaSpec>, val values: Map<String, Map<String, Any>>)

    val english = LocaleUtils.usesEnglishPrompt(context)
    private val cacheKey = "$orbitId/${account.id}/${account.revision}/$english"

    var listing by mutableStateOf<OrbitMijiaBox.Listing?>(null)
        private set
    var specs by mutableStateOf<Map<String, OrbitMijiaSpec>>(emptyMap())
        private set
    /** The kinds whose description could not be read. */
    var unknown by mutableStateOf<Set<String>>(emptySet())
        private set
    /** By did, then property number. */
    val values = mutableStateMapOf<String, Map<String, Any>>()
    /** What is connected to each router looked at, by the router's did. */
    val peers = mutableStateMapOf<String, List<OrbitMijiaRouter.Peer>>()
    var scenes by mutableStateOf<List<OrbitMijiaBox.Scene>?>(null)
        private set
    /** Why the last reading failed, as a text of the app. */
    var problem by mutableStateOf<Int?>(null)
        private set
    var scenesProblem by mutableStateOf<Int?>(null)
        private set
    /** In the order they were made: a later one never takes the place of the one being read. */
    private val askings = mutableStateListOf<Asking>()
    val asking: Asking? get() = askings.firstOrNull()
    /** Scenes and actions on their way, by their keys. */
    var running by mutableStateOf<Set<String>>(emptySet())
        private set
    /** Curtains just told to open (true) or close, until they are read again. */
    var moving by mutableStateOf<Map<String, Boolean>>(emptyMap())
        private set
    /** The devices' states were asked for once, so what is still missing could not be read. */
    var readOnce by mutableStateOf(false)
        private set
    /** The home shown: its id, or "" for devices shared one by one. */
    var home by mutableStateOf(prefs().getString(homeKey(), null))
        private set
    val tiles: List<OrbitMijiaHome.Tile> by derivedStateOf {
        OrbitMijiaHome.tiles(listing?.devices.orEmpty().filter { it.homeId == home }, specs)
    }

    private var client: OrbitMijiaBox.Client? = null
    private val reading = Mutex()
    private var listedAt = 0L
    private val edits = OrbitMijiaHome.Edits(HOLD_MS)
    private val due = HashSet<String>()
    private var again: Job? = null

    init {
        kept?.get()?.takeIf { it.key == cacheKey && now() - it.at < KEEP_MS }?.let {
            listing = it.listing
            specs = it.specs
            values.putAll(it.values)
            settleHome(it.listing)
        }
    }

    private fun prefs() = context.getSharedPreferences("orbit_mijia", Context.MODE_PRIVATE)
    private fun homeKey() = "home/$orbitId/${account.id}"
    private fun now() = SystemClock.elapsedRealtime()
    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    private fun toast(text: Int) = toast(context.getString(text))

    fun showHome(id: String) {
        home = id
        prefs().edit().putString(homeKey(), id).apply()
    }

    /** Keeps the home shown while it is there, else goes to the first with something in it. */
    private fun settleHome(listing: OrbitMijiaBox.Listing) {
        val filled = listing.devices.mapTo(HashSet()) { it.homeId }
        if (home != null && (home in filled || listing.homes.any { it.id == home })) return
        home = listing.homes.firstOrNull { it.id in filled }?.id ?: listing.homes.firstOrNull()?.id?.takeIf { filled.isEmpty() } ?: filled.firstOrNull()
    }

    private suspend fun client(): OrbitMijiaBox.Client =
        client ?: withContext(Dispatchers.IO) { OrbitMijiaBox.open(context, orbitId, account.id, account.revision) }.also { client = it }

    // ---- reading ----

    /** Reads how everything stands; the list of devices too when [devices], or when it is old. */
    suspend fun refresh(devices: Boolean) = reading.withLock {
        try {
            val client = client()
            if (devices || listing == null || now() - listedAt > LIST_MS) {
                val fresh = withContext(Dispatchers.IO) { OrbitMijiaBox.listing(client) }
                listedAt = now()
                listing = fresh
                unknown = emptySet()
                settleHome(fresh)
                val there = fresh.devices.mapTo(HashSet()) { it.did }
                values.keys.filter { it !in there }.forEach(values::remove)
            }
            // What is known already first: a new kind's description may take long.
            val missed = tryGlances(tiles)
            (readSpecs() ?: missed)?.let { throw it }
            problem = null
            readOnce = true
            listing?.let { kept = SoftReference(Kept(cacheKey, now(), it, specs, values.toMap())) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Mi Home not read: ${e.javaClass.simpleName}")
            problem = reasonOf(e)
            readOnce = true
        }
    }

    /**
     * Reads the descriptions still missing; each shows its devices, with their states, once it is there.
     * Returns why some states were not read.
     */
    private suspend fun readSpecs(): Exception? {
        val kinds = listing?.devices.orEmpty().filter { it.homeId == home }.distinctBy { it.type }
            .filter { it.type !in specs && it.type !in unknown }
        if (kinds.isEmpty()) return null
        var missed: Exception? = null
        val slots = Semaphore(4)
        coroutineScope {
            val done = Channel<Pair<String, OrbitMijiaSpec?>>(Channel.UNLIMITED)
            kinds.forEach { device ->
                launch(Dispatchers.IO) {
                    val spec = slots.withPermit {
                        try {
                            OrbitMijiaBox.spec(context, device)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            null
                        }
                    }
                    done.send(device.type to spec)
                }
            }
            var left = kinds.size
            while (left > 0) {
                val got = mutableListOf(done.receive())
                // Those kept on the phone come nearly at once and are taken together.
                delay(GATHER_MS)
                while (true) got += done.tryReceive().getOrNull() ?: break
                left -= got.size
                specs = specs + got.mapNotNull { (type, spec) -> spec?.let { type to it } }
                unknown = unknown + got.filter { it.second == null }.map { it.first }
                val types = got.mapTo(HashSet()) { it.first }
                tryGlances(tiles.filter { it.device.type in types })?.let { missed = it }
            }
        }
        return missed
    }

    /** Returns why the states were not read, so the descriptions are still read; a sign-in is needed for both. */
    private suspend fun tryGlances(tiles: List<OrbitMijiaHome.Tile>): Exception? = try {
        readGlances(tiles)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: OrbitServiceSignInNeeded) {
        throw e
    } catch (e: Exception) {
        e
    }

    private suspend fun readGlances(tiles: List<OrbitMijiaHome.Tile>) =
        read(tiles.filter { it.online }.flatMap { t -> t.glance.map { t.device.did to it } })

    private suspend fun read(wanted: List<Pair<String, OrbitMijiaSpec.Prop>>) {
        if (wanted.isEmpty()) return
        val client = client()
        val began = now()
        val read = withContext(Dispatchers.IO) { OrbitMijiaBox.read(client, wanted.distinctBy { it.first to it.second.id }) }
        wanted.groupBy({ it.first }, { it.second.id }).forEach { (did, asked) ->
            values[did] = OrbitMijiaHome.settled(values[did].orEmpty(), asked.toSet(), read[did].orEmpty()) { id -> !edits.accepts("$did/$id", began) }
        }
    }

    /** Reads all of one device; what its maker added too when [more]. True once it is read. */
    suspend fun readAll(device: OrbitMijiaBox.Device, spec: OrbitMijiaSpec, more: Boolean): Boolean = try {
        read(spec.props.filter { it.read && (it.standard || more) }.take(MAX_PROPS).map { device.did to it })
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "A Mi Home device was not read: ${e.javaClass.simpleName}")
        false
    }

    suspend fun readScenes() {
        try {
            val client = client()
            scenes = withContext(Dispatchers.IO) { OrbitMijiaBox.scenes(client) }
            scenesProblem = null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Mi Home scenes not read: ${e.javaClass.simpleName}")
            scenesProblem = reasonOf(e)
        }
    }

    /** Reads what is connected to [router]. True once it is read. */
    suspend fun readPeers(router: OrbitMijiaBox.Device): Boolean = try {
        val client = client()
        val known = listing?.devices.orEmpty()
        peers[router.did] = withContext(Dispatchers.IO) { OrbitMijiaRouter.peers(client, router, known) }
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "A router's devices were not read: ${e.javaClass.simpleName}")
        false
    }

    /** Reads one text of [device]; null when it could not be read. */
    suspend fun readText(device: OrbitMijiaBox.Device, prop: OrbitMijiaSpec.Prop): String? = try {
        read(listOf(device.did to prop))
        values[device.did]?.get(prop.id) as? String
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        AppLogger.w(TAG, "A Mi Home reading failed: ${e.javaClass.simpleName}")
        null
    }

    /** Reads [dids] again once their devices have had time to follow. */
    private fun readAgain(dids: Collection<String>) {
        due += dids
        again?.cancel()
        again = scope.launch {
            delay(HOLD_MS + 200)
            val these = due.toSet()
            try {
                readGlances(tiles.filter { it.device.did in these })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Mi Home not read after a change: ${e.javaClass.simpleName}")
            }
            due -= these
            moving = moving - these
        }
    }

    // ---- changes ----

    private fun ask(lines: List<String>, go: () -> Unit) {
        if (askings.none { it.lines == lines }) askings += Asking(lines, go)
    }

    /** The user's answer to [asked]. */
    fun answer(asked: Asking, yes: Boolean) {
        if (askings.remove(asked) && yes) asked.go()
    }

    /** Switches [tiles] on or off together. */
    fun switch(tiles: List<OrbitMijiaHome.Tile>, on: Boolean) = set(tiles.mapNotNull { t ->
        val spec = t.spec ?: return@mapNotNull null
        t.switch?.let { OrbitMijiaBox.Change(t.device, spec, listOf(it to on)) }
    })

    fun moveCurtain(tile: OrbitMijiaHome.Tile, open: Boolean) {
        val spec = tile.spec ?: return
        val move = OrbitMijiaHome.curtainMove(spec, open) ?: return
        set(listOf(OrbitMijiaBox.Change(tile.device, spec, listOf(move)))) { moving = moving + (tile.device.did to open) }
    }

    fun set(changes: List<OrbitMijiaBox.Change>, onSend: () -> Unit = {}) {
        if (changes.isEmpty()) return
        val plan = OrbitMijiaBox.planOf(changes, english)
        val go = { onSend(); send(plan, changes) }
        if (plan.guarded) ask(plan.lines, go) else go()
    }

    private fun send(plan: OrbitMijiaBox.Plan, changes: List<OrbitMijiaBox.Change>) {
        // In the plan's order; what cannot be read is not shown as set.
        val sent = changes.flatMap { c ->
            c.values.map { (prop, value) ->
                val did = c.device.did
                if (!prop.read) return@map null
                val shown = values[did].orEmpty()
                edits.begin("$did/${prop.id}", shown[prop.id])
                values[did] = shown + (prop.id to value)
                Edit(did, prop.id, value)
            }
        }
        val dids = changes.map { it.device.did }.distinct()
        sending(dids) {
            var codes: List<Long?>? = null
            try {
                val client = client()
                codes = withContext(Dispatchers.IO) { OrbitMijiaBox.codes(client, plan) }
            } catch (e: Exception) {
                failed(e)
            }
            sent.forEachIndexed { i, edit -> edit?.let { settle(it, taken(codes?.get(i))) } }
            if (codes == null) moving = moving - dids.toSet()
            else if (codes.all(::taken)) {
                // Nothing on the page tells of what cannot be read.
                if (sent.any { it == null } && dids.none { it in moving }) toast(R.string.orbit_mijia_sent)
            } else {
                moving = moving - dids.toSet()
                toast(reasonOf(codes.first { !taken(it) }))
            }
            readAgain(dids)
        }
    }

    /** The device did it (0), or its gateway took it for the device (1). */
    private fun taken(code: Long?) = code == 0L || code == 1L

    /**
     * Runs [block] after every earlier change of [dids], so each device gets its changes in the order
     * they were made. Once started, a change is sent even if the user leaves the page.
     */
    private fun sending(dids: List<String>, block: suspend () -> Unit) {
        val before = dids.mapNotNull { last[it] }.distinct()
        val done = CompletableDeferred<Unit>()
        dids.forEach { last[it] = done }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withContext(NonCancellable) {
                try {
                    before.awaitAll()
                    block()
                } finally {
                    dids.forEach { if (last[it] === done) last -= it }
                    done.complete(Unit)
                }
            }
        }
    }

    /** Shows what the device ended up with, unless the user has changed the same thing again since. */
    private fun settle(edit: Edit, taken: Boolean) {
        val now = edits.end("${edit.did}/${edit.id}", edit.value, taken, now()) ?: return
        val shown = values[edit.did].orEmpty()
        values[edit.did] = if (now.value == null) shown - edit.id else shown + (edit.id to now.value)
    }

    fun run(device: OrbitMijiaBox.Device, spec: OrbitMijiaSpec, action: OrbitMijiaSpec.Action) {
        val plan = OrbitMijiaBox.planRun(device, spec, action.id, JSONArray(), english)
        val go = {
            once("${device.did}/${action.id}", listOf(device.did), inOrder = true) {
                val client = client()
                val code = withContext(Dispatchers.IO) { OrbitMijiaBox.codes(client, plan) }.single()
                toast(if (taken(code)) context.getString(R.string.orbit_mijia_sent) else reasonOf(code))
            }
        }
        if (plan.guarded) ask(plan.lines, go) else go()
    }

    /** Always asks first: Xiaomi tells only a scene's name, and it may well unlock a door. */
    fun run(scene: OrbitMijiaBox.Scene) {
        ask(listOf(context.getString(R.string.orbit_mijia_scene_ask, scene.home.name, scene.name))) {
            once("scene/${scene.id}", tiles.map { it.device.did }, inOrder = false) {
                val client = client()
                withContext(Dispatchers.IO) { OrbitMijiaBox.runScene(client, scene) }
                toast(context.getString(R.string.orbit_mijia_scene_done, scene.name))
            }
        }
    }

    /** Runs [block] unless the same thing is still on its way, then reads [dids], which it may change. */
    private fun once(key: String, dids: List<String>, inOrder: Boolean, block: suspend () -> Unit) {
        if (key in running) return
        running = running + key
        sending(if (inOrder) dids else emptyList()) {
            try {
                block()
            } catch (e: Exception) {
                failed(e)
            } finally {
                running = running - key
            }
            readAgain(dids)
        }
    }

    private fun failed(e: Exception) {
        AppLogger.w(TAG, "Mi Home change failed: ${e.javaClass.simpleName}")
        toast(if (e is OrbitMijiaBox.Uncertain) R.string.orbit_mijia_err_uncertain else reasonOf(e))
    }

    private fun reasonOf(e: Exception): Int = when (e) {
        is OrbitServiceSignInNeeded -> R.string.orbit_connectors_needs_sign_in
        is IOException -> R.string.orbit_connectors_err_network
        else -> R.string.orbit_mijia_err_other
    }

    private fun reasonOf(code: Long?): String = when (code) {
        in OrbitMijiaBox.OFFLINE -> context.getString(R.string.orbit_mijia_err_offline)
        in OrbitMijiaBox.NO_ANSWER -> context.getString(R.string.orbit_mijia_err_uncertain)
        in OrbitMijiaBox.NOT_ALLOWED -> context.getString(R.string.orbit_mijia_err_not_allowed)
        else -> context.getString(R.string.orbit_mijia_err_refused)
    }

    companion object {
        private const val TAG = "OrbitMijia"
        /** How long after a change a reading may still tell the old state. */
        private const val HOLD_MS = 5_000L
        private const val GATHER_MS = 100L
        private const val LIST_MS = 120_000L
        private const val KEEP_MS = 10 * 60_000L
        private const val MAX_PROPS = 120
        /**
         * The last change of each device still on its way: the next one waits for it. Shared by all panels,
         * for a change outlives the page it was made on. Main thread only.
         */
        private val last = HashMap<String, CompletableDeferred<Unit>>()
        /** What was last shown, so the page opens with it instead of empty. */
        private var kept: SoftReference<Kept>? = null
    }
}
