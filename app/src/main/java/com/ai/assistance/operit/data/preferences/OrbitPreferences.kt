package com.ai.assistance.operit.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.forgetOrbitBrowser
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import com.ai.assistance.operit.widget.OrbitWidgetIdentity
import com.ai.assistance.operit.widget.OrbitListKind
import com.ai.assistance.operit.widget.OrbitListWidgets
import com.ai.assistance.operit.widget.updateOrbitWidgets
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val Context.orbitDataStore: DataStore<Preferences> by
    preferencesDataStore(name = "orbit_preferences")

/** How the last Orbit check-in ended. */
enum class OrbitRunOutcome {
    /** Orbit wrote a message into its chat. */
    SPOKE,
    /** The model decided there was nothing worth saying. */
    SILENT,
    FAILED,
}

/**
 * One companion with its own chat, name, look and Soul.md.
 *
 * A new Orbit starts as "Orbit" with the starting Soul.md; a role card's character can later be
 * written into Soul.md by Orbit itself. Editing or deleting a role card does not change the Orbit.
 */
data class OrbitProfile(
    val id: String,
    /** The role card its chat runs under (the default one for new Orbits); older Orbits keep their own. */
    val sourceRoleCardId: String,
    val chatId: String,
    /** The name Orbit chose for itself; only Orbit changes it, through its tool. */
    val name: String,
    /** Orbit's own picture; null shows the Orbit logo. */
    val avatarUri: String? = null,
    val createdAt: Long = 0L,
    val memorySpaceId: String? = null,
    /** Includes task and descendant chats; ownership survives worker/process restarts. */
    val ownedChatIds: Set<String> = emptySet(),
    /** Persisted before cancellation so restart cannot resume a partially deleted companion. */
    val deleting: Boolean = false,
    /** Separate topic chats next to the main chat, like Muse's side chats. Their ids are also owned chats. */
    val sideChats: List<OrbitSideChat> = emptyList(),
    /**
     * When true, what Orbit says while the app is closed also shows as its own phone notification.
     * Separate from the system notification permission, which the app needs either way.
     */
    val messageNotifications: Boolean = true,
    /**
     * True for an Orbit that used the main app's browser logins before they were always kept
     * apart: its settings explain once why sites may ask it to sign in again.
     */
    val browserLoginSplitNotice: Boolean = false,
    /** Live pet avatar; avatarUri remains its still fallback if the pet is removed. */
    val avatarPetId: String? = null,
    /** Video avatar set in the Orbit's folder (see OrbitVideoAvatar); avatarUri is its still picture. */
    val avatarVideoId: String? = null,
    /**
     * Live2D model (see Live2DModels) shown as the avatar while the Live2D module is installed;
     * avatarUri is its still picture otherwise.
     */
    val avatarLive2dId: String? = null,
    val appearance: OrbitAppearance = OrbitAppearance(),
) {
    /** The main chat and every side chat: the chats where the user talks to this Orbit. */
    val talkChatIds: List<String> get() = listOf(chatId) + sideChats.map { it.chatId }
}

/**
 * One side chat. [pinnedAt] above zero keeps it at the top of the menu, newest pin first; an
 * [archived] one leaves the menu for the archive list, like Muse's, and keeps its history.
 */
data class OrbitSideChat(
    val chatId: String,
    val title: String,
    val createdAt: Long,
    val pinnedAt: Long = 0L,
    val archived: Boolean = false,
    /** A reference only: inherited words are never inserted as new chat or memory rows. */
    val forkOrigin: OrbitChatOrigin? = null,
) {
    val pinned: Boolean get() = pinnedAt > 0L
}

data class OrbitChatOrigin(val chatId: String, private val savedMessageId: Long) {
    /** Read each time: settings may load before the database's time repair has run. */
    val messageId: Long get() = com.ai.assistance.operit.data.db.MessageTimeRepair.fix(chatId, savedMessageId)
}

/** The side chats still in the menu, which the side chat limit counts. */
val OrbitProfile.openSideChats: List<OrbitSideChat> get() = sideChats.filterNot { it.archived }

/** Whether one more side chat fits: open ones under the limit, archived ones under a larger cap. */
val OrbitProfile.canAddSideChat: Boolean
    get() = openSideChats.size < OrbitSettings.MAX_SIDE_CHATS && sideChats.size < OrbitSettings.MAX_ALL_SIDE_CHATS

data class OrbitSettings(
    /** Every Orbit the user has made. */
    val orbits: List<OrbitProfile> = emptyList(),
    /** The one running Orbit; null means every Orbit is paused. */
    val activeOrbitId: String? = null,
    /** Whether the running Orbit checks in by itself every day. */
    val proactiveEnabled: Boolean = false,
    /** Minutes after midnight of the daily check-in. */
    val checkInMinuteOfDay: Int = DEFAULT_CHECK_IN_MINUTE,
    /** What the user wants Orbit to keep an eye on, in their own words. */
    val focusNotes: String = "",
    val lastRunAt: Long = 0L,
    val lastRunOutcome: OrbitRunOutcome? = null,
    val lastRunDetail: String = "",
    /** Retained after Orbit deletion so its archived chats never become global recall sources. */
    val chatOwners: Map<String, String> = emptyMap(),
    /** Developer option: shows the raw conversations, hidden turns and all, for auditing. */
    val developerMode: Boolean = false,
    /** Orbit opens only after the system check (fingerprint, face or the screen lock). */
    val appLock: Boolean = false,
    /**
     * Seconds visit_web waits on a page for late content when Orbit reads it. Orbit's pages are
     * never handed to the user, so it waits briefly; the main app keeps its own longer wait.
     */
    val webWaitSeconds: Int = DEFAULT_WEB_WAIT_SECONDS,
    /** How much room the Library (files the user sends Orbit) may take, in GB. */
    val libraryLimitGb: Int = DEFAULT_LIBRARY_LIMIT_GB,
    /**
     * Whether the oldest files go by themselves once the Library is full. Even then the newest
     * [LIBRARY_KEEP_FILES] always stay, however big, so one huge file cannot sweep out the rest.
     */
    val libraryAutoDelete: Boolean = true,
    /** The settings rows the user keeps under "Frequently used" at the top, in their order. */
    val favoriteSettings: List<String> = DEFAULT_FAVORITE_SETTINGS,
    /** The tools pinned at the top of Orbit's menu, in their order. */
    val sidebarShortcuts: List<String> = DEFAULT_SIDEBAR_SHORTCUTS,
    /** The Orbit that ran last before the pause, so the page of a paused Orbit shows that one. */
    val lastPausedOrbitId: String? = null,
) {
    val active: OrbitProfile?
        get() = activeOrbitId?.let { id -> orbits.firstOrNull { it.id == id } }

    fun orbitForChat(chatId: String?): OrbitProfile? =
        chatId?.takeIf { it.isNotBlank() }?.let { id ->
            orbits.firstOrNull { it.chatId == id || it.sideChats.any { side -> side.chatId == id } }
        }

    fun ownerForChat(chatId: String?): OrbitProfile? =
        chatId?.let { id -> orbits.firstOrNull {
            it.chatId == id || id in it.ownedChatIds || chatOwners[id] == it.id
        } }

    /**
     * The chat whose context budget [chatId] is held to: a subagent or background run follows its
     * Orbit's main chat. Null when it goes by its own, as side chats do (they are saved together
     * with the main chat) and every chat of the main app.
     */
    fun contextBudgetChatOf(chatId: String?): String? =
        ownerForChat(chatId)?.takeUnless { chatId in it.talkChatIds }?.chatId

    companion object {
        const val DEFAULT_CHECK_IN_MINUTE = 9 * 60
        const val DEFAULT_WEB_WAIT_SECONDS = 1
        const val MAX_WEB_WAIT_SECONDS = 10
        const val DEFAULT_LIBRARY_LIMIT_GB = 5
        /** The Library sizes the user can choose, in GB. */
        val LIBRARY_LIMITS_GB = listOf(1, 2, 5, 10, 20, 50)
        /** Automatic deleting never touches the newest this many files. */
        const val LIBRARY_KEEP_FILES = 100
        const val MAX_FOCUS_NOTES_LENGTH = 1000
        const val MAX_NAME_LENGTH = 24
        const val MAX_SIDE_CHATS = 20
        /** Archived side chats keep their history; this only keeps the list from growing without end. */
        const val MAX_ALL_SIDE_CHATS = 100
        const val MAX_SIDE_CHAT_TITLE = 40
        /** What "Frequently used" holds until the user changes it. */
        val DEFAULT_FAVORITE_SETTINGS = listOf("vault", "phone_permissions", "models", "connectors", "speech")
        const val MAX_FAVORITE_SETTINGS = 5
        /** What the menu's shortcuts hold until the user changes them. */
        val DEFAULT_SIDEBAR_SHORTCUTS = listOf("vault", "totp")
        /** Two rows of four. */
        const val MAX_SIDEBAR_SHORTCUTS = 8
    }
}

class OrbitPreferences private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val dataStore = appContext.orbitDataStore

    /**
     * The last decoded Orbit list and chat owners, with the stored text they came from. Every reader
     * of the settings (pages, the snapshot, a task's heartbeat every 20 seconds) maps the same stored
     * text; it is decoded once until it changes. The decoded values are never changed in place.
     * Replaced only under [decodeLock], so readers woken by one change do not each build their own.
     */
    @Volatile private var decodedOrbits: Pair<String?, List<OrbitProfile>>? = null
    @Volatile private var decodedOwners: Pair<String?, Map<String, String>>? = null
    @Volatile private var decodedSettings: Pair<Preferences, OrbitSettings>? = null
    private val decodeLock = Any()

    private fun orbitsOf(raw: String?): List<OrbitProfile> = synchronized(decodeLock) {
        decodedOrbits?.takeIf { it.first == raw }?.second
            ?: shareOwnedIds(decodeOrbits(raw)).also { decodedOrbits = raw to it }
    }

    private fun ownersOf(raw: String?): Map<String, String> = synchronized(decodeLock) {
        decodedOwners?.takeIf { it.first == raw }?.second ?: raw?.let {
            val known = knownIds()
            val json = JSONObject(it)
            json.keys().asSequence().associate { key -> known.one(key) to known.one(json.getString(key)) }
        }.orEmpty().also { decodedOwners = raw to it }
    }

    /**
     * An Orbit owns thousands of chats, listed in its profile and again in the chat owners. Every
     * new chat makes a new version of both while older ones are still in use: they share the id
     * texts, and a list that did not change stays the same set.
     */
    private fun shareOwnedIds(orbits: List<OrbitProfile>): List<OrbitProfile> {
        val previous = decodedOrbits?.second.orEmpty().associateBy { it.id }
        val known by lazy(LazyThreadSafetyMode.NONE) { knownIds() }
        return orbits.map { orbit ->
            orbit.copy(ownedChatIds = previous[orbit.id]?.ownedChatIds?.takeIf { it == orbit.ownedChatIds }
                ?: orbit.ownedChatIds.mapTo(LinkedHashSet()) { known.one(it) })
        }
    }

    /** The ids the last decoded values hold, for the next ones to hold the same texts. */
    private fun knownIds(): HashMap<String, String> {
        val known = HashMap<String, String>()
        decodedOwners?.second?.forEach { (chatId, orbitId) -> known.one(chatId); known.one(orbitId) }
        decodedOrbits?.second?.forEach { orbit -> orbit.ownedChatIds.forEach { known.one(it) } }
        return known
    }

    private fun HashMap<String, String>.one(text: String): String = getOrPut(text) { text }

    val settingsFlow: Flow<OrbitSettings> = dataStore.data.map { preferences ->
        decodedSettings?.takeIf { it.first === preferences }?.second?.let { return@map it }
        // Pages collect this on the main thread, which must neither decode nor wait for it.
        withContext(Dispatchers.Default) {
            synchronized(decodeLock) {
                decodedSettings?.takeIf { it.first === preferences }?.second
                    ?: buildSettings(preferences).also { decodedSettings = preferences to it }
            }
        }
    }

    private fun buildSettings(preferences: Preferences): OrbitSettings {
        val activeId = preferences[ACTIVE_ORBIT_ID]
        val daily = activeId?.let { dailySettings(preferences, it) } ?: JSONObject()
        return OrbitSettings(
            orbits = orbitsOf(preferences[ORBITS]),
            activeOrbitId = preferences[ACTIVE_ORBIT_ID]?.takeIf { it.isNotBlank() },
            proactiveEnabled = daily.optBoolean("enabled", false),
            checkInMinuteOfDay =
                daily.optInt("minute", OrbitSettings.DEFAULT_CHECK_IN_MINUTE)
                    .coerceIn(0, 24 * 60 - 1),
            focusNotes = daily.optString("focus", ""),
            lastRunAt = daily.optLong("lastAt", 0),
            lastRunOutcome =
                daily.optString("outcome", "").let { name ->
                    OrbitRunOutcome.entries.firstOrNull { it.name == name }
                },
            lastRunDetail = daily.optString("detail", ""),
            chatOwners = ownersOf(preferences[CHAT_OWNERS]),
            developerMode = preferences[DEVELOPER_MODE] ?: false,
            appLock = preferences[APP_LOCK] ?: false,
            webWaitSeconds = (preferences[WEB_WAIT_SECONDS] ?: OrbitSettings.DEFAULT_WEB_WAIT_SECONDS)
                .coerceIn(0, OrbitSettings.MAX_WEB_WAIT_SECONDS),
            libraryLimitGb = (preferences[LIBRARY_LIMIT_GB] ?: OrbitSettings.DEFAULT_LIBRARY_LIMIT_GB)
                .takeIf { it in OrbitSettings.LIBRARY_LIMITS_GB } ?: OrbitSettings.DEFAULT_LIBRARY_LIMIT_GB,
            libraryAutoDelete = preferences[LIBRARY_AUTO_DELETE] ?: true,
            // Stored as "a,b,c"; an empty text is a list the user emptied.
            favoriteSettings = preferences[FAVORITE_SETTINGS]
                ?.split(',')?.filter { it.isNotBlank() } ?: OrbitSettings.DEFAULT_FAVORITE_SETTINGS,
            sidebarShortcuts = preferences[SIDEBAR_SHORTCUTS]
                ?.split(',')?.filter { it.isNotBlank() } ?: OrbitSettings.DEFAULT_SIDEBAR_SHORTCUTS,
            lastPausedOrbitId = preferences[LAST_PAUSED_ORBIT_ID],
        )
    }

    /**
     * The latest settings for code that cannot suspend, such as tool visibility hooks. It is filled
     * shortly after the first use, so it may briefly be empty at app start.
     */
    @Volatile
    var snapshot: OrbitSettings = OrbitSettings()
        private set

    @Volatile
    private var snapshotLoaded = false

    /** The settings already read, or null before the first read; lets a page open with them at once. */
    fun loadedSnapshot(): OrbitSettings? = if (snapshotLoaded) snapshot else null

    init {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        settingsFlow.onEach { keepSnapshot(it) }.launchIn(scope)
        OrbitListWidgets.observe(appContext, this, scope)
        settingsFlow.map(OrbitWidgetIdentity::from)
            .distinctUntilChanged()
            .drop(1)
            .onEach { updateOrbitWidgets(appContext) }
            .launchIn(scope)
    }

    private fun keepSnapshot(settings: OrbitSettings) {
        snapshot = settings
        snapshotLoaded = true
    }

    suspend fun current(): OrbitSettings = settingsFlow.first().also { keepSnapshot(it) }

    /** Whether developer mode is on, read fresh without building the rest of the settings. */
    suspend fun developerModeNow(): Boolean = dataStore.data.first()[DEVELOPER_MODE] ?: false

    /** Late tool work must fail closed once its companion starts deletion. */
    suspend fun requireModelOwner(orbitId: String): OrbitProfile =
        checkNotNull(current().orbits.firstOrNull { it.id == orbitId && !it.deleting }) {
            appContext.getString(com.ai.assistance.operit.R.string.orbit_model_owner_unavailable)
        }

    /**
     * The latest settings for code that cannot suspend but must not mistake an Orbit chat for a
     * normal one: it waits for the first read once, right after the app starts, and is free after.
     */
    fun loadedSettingsBlocking(): OrbitSettings =
        if (snapshotLoaded) snapshot else runBlocking(Dispatchers.IO) { current() }

    suspend fun setProactiveEnabled(enabled: Boolean, orbitId: String? = null) {
        editDaily(orbitId) { it.put("enabled", enabled) }
    }

    suspend fun setDeveloperMode(enabled: Boolean) {
        dataStore.edit { it[DEVELOPER_MODE] = enabled }
    }

    suspend fun setAppLock(enabled: Boolean) {
        dataStore.edit { it[APP_LOCK] = enabled }
        if (enabled) {
            // Finish replacing any content already held by the launcher before returning.
            for (kind in OrbitListKind.entries) OrbitListWidgets.refresh(appContext, kind)
        }
    }

    suspend fun setFavoriteSettings(keys: List<String>) {
        dataStore.edit { it[FAVORITE_SETTINGS] = keys.distinct().take(OrbitSettings.MAX_FAVORITE_SETTINGS).joinToString(",") }
    }

    suspend fun setSidebarShortcuts(keys: List<String>) {
        dataStore.edit { it[SIDEBAR_SHORTCUTS] = keys.distinct().take(OrbitSettings.MAX_SIDEBAR_SHORTCUTS).joinToString(",") }
    }

    suspend fun setWebWaitSeconds(seconds: Int) {
        dataStore.edit { it[WEB_WAIT_SECONDS] = seconds.coerceIn(0, OrbitSettings.MAX_WEB_WAIT_SECONDS) }
    }

    suspend fun setLibraryLimitGb(gb: Int) {
        require(gb in OrbitSettings.LIBRARY_LIMITS_GB) { "Unsupported Library size" }
        dataStore.edit { it[LIBRARY_LIMIT_GB] = gb }
    }

    suspend fun setLibraryAutoDelete(enabled: Boolean) {
        dataStore.edit { it[LIBRARY_AUTO_DELETE] = enabled }
    }

    suspend fun setCheckInMinuteOfDay(minuteOfDay: Int) {
        editDaily(null) { it.put("minute", minuteOfDay.coerceIn(0, 24 * 60 - 1)) }
    }

    suspend fun setFocusNotes(notes: String) {
        editDaily(null) { it.put("focus", notes.take(OrbitSettings.MAX_FOCUS_NOTES_LENGTH)) }
    }

    private fun dailyKey(id: String) = stringPreferencesKey("daily_$id")

    /** Only the old active companion may inherit the legacy global settings, exactly once. */
    private fun dailySettings(preferences: Preferences, id: String): JSONObject =
        preferences[dailyKey(id)]?.let(::JSONObject) ?: if (preferences[ACTIVE_ORBIT_ID] == id) {
            JSONObject().put("enabled", preferences[PROACTIVE_ENABLED] ?: false)
                .put("minute", preferences[CHECK_IN_MINUTE] ?: OrbitSettings.DEFAULT_CHECK_IN_MINUTE)
                .put("focus", preferences[FOCUS_NOTES].orEmpty())
                .put("lastAt", preferences[LAST_RUN_AT] ?: 0)
                .put("outcome", preferences[LAST_RUN_OUTCOME].orEmpty())
                .put("detail", preferences[LAST_RUN_DETAIL].orEmpty())
        } else JSONObject()

    private suspend fun editDaily(orbitId: String?, change: (JSONObject) -> Unit) {
        dataStore.edit { preferences ->
            val id = orbitId ?: preferences[ACTIVE_ORBIT_ID] ?: return@edit
            check(orbitsOf(preferences[ORBITS]).any { it.id == id && !it.deleting })
            val value = dailySettings(preferences, id)
            change(value)
            preferences[dailyKey(id)] = value.toString()
        }
    }

    /** Adds [profile], or replaces the Orbit with the same id. */
    suspend fun putOrbit(profile: OrbitProfile) {
        updateOrbits { orbits -> orbits.filterNot { it.id == profile.id } + profile }
    }

    /** Replaces the saved Orbit with [profile] only while it is still there and not being deleted. */
    suspend fun replaceLiveOrbit(profile: OrbitProfile): Boolean {
        var replaced = false
        updateOrbits { orbits -> orbits.map {
            if (it.id == profile.id && !it.deleting) profile.also { replaced = true } else it
        } }
        return replaced
    }

    suspend fun rememberChatOwner(chatId: String, orbitId: String) {
        var added = false
        dataStore.edit { preferences ->
            val owners = JSONObject(preferences[CHAT_OWNERS] ?: "{}")
            if (owners.has(chatId)) {
                check(owners.getString(chatId) == orbitId)
                return@edit
            }
            added = true
            owners.put(chatId, orbitId)
            preferences[CHAT_OWNERS] = owners.toString()
        }
        // Code that cannot suspend reads the snapshot; make the new owner visible to it right away.
        if (added) current()
    }

    /** Temporary model chats have no user archive; only forget ownership after confirmed deletion. */
    internal suspend fun forgetDeletedTaskChatOwner(chatId: String, orbitId: String) {
        require(chatId.startsWith("orbit-task-"))
        check(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(appContext)
            .chatDao().getChatById(chatId) == null)
        dataStore.edit { preferences ->
            val owners = JSONObject(preferences[CHAT_OWNERS] ?: "{}")
            if (owners.optString(chatId) == orbitId) {
                owners.remove(chatId)
                preferences[CHAT_OWNERS] = owners.toString()
            }
        }
    }

    suspend fun markDeleting(orbitId: String) {
        updateOrbits { orbits -> orbits.map { if (it.id == orbitId) it.copy(deleting = true) else it } }
        if (current().activeOrbitId == orbitId) setActive(null)
    }

    /** Removes the Orbit and its Soul.md, and pauses it first when it was running. */
    suspend fun removeOrbit(orbitId: String) {
        val avatarUri = current().orbits.firstOrNull { it.id == orbitId }?.avatarUri
        // Everything it owns goes before its settings: when a step fails, the Orbit stays marked
        // deleting and a later try picks it up again.
        check(withContext(Dispatchers.IO) {
            com.ai.assistance.operit.features.orbit.OrbitSoulRepository.removeDirectory(orbitDir(orbitId))
        }) { "Could not remove the Orbit's folder" }
        OrbitModelPreferences(appContext).remove(orbitId)
        withContext(Dispatchers.IO) { deleteOwnedAvatar(avatarUri) }
        withContext(Dispatchers.IO) { com.ai.assistance.operit.features.orbit.OrbitVideoAvatar.deletePending(appContext, orbitId) }
        // Its tabs close and its own browser logins go with it. A phone whose browser cannot do this
        // must not keep the Orbit half deleted for ever, so this one step only logs.
        try {
            val browser = withContext(Dispatchers.IO) {
                com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools(appContext)
            }
            withContext(Dispatchers.Main) { browser.forgetOrbitBrowser(orbitId) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.w("OrbitPreferences", "Could not clear the Orbit's browser: ${e.message}")
        }
        dataStore.edit { preferences ->
            val orbits = decodeOrbits(preferences[ORBITS])
            val owners = JSONObject(preferences[CHAT_OWNERS] ?: "{}")
            orbits.forEach { orbit ->
                (orbit.ownedChatIds + orbit.chatId).forEach { owners.put(it, orbit.id) }
            }
            preferences[CHAT_OWNERS] = owners.toString()
            preferences[ORBITS] = encodeOrbits(orbits.filterNot { it.id == orbitId })
            preferences.remove(dailyKey(orbitId))
            if (preferences[ACTIVE_ORBIT_ID] == orbitId) preferences.remove(ACTIVE_ORBIT_ID)
        }
        withContext(Dispatchers.IO) {
            // Again: a write that was already under way when the folder went may have made it anew.
            com.ai.assistance.operit.features.orbit.OrbitSoulRepository.removeDirectory(orbitDir(orbitId))
            // Shared package copies only this Orbit used, now that it is gone from the list.
            com.ai.assistance.operit.features.orbit.OrbitPackages.forgetNamesInUse()
            com.ai.assistance.operit.features.orbit.OrbitPackages.pruneCopies(appContext,
                com.ai.assistance.operit.core.tools.packTool.PackageManager.getInstance(appContext,
                    com.ai.assistance.operit.core.tools.AIToolHandler.getInstance(appContext)))
        }
    }

    suspend fun setName(orbitId: String, name: String) {
        updateOrbits { orbits -> orbits.map { if (it.id == orbitId) it.copy(name = name) else it } }
    }

    suspend fun setMessageNotifications(orbitId: String, enabled: Boolean) {
        updateOrbits { orbits -> orbits.map { if (it.id == orbitId) it.copy(messageNotifications = enabled) else it } }
    }

    suspend fun dismissBrowserLoginSplitNotice(orbitId: String) {
        updateOrbits { orbits -> orbits.map { if (it.id == orbitId) it.copy(browserLoginSplitNotice = false) else it } }
    }

    suspend fun bindMemory(orbitId: String, memorySpaceId: String) {
        updateOrbits { orbits ->
            check(orbits.any { it.id == orbitId }) { "Orbit no longer exists" }
            orbits.map {
                if (it.id == orbitId) {
                    check(it.memorySpaceId == null || it.memorySpaceId == memorySpaceId)
                    it.copy(memorySpaceId = memorySpaceId)
                } else it
            }
        }
    }

    suspend fun inheritChat(parentChatId: String, childChatId: String) {
        var changed = false
        updateOrbits { orbits ->
            val owner = orbits.firstOrNull { it.chatId == parentChatId || parentChatId in it.ownedChatIds }
                ?: return@updateOrbits orbits
            check(orbits.none { it.id != owner.id && (it.chatId == childChatId || childChatId in it.ownedChatIds) })
            if (childChatId == owner.chatId || childChatId in owner.ownedChatIds) return@updateOrbits orbits
            changed = true
            orbits.map { if (it.id == owner.id) it.copy(ownedChatIds = it.ownedChatIds + childChatId) else it }
        }
        // Code that cannot suspend reads the snapshot; make the inherited owner visible to it right away.
        if (changed) current()
    }

    suspend fun addSideChat(orbitId: String, chatId: String, title: String, forkOrigin: OrbitChatOrigin? = null) {
        updateOrbits { orbits ->
            orbits.map {
                if (it.id != orbitId) return@map it
                check(it.canAddSideChat) { "Too many side chats" }
                it.copy(sideChats = it.sideChats + OrbitSideChat(chatId, title, System.currentTimeMillis(), forkOrigin = forkOrigin),
                    ownedChatIds = it.ownedChatIds + chatId)
            }
        }
    }

    /** Pins a side chat to the top of the menu, or unpins it. */
    suspend fun setSideChatPinned(orbitId: String, chatId: String, pinned: Boolean) {
        updateOrbits { orbits ->
            orbits.map { orbit ->
                if (orbit.id != orbitId) orbit
                else orbit.copy(sideChats = orbit.sideChats.map {
                    if (it.chatId == chatId) it.copy(pinnedAt = if (pinned) System.currentTimeMillis() else 0L) else it
                })
            }
        }
    }

    /**
     * Moves a side chat to the archive, or back to the menu. Archiving drops its pin. Bringing one
     * back fails when the menu already holds as many side chats as it may.
     */
    suspend fun setSideChatArchived(orbitId: String, chatId: String, archived: Boolean) {
        updateOrbits { orbits ->
            orbits.map { orbit ->
                if (orbit.id != orbitId) return@map orbit
                val side = orbit.sideChats.firstOrNull { it.chatId == chatId } ?: return@map orbit
                if (side.archived == archived) return@map orbit
                if (!archived) check(orbit.openSideChats.size < OrbitSettings.MAX_SIDE_CHATS) { "Too many side chats" }
                orbit.copy(sideChats = orbit.sideChats.map {
                    if (it.chatId == chatId) it.copy(archived = archived, pinnedAt = 0L) else it
                })
            }
        }
    }

    suspend fun renameSideChat(orbitId: String, chatId: String, title: String) {
        updateOrbits { orbits ->
            orbits.map { orbit ->
                if (orbit.id != orbitId) orbit
                else orbit.copy(sideChats = orbit.sideChats.map { if (it.chatId == chatId) it.copy(title = title) else it })
            }
        }
    }

    /** Renames a side chat only if its title is still [expected], in one update, so a name given meanwhile stays. */
    suspend fun renameSideChatIfTitled(chatId: String, expected: String, title: String) {
        updateOrbits { orbits ->
            orbits.map { orbit ->
                orbit.copy(sideChats = orbit.sideChats.map {
                    if (it.chatId == chatId && it.title == expected) it.copy(title = title) else it
                })
            }
        }
    }

    /** Drops the side chat from the list; the id stays owned so its rows never show up elsewhere. */
    suspend fun removeSideChat(orbitId: String, chatId: String) {
        updateOrbits { orbits ->
            orbits.map { orbit ->
                if (orbit.id != orbitId) orbit else orbit.copy(sideChats = orbit.sideChats.filterNot { it.chatId == chatId })
            }
        }
    }

    /** Saves the avatar; false when the Orbit is gone or being deleted, and nothing changed. */
    suspend fun setAvatar(
        orbitId: String,
        avatarUri: String?,
        petId: String? = null,
        videoId: String? = null,
        live2dId: String? = null,
    ): Boolean {
        var previous: String? = null
        var previousVideo: String? = null
        var saved = false
        updateOrbits { orbits ->
            orbits.map {
                if (it.id == orbitId && !it.deleting) {
                    saved = true
                    previous = it.avatarUri
                    previousVideo = it.avatarVideoId
                    it.copy(avatarUri = avatarUri, avatarPetId = petId, avatarVideoId = videoId, avatarLive2dId = live2dId)
                } else {
                    it
                }
            }
        }
        if (!saved) return false
        // The new avatar is saved: tidying the old files may not fail or be cancelled into
        // looking like the change itself failed.
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            runCatching {
                if (previous != avatarUri) deleteOwnedAvatar(previous)
                previousVideo?.takeIf { it != videoId }?.let { old ->
                    com.ai.assistance.operit.features.orbit.OrbitVideoAvatar.delete(appContext, orbitId, old)
                }
            }.onFailure { com.ai.assistance.operit.util.AppLogger.w("OrbitPreferences", "Could not remove the old avatar: ${it.message}") }
        }
        return true
    }

    suspend fun updateAppearance(orbitId: String, transform: (OrbitAppearance) -> OrbitAppearance) {
        updateOrbits { orbits ->
            orbits.map { if (it.id == orbitId) it.copy(appearance = transform(it.appearance)) else it }
        }
    }

    /** Deletes a picture copy Orbit made in the app's files, and nothing else. */
    private fun deleteOwnedAvatar(avatarUri: String?) {
        val path = avatarUri?.let { android.net.Uri.parse(it) }?.takeIf { it.scheme == "file" }?.path ?: return
        val file = File(path)
        if (file.parentFile == appContext.filesDir && file.name.startsWith(AVATAR_FILE_PREFIX)) {
            file.delete()
        }
    }

    /** Starts the Orbit [orbitId], or pauses every Orbit when it is null. */
    suspend fun setActive(orbitId: String?, expectedActiveOrbitId: String? = null) = com.ai.assistance.operit.features.orbit.OrbitExecutionGate.serialized {
        val previous = dataStore.data.first()[ACTIVE_ORBIT_ID]
        // A deferred approval to pause one Orbit must not stop a newly selected Orbit.
        if (expectedActiveOrbitId != null && previous != expectedActiveOrbitId) {
            throw java.util.ConcurrentModificationException("Active Orbit changed")
        }
        if (previous != null && previous != orbitId) {
            val dao = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(appContext).orbitTaskDao()
            val now = System.currentTimeMillis()
            dao.tasks(previous).forEach {
                com.ai.assistance.operit.features.orbit.OrbitBrowserControl.release(it.id)
            }
            dao.tasks(previous).filter { it.state == "ACTIVE" }.forEach { task ->
                dao.replaceDefinition(task.copy(
                    nextRunAt = com.ai.assistance.operit.features.orbit.OrbitTaskRepository.nextAt(task, now),
                    updatedAt = now,
                ), task.version, "ACTIVE")
            }
        }
        dataStore.edit { preferences ->
            val previousId = preferences[ACTIVE_ORBIT_ID]
            if (previousId != null && preferences[dailyKey(previousId)] == null) {
                preferences[dailyKey(previousId)] = dailySettings(preferences, previousId).toString()
            }
            if (orbitId == null) {
                if (previousId != null) preferences[LAST_PAUSED_ORBIT_ID] = previousId
                preferences.remove(ACTIVE_ORBIT_ID)
            } else {
                check(decodeOrbits(preferences[ORBITS]).any { it.id == orbitId && !it.deleting })
                if (preferences[dailyKey(orbitId)] == null) preferences[dailyKey(orbitId)] = "{}"
                preferences[ACTIVE_ORBIT_ID] = orbitId
            }
        }
    }

    suspend fun recordRun(outcome: OrbitRunOutcome, detail: String, orbitId: String? = null) {
        editDaily(orbitId) {
            it.put("lastAt", System.currentTimeMillis())
            it.put("outcome", outcome.name)
            it.put("detail", detail.take(MAX_DETAIL_LENGTH))
        }
    }

    /** The folder that holds one Orbit's own files, such as Soul.md. */
    fun orbitDir(orbitId: String): File {
        val name = File(orbitId).name
        require(name.isNotBlank() && name != "." && name != "..") { "Bad Orbit id" }
        return File(appContext.filesDir, "orbit/$name")
    }

    private fun soulFile(orbitId: String): File = File(orbitDir(orbitId), SOUL_FILE_NAME)

    /** Orbit's persona, or an empty string when it has none. */
    suspend fun readSoul(orbitId: String): String =
        com.ai.assistance.operit.features.orbit.OrbitSoulRepository(appContext, orbitId).snapshot().current.body

    suspend fun writeSoul(orbitId: String, soul: String) {
        com.ai.assistance.operit.features.orbit.OrbitSoulRepository(appContext, orbitId).seed(soul)
    }

    private suspend fun updateOrbits(transform: (List<OrbitProfile>) -> List<OrbitProfile>) {
        dataStore.edit { preferences ->
            val previous = orbitsOf(preferences[ORBITS])
            val updated = transform(previous)
            val owners = ownersOf(preferences[CHAT_OWNERS])
            val added = LinkedHashMap<String, String>()
            (previous + updated).forEach { orbit ->
                fun own(chatId: String) =
                    check((owners[chatId] ?: added.getOrPut(chatId) { orbit.id }) == orbit.id)
                orbit.ownedChatIds.forEach(::own)
                own(orbit.chatId)
            }
            if (added.isNotEmpty()) {
                val json = JSONObject(preferences[CHAT_OWNERS] ?: "{}")
                added.forEach { (chatId, orbitId) -> json.put(chatId, orbitId) }
                preferences[CHAT_OWNERS] = json.toString()
            }
            if (updated != previous) preferences[ORBITS] = encodeOrbits(updated)
        }
    }

    companion object {
        const val SOUL_FILE_NAME = "Soul.md"
        /** Name prefix of picture copies Orbit keeps in the app's files. */
        const val AVATAR_FILE_PREFIX = "orbit_avatar_"
        private const val MAX_DETAIL_LENGTH = 300
        private val ORBITS = stringPreferencesKey("orbit_profiles")
        private val CHAT_OWNERS = stringPreferencesKey("orbit_chat_owners")
        private val ACTIVE_ORBIT_ID = stringPreferencesKey("active_orbit_id")
        private val LAST_PAUSED_ORBIT_ID = stringPreferencesKey("last_paused_orbit_id")
        private val PROACTIVE_ENABLED = booleanPreferencesKey("proactive_enabled")
        private val CHECK_IN_MINUTE = intPreferencesKey("check_in_minute_of_day")
        private val FOCUS_NOTES = stringPreferencesKey("focus_notes")
        private val LAST_RUN_AT = longPreferencesKey("last_run_at")
        private val LAST_RUN_OUTCOME = stringPreferencesKey("last_run_outcome")
        private val LAST_RUN_DETAIL = stringPreferencesKey("last_run_detail")
        private val DEVELOPER_MODE = booleanPreferencesKey("orbit_developer_mode")
        private val APP_LOCK = booleanPreferencesKey("orbit_app_lock")
        private val WEB_WAIT_SECONDS = intPreferencesKey("orbit_web_wait_seconds")
        private val LIBRARY_LIMIT_GB = intPreferencesKey("orbit_library_limit_gb")
        private val LIBRARY_AUTO_DELETE = booleanPreferencesKey("orbit_library_auto_delete")
        private val FAVORITE_SETTINGS = stringPreferencesKey("orbit_favorite_settings")
        private val SIDEBAR_SHORTCUTS = stringPreferencesKey("orbit_sidebar_shortcuts")

        private fun decodeOrbits(raw: String?): List<OrbitProfile> {
            if (raw.isNullOrBlank()) return emptyList()
            return runCatching {
                val array = JSONArray(raw)
                (0 until array.length()).mapNotNull { index ->
                    val item = array.optJSONObject(index) ?: return@mapNotNull null
                    val id = item.optString("id")
                    val chatId = item.optString("chatId")
                    if (id.isBlank() || chatId.isBlank()) return@mapNotNull null
                    OrbitProfile(
                        id = id,
                        sourceRoleCardId = item.optString("sourceRoleCardId"),
                        chatId = chatId,
                        name = item.optString("name"),
                        avatarUri = item.optString("avatarUri").takeIf { it.isNotBlank() },
                        avatarPetId = item.optString("avatarPetId").takeIf { it.isNotBlank() },
                        avatarVideoId = item.optString("avatarVideoId").takeIf { it.isNotBlank() },
                        avatarLive2dId = item.optString("avatarLive2dId").takeIf { it.isNotBlank() },
                        appearance = OrbitAppearance.fromJson(item.optJSONObject("appearance")),
                        createdAt = item.optLong("createdAt"),
                        memorySpaceId = item.optString("memorySpaceId").takeIf { it.isNotBlank() },
                        ownedChatIds = item.optJSONArray("ownedChatIds")?.let { ids ->
                            (0 until ids.length()).mapTo(LinkedHashSet()) { ids.getString(it) }
                        }.orEmpty(),
                        deleting = item.optBoolean("deleting", false),
                        sideChats = item.optJSONArray("sideChats")?.let { list ->
                            (0 until list.length()).mapNotNull { i ->
                                list.optJSONObject(i)?.let { side ->
                                    side.optString("chatId").takeIf { it.isNotBlank() }?.let {
                                        OrbitSideChat(
                                            it, side.optString("title"), side.optLong("createdAt"),
                                            pinnedAt = side.optLong("pinnedAt", 0L),
                                            archived = side.optBoolean("archived", false),
                                            forkOrigin = side.optJSONObject("forkOrigin")?.let { origin ->
                                                val source = origin.optString("chatId")
                                                val message = origin.optLong("messageId")
                                                if (source.isNotBlank() && message > 0) OrbitChatOrigin(source, message) else null
                                            },
                                        )
                                    }
                                }
                            }
                        }.orEmpty(),
                        messageNotifications = item.optBoolean("messageNotifications", true),
                        // The old sharing switch, on, becomes a one-time explanation.
                        browserLoginSplitNotice = item.optBoolean(
                            "browserLoginSplitNotice",
                            item.optBoolean("browserSharesMainLogin", false),
                        ),
                    )
                }
            }.getOrDefault(emptyList())
        }

        private fun encodeOrbits(orbits: List<OrbitProfile>): String =
            JSONArray().apply {
                orbits.forEach { orbit ->
                    put(
                        JSONObject().apply {
                            put("id", orbit.id)
                            put("sourceRoleCardId", orbit.sourceRoleCardId)
                            put("chatId", orbit.chatId)
                            put("name", orbit.name)
                            orbit.avatarUri?.let { put("avatarUri", it) }
                            orbit.avatarPetId?.let { put("avatarPetId", it) }
                            orbit.avatarVideoId?.let { put("avatarVideoId", it) }
                            orbit.avatarLive2dId?.let { put("avatarLive2dId", it) }
                            put("appearance", orbit.appearance.toJson())
                            put("createdAt", orbit.createdAt)
                            orbit.memorySpaceId?.let { put("memorySpaceId", it) }
                            put("ownedChatIds", JSONArray(orbit.ownedChatIds.toList()))
                            put("deleting", orbit.deleting)
                            put("sideChats", JSONArray(orbit.sideChats.map {
                                JSONObject().put("chatId", it.chatId).put("title", it.title).put("createdAt", it.createdAt)
                                    .put("pinnedAt", it.pinnedAt).put("archived", it.archived)
                                    .apply { it.forkOrigin?.let { origin ->
                                        put("forkOrigin", JSONObject().put("chatId", origin.chatId).put("messageId", origin.messageId))
                                    } }
                            }))
                            put("messageNotifications", orbit.messageNotifications)
                            put("browserLoginSplitNotice", orbit.browserLoginSplitNotice)
                        }
                    )
                }
            }.toString()

        @Volatile
        private var instance: OrbitPreferences? = null

        fun getInstance(context: Context): OrbitPreferences =
            instance ?: synchronized(this) {
                instance ?: OrbitPreferences(context).also { instance = it }
            }
    }
}
