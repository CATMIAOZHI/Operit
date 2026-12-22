package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.data.collects.ApiProviderConfigs
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelAutoConfig
import com.ai.assistance.operit.data.model.getModelList
import com.ai.assistance.operit.data.preferences.CodexAuthPreferences
import com.ai.assistance.operit.data.preferences.EnvPreferences
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.OrbitModelPreferences
import com.ai.assistance.operit.data.preferences.OrbitModelRef
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.util.LocaleUtils
import java.io.File
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * What an approval asks the app to do once the user says yes ([OrbitApprovals.Approval.action]):
 * import tool packages into Orbit, or add a model configuration. The app does it, so Orbit never
 * holds the switch or the key; Orbit hears what happened in the answer's hidden note.
 */
internal object OrbitApprovalActions {
    const val IMPORT_PACKAGES = "import_packages"
    const val TOGGLE_PACKAGES = "toggle_packages"
    const val CREATE_MODEL = "create_model"
    const val USE_MODEL = "use_model"
    const val INSTALL_COMPONENTS = "install_components"
    const val CHANGE_SETTINGS = "change_settings"
    const val TOGGLE_SKILLS = "toggle_skills"
    /** A new API key for a model configuration that already exists; the user types it on the card. */
    const val UPDATE_MODEL_KEY = "update_model_key"
    /** Switch, add, delete a voice profile or change its key ([OrbitVoiceProfiles]). */
    const val VOICE_PROFILE = "voice_profile"
    const val WEIXIN_DISCONNECT = "weixin_disconnect"
    /** Switch MCP servers on or off for this Orbit ([OrbitMcp]). */
    const val TOGGLE_MCP = "toggle_mcp"

    /** At most this many packages, and this many files, in one request. */
    const val MAX_ITEMS = 20
    /** Package files are read whole while importing, so a huge one is turned away first. */
    const val MAX_FILE_BYTES = 20L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 60L * 1024 * 1024
    val PACKAGE_EXTENSIONS = setOf("js", "ts", "hjson", "toolpkg")
    const val USE_NONE = "none"
    const val USE_MAIN = "main"
    const val USE_ASSISTANT = "assistant"

    /**
     * Used with a signed-in account instead of an API key. Orbit can add these once the user has
     * signed in on its login card; the models come from the account.
     */
    val SIGN_IN_PROVIDERS = setOf(ApiProviderType.OPENAI_CODEX, ApiProviderType.GROK_ACCOUNT,
        ApiProviderType.COMMAND_CODE, ApiProviderType.GOOGLE_ANTIGRAVITY, ApiProviderType.CLAUDE_ACCOUNT)

    /** Whether the user is signed in to the account [provider] uses. */
    fun signedIn(context: Context, provider: ApiProviderType): Boolean = runCatching {
        if (provider == ApiProviderType.OPENAI_CODEX) {
            com.ai.assistance.operit.data.preferences.CodexAuthPreferences.getInstance(context).currentState() != null
        } else {
            val account = checkNotNull(com.ai.assistance.operit.data.api.AccountProvider.from(provider))
            com.ai.assistance.operit.data.api.ProviderAccountManager.get(context, account).account.value != null
        }
    }.getOrDefault(false)

    /** The login card Orbit puts for [provider]'s account, for messages that tell it to sign in first. */
    fun signInWith(provider: ApiProviderType): String =
        if (provider == ApiProviderType.OPENAI_CODEX) "orbit_vault request_chatgpt_login"
        else OrbitChatCards.accountProviders.entries.firstOrNull { it.value.type == provider }
            ?.let { "orbit_vault request_account_login provider=${it.key}" } ?: "orbit_vault request_account_login"

    /** The models the signed-in account offers, the same way the app's model settings ask. */
    private suspend fun accountModels(context: Context, provider: ApiProviderType): List<com.ai.assistance.operit.data.model.ModelOption> {
        if (provider == ApiProviderType.OPENAI_CODEX) {
            return com.ai.assistance.operit.api.chat.llmprovider.CodexModelListFetcher.getModelsList(context).getOrThrow()
        }
        val account = checkNotNull(com.ai.assistance.operit.data.api.AccountProvider.from(provider)) { "Not an account provider" }
        val manager = com.ai.assistance.operit.data.api.ProviderAccountManager.get(context, account)
        return when (account) {
            com.ai.assistance.operit.data.api.AccountProvider.GROK -> manager.availableGrokModels()
            com.ai.assistance.operit.data.api.AccountProvider.COMMAND_CODE -> manager.availableCommandCodeModels()
            com.ai.assistance.operit.data.api.AccountProvider.ANTIGRAVITY ->
                com.ai.assistance.operit.api.chat.llmprovider.AntigravityTransport(manager, "").models()
            com.ai.assistance.operit.data.api.AccountProvider.CLAUDE -> try {
                com.ai.assistance.operit.api.chat.llmprovider.ModelListFetcher.getModelsList(
                    context, manager.validAccount().accessToken, defaultEndpoint(provider), provider,
                ).getOrThrow()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Subscription accounts do not always list their models; fall back to the known list.
                com.ai.assistance.operit.data.api.ClaudeOAuthProtocol.SUBSCRIPTION_MODELS
                    .map { com.ai.assistance.operit.data.model.ModelOption(id = it, name = it) }
            }
        }
    }

    /** Packages that use the app's ChatGPT login instead of a key. */
    private val CHATGPT_PACKAGES = setOf("codex_draw", "codex_search")

    /** Packages that use the app's Grok account login instead of a key. */
    private val GROK_PACKAGES = setOf("grok_draw", "grok_video", "grok_search")

    fun type(action: String): String = runCatching { JSONObject(action).optString("type") }.getOrDefault("")

    /**
     * An approved card that can no longer be carried out as it was shown; [message] tells the user
     * why and what to do, in their language, and the card shows it instead of "try again".
     */
    class Problem(message: String) : IllegalStateException(message)

    /** The approval needs the user to type an API key before it can be approved. */
    fun needsSecret(action: String): Boolean =
        runCatching {
            JSONObject(action).let {
                when (it.optString("type")) {
                    CREATE_MODEL, VOICE_PROFILE -> it.optBoolean("needs_key")
                    UPDATE_MODEL_KEY -> true
                    else -> false
                }
            }
        }.getOrDefault(false)

    /** The key typed on this card goes into a voice profile rather than a model configuration. */
    fun secretForVoice(action: String): Boolean = type(action) == VOICE_PROFILE

    /** The user picks the models on the sheet, from the provider's own list, before approving. */
    fun picksModels(action: String): Boolean = type(action) == CREATE_MODEL

    /** Approving needs the user's fingerprint or screen lock: letting Orbit use a password or passkey they saved. */
    fun needsDeviceCheck(action: String): Boolean = type(action) == OrbitVaultAllow.ACTION

    /** The model request inside [action], for the sheet; null for any other action. */
    fun modelRequestOf(action: String): ModelRequest? =
        runCatching { JSONObject(action).takeIf { it.optString("type") == CREATE_MODEL }?.let(::modelRequest) }.getOrNull()

    /**
     * The provider's model names, asked with [key] (empty for a server without one). Only the app
     * holds the key; it never reaches Orbit.
     */
    suspend fun fetchModels(context: Context, provider: ApiProviderType, endpoint: String, key: String,
        customHeaders: Map<String, String> = emptyMap()): List<String> =
        // The account store is encrypted and read from disk, so the lookup stays off the main thread.
        (if (provider in SIGN_IN_PROVIDERS) withContext(kotlinx.coroutines.Dispatchers.IO) { accountModels(context, provider) }
        else com.ai.assistance.operit.api.chat.llmprovider.ModelListFetcher
            .getModelsList(context, key.trim(), endpoint, provider, customHeaders = customHeaders).getOrThrow())
            .map { it.id.trim() }.filter { it.isNotEmpty() }.distinct()

    fun packageManager(context: Context): PackageManager =
        PackageManager.getInstance(context, AIToolHandler.getInstance(context))

    /**
     * The package files [paths] stand for: a file as it is, a folder as the package files right in
     * it. Throws with the reason for a path that cannot be used.
     */
    fun packageFiles(paths: List<String>): List<File> {
        val files = LinkedHashSet<File>()
        paths.forEach { raw ->
            val file = File(raw.trim()).let { runCatching { it.canonicalFile }.getOrDefault(it) }
            require(file.exists()) { "Not found: $raw" }
            require(file.canRead()) { "Cannot read: $raw" }
            if (file.isDirectory) {
                val inside = file.listFiles()?.filter { it.isFile && it.extension.lowercase() in PACKAGE_EXTENSIONS }
                    ?.sortedBy { it.name.lowercase() }.orEmpty()
                require(inside.isNotEmpty()) { "No package files (.js, .ts, .hjson, .toolpkg) right inside $raw" }
                files += inside
            } else {
                require(file.extension.lowercase() in PACKAGE_EXTENSIONS) {
                    "$raw is not a package file; use .js, .ts, .hjson or .toolpkg"
                }
                files += file
            }
            require(files.size <= MAX_ITEMS) { "More than $MAX_ITEMS package files; ask for fewer at a time" }
        }
        // Imported files are kept by file name, so two with the same name would overwrite each other.
        val clash = files.groupBy { it.name.lowercase() }.filterValues { it.size > 1 }.keys
        require(clash.isEmpty()) { "Files with the same name: ${clash.joinToString()}; ask for them in separate requests" }
        val big = files.filter { it.length() > MAX_FILE_BYTES }
        require(big.isEmpty()) {
            "Too large to import (over ${MAX_FILE_BYTES / 1024 / 1024} MB): ${big.joinToString { it.name }}"
        }
        require(files.sumOf { it.length() } <= MAX_TOTAL_BYTES) {
            "These files are over ${MAX_TOTAL_BYTES / 1024 / 1024} MB together; ask for fewer at a time"
        }
        return files.toList()
    }

    /**
     * What [file] takes once read: its size, or for a .toolpkg (a zip) what it really unpacks to,
     * counted by reading it. Stops counting past [limit]; a file it cannot read counts as too big.
     */
    private fun loadedSize(file: File, limit: Long): Long {
        if (!file.name.endsWith(".toolpkg", ignoreCase = true)) return file.length()
        return runCatching {
            var total = 0L
            val buffer = ByteArray(64 * 1024)
            java.util.zip.ZipInputStream(file.inputStream().buffered()).use { zip ->
                while (zip.nextEntry != null) {
                    while (true) {
                        val n = zip.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > limit) return@runCatching total
                    }
                }
            }
            total
        }.getOrDefault(Long.MAX_VALUE)
    }

    fun importAction(packages: List<String>, files: List<File>): String = JSONObject()
        .put("type", IMPORT_PACKAGES)
        .put("packages", JSONArray(packages))
        .put("files", JSONArray(files.map { it.absolutePath }))
        .toString()

    /** The request as the user reads it on the card: exactly what will be imported. */
    fun importDetail(context: Context, packages: List<Pair<String, String>>, files: List<File>, reason: String): String =
        buildString {
            if (packages.isNotEmpty()) {
                append(context.getString(R.string.orbit_approval_import_from_app))
                packages.forEach { (name, title) ->
                    append("\n• ").append(if (title.isBlank() || title == name) name else "$title ($name)")
                }
            }
            if (files.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                append(context.getString(R.string.orbit_approval_import_from_files))
                files.forEach { append("\n• ").append(it.absolutePath) }
            }
            if (reason.isNotBlank()) append("\n\n").append(context.getString(R.string.orbit_approval_reason, reason.trim()))
        }

    fun toggleAction(on: List<String>, off: List<String>): String = JSONObject()
        .put("type", TOGGLE_PACKAGES)
        .put("on", JSONArray(on))
        .put("off", JSONArray(off))
        .toString()

    fun toggleMcpAction(on: List<String>, off: List<String>): String = JSONObject()
        .put("type", TOGGLE_MCP)
        .put("on", JSONArray(on))
        .put("off", JSONArray(off))
        .toString()

    /** Includes dependencies that also need switching on, so the card covers every change. */
    fun toggleDetail(context: Context, on: List<Pair<String, String>>, off: List<Pair<String, String>>,
        reason: String): String = buildString {
        fun section(label: Int, packages: List<Pair<String, String>>) {
            if (packages.isEmpty()) return
            if (isNotEmpty()) append("\n\n")
            append(context.getString(label))
            packages.forEach { (name, title) ->
                append("\n• ").append(if (title.isBlank() || title == name) name else "$title ($name)")
            }
        }
        section(R.string.orbit_approval_toggle_on, on)
        section(R.string.orbit_approval_toggle_off, off)
        if (reason.isNotBlank()) append("\n\n").append(context.getString(R.string.orbit_approval_reason, reason.trim()))
    }

    data class ModelRequest(
        val name: String,
        val provider: ApiProviderType,
        val endpoint: String,
        val models: List<String>,
        val useAs: String,
        val needsKey: Boolean,
    )

    fun skillsAction(show: List<String>, hide: List<String>): String = JSONObject()
        .put("type", TOGGLE_SKILLS)
        .put("show", JSONArray(show))
        .put("hide", JSONArray(hide))
        .toString()

    fun skillsDetail(context: Context, show: List<String>, hide: List<String>, reason: String): String = buildString {
        fun section(label: Int, skills: List<String>) {
            if (skills.isEmpty()) return
            if (isNotEmpty()) append("\n\n")
            append(context.getString(label))
            skills.forEach { append("\n• ").append(it) }
        }
        section(R.string.orbit_approval_skills_show, show)
        section(R.string.orbit_approval_skills_hide, hide)
        if (reason.isNotBlank()) append("\n\n").append(context.getString(R.string.orbit_approval_reason, reason.trim()))
    }

    /** Shows or hides this Orbit's own skills for itself; a skill gone since the request is skipped. */
    private suspend fun toggleSkills(context: Context, orbit: OrbitProfile, action: JSONObject, english: Boolean): String =
        withContext(kotlinx.coroutines.Dispatchers.IO) {
        fun list(key: String) = action.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) }.distinct() }.orEmpty()
        val show = list("show")
        val hide = list("hide")
        require(show.isNotEmpty() || hide.isNotEmpty()) { "No skills to switch" }
        require(show.size + hide.size <= MAX_ITEMS && show.intersect(hide.toSet()).isEmpty()) { "Invalid skill switch request" }
        val space = OrbitMemoryScope.ensureInitialized(context, orbit)
        val repository = com.ai.assistance.operit.data.skill.SkillRepository.forMemorySpace(context, space)
        val available = repository.getAvailableSkillPackages().keys
        val visibility = repository.skillVisibilityPreferences
        val shown = mutableListOf<String>()
        val hidden = mutableListOf<String>()
        val unchanged = linkedMapOf<String, String>()
        val learned = com.ai.assistance.operit.data.preferences.LearnedSkillRepository(context, space)
        suspend fun apply(name: String, visible: Boolean) {
            when {
                name !in available -> unchanged[name] = if (english) "no such skill any more" else "这个技能已经不在了"
                visibility.isSkillVisibleToAi(name) == visible -> unchanged[name] =
                    if (english) "already ${if (visible) "shown" else "hidden"}" else "原本就${if (visible) "显示" else "隐藏"}"
                else -> {
                    // Shown with the user's approval: out of the archive first, so a grade still pending
                    // can no longer switch it back off.
                    if (visible) learned.unarchive(name)
                    visibility.setSkillVisibleToAi(name, visible)
                    if (visible) shown += name else hidden += name
                }
            }
        }
        show.forEach { apply(it, true) }
        hide.forEach { apply(it, false) }
        if (shown.isNotEmpty() || hidden.isNotEmpty()) OrbitPackages.refreshPromptWhenIdle(context, orbit)
        val parts = mutableListOf<String>()
        if (english) {
            if (shown.isNotEmpty()) parts += "Now shown to you: ${shown.joinToString()}. Find them with orbit_skills and load with use_package."
            if (hidden.isNotEmpty()) parts += "Now hidden from you: ${hidden.joinToString()}. Do not load them any more."
            unchanged.forEach { (name, why) -> parts += "Unchanged $name: $why." }
        } else {
            if (shown.isNotEmpty()) parts += "已对你显示：${shown.joinToString("、")}。用 orbit_skills 找到后用 use_package 加载。"
            if (hidden.isNotEmpty()) parts += "已对你隐藏：${hidden.joinToString("、")}。不要再加载它们。"
            unchanged.forEach { (name, why) -> parts += "$name 没变：$why。" }
        }
        parts.joinToString("\n")
        }

    fun modelAction(m: ModelRequest): String = JSONObject()
        .put("type", CREATE_MODEL)
        .put("name", m.name)
        .put("provider", m.provider.name)
        .put("endpoint", m.endpoint)
        .put("models", JSONArray(m.models))
        .put("use_as", m.useAs)
        .put("needs_key", m.needsKey)
        .toString()

    private fun modelRequest(action: JSONObject): ModelRequest = ModelRequest(
        action.getString("name"),
        checkNotNull(ApiProviderType.fromProviderTypeId(action.getString("provider"))) { "Unknown provider" },
        action.getString("endpoint"),
        action.optJSONArray("models")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty(),
        action.optString("use_as", USE_NONE),
        action.optBoolean("needs_key"),
    )

    fun modelDetail(context: Context, m: ModelRequest, reason: String): String = buildString {
        append(context.getString(R.string.orbit_approval_model_name, m.name))
        when (m.useAs) {
            USE_MAIN -> append("\n").append(context.getString(R.string.orbit_approval_model_use_main))
            USE_ASSISTANT -> append("\n").append(context.getString(R.string.orbit_approval_model_use_assistant))
        }
        append("\n").append(context.getString(R.string.orbit_approval_model_provider, m.provider.name))
        append("\n").append(context.getString(R.string.orbit_approval_model_endpoint, m.endpoint))
        append("\n").append(
            if (m.models.isEmpty()) context.getString(R.string.orbit_approval_model_models_pick)
            else context.getString(R.string.orbit_approval_model_models_suggested, m.models.joinToString(", "))
        )
        if (m.needsKey) append("\n").append(context.getString(R.string.orbit_approval_model_key))
        if (reason.isNotBlank()) append("\n\n").append(context.getString(R.string.orbit_approval_reason, reason.trim()))
    }

    /** At most this many models the user can pick for one configuration. */
    const val MAX_PICKED_MODELS = 50

    /**
     * Carries out an approved [approval]'s action and says what happened. [models] are the models
     * the user picked on the sheet for a new model configuration.
     */
    suspend fun run(context: Context, orbit: OrbitProfile, approval: OrbitApprovals.Approval, secret: String?,
        models: List<String>? = null, always: Boolean = false): String {
        val action = JSONObject(approval.action)
        val english = LocaleUtils.usesEnglishPrompt(context)
        return when (action.optString("type")) {
            OrbitConnectorSend.RUN_TOOL -> OrbitConnectorSend.run(context, orbit, approval, action, english, always)
            OrbitHookVault.ACTION -> OrbitHookVault.run(context, orbit, action, english, always)
            OrbitVaultAllow.ACTION -> OrbitVaultAllow.run(context, orbit, approval.chatId, action, always)
            IMPORT_PACKAGES -> importPackages(context, orbit, action, english)
            TOGGLE_PACKAGES -> togglePackages(context, orbit, action, english)
            TOGGLE_MCP -> toggleMcp(context, orbit, action, english)
            USE_MODEL -> OrbitModelSwitch.run(context, orbit, action, english)
            com.ai.assistance.operit.core.tools.OrbitNetworkTools.ACTION ->
                com.ai.assistance.operit.core.tools.OrbitNetworkTools.applyApproved(context, orbit, action, english)
            INSTALL_COMPONENTS -> OrbitComponents.start(context, orbit, approval.chatId, action, english)
            CHANGE_SETTINGS -> com.ai.assistance.operit.core.tools.OrbitSettingsTools.applyApproved(context, orbit, action)
            TOGGLE_SKILLS -> toggleSkills(context, orbit, action, english)
            UPDATE_MODEL_KEY -> updateModelKey(context, orbit, action, secret, english)
            VOICE_PROFILE -> OrbitVoiceProfiles.apply(context, orbit.id, action, secret, english)
            WEIXIN_DISCONNECT -> {
                OrbitWeixin.disconnect(context, orbit.id)
                if (english) "WeChat is disconnected; messages sent there no longer reach you. The \"WeChat\" side chat and its history stay."
                else "微信已断开，用户在微信里发的消息不会再送到你这里。「微信」侧聊和记录都还在。"
            }
            CREATE_MODEL -> {
                val asked = modelRequest(action)
                val picked = models.orEmpty().map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                require(picked.size <= MAX_PICKED_MODELS && picked.all { it.length <= 120 }) { "Too many models picked" }
                val request = if (picked.isNotEmpty()) asked.copy(models = picked) else asked
                require(request.models.isNotEmpty()) { "No model picked" }
                createModel(context, orbit, approval.id, request, secret, english)
            }
            else -> error("Unknown approval action")
        }
    }

    private val existsMessage = Regex("A package with name '([^']+)' already exists")
    private val importLock = kotlinx.coroutines.sync.Mutex()
    private val importedMessage = Regex("^Successfully imported (?:toolpkg|package): (\\S+)")

    private suspend fun importPackages(context: Context, orbit: OrbitProfile, action: JSONObject, english: Boolean): String {
        val manager = packageManager(context)
        fun list(key: String) = action.optJSONArray(key)?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
        val wanted = LinkedHashSet(list("packages"))
        val fileProblems = LinkedHashMap<String, String>()
        val paths = list("files")
        // The files may have grown since the request was made; check them all before importing any.
        val total = paths.sumOf { File(it).length() }
        require(total <= MAX_TOTAL_BYTES) {
            "The files are now over ${MAX_TOTAL_BYTES / 1024 / 1024} MB together; nothing was imported"
        }
        // Imported files are stored by file name: one already there from another package is not replaced.
        val store = manager.externalPackagesFolder()
        fun taken(p: String): Boolean {
            val target = File(store, File(p).name)
            return target.exists() && runCatching { target.canonicalPath != File(p).canonicalPath }.getOrDefault(true)
        }
        // One import at a time, so two approvals cannot write the same file name at once.
        // One budget for the whole request, counted by what each file unpacks to.
        var left = MAX_TOTAL_BYTES
        importLock.withLock { paths.forEach { path ->
            val size = if (File(path).length() > MAX_FILE_BYTES) Long.MAX_VALUE else loadedSize(File(path), left)
            val tooBig = size > left
            if (!tooBig) left -= size
            val message = if (tooBig) "Too large (over ${MAX_TOTAL_BYTES / 1024 / 1024} MB unpacked for one request)"
                else if (taken(path)) "The app already has a package file named ${File(path).name}; if it is the same " +
                    "package, import it by name from orbit_packages list, otherwise rename this file"
                else runCatching { manager.addPackageFileFromExternalStorage(path) }
                    .getOrElse { it.message ?: it.toString() }
            val after = manager.getAvailablePackages()
            // The name this file brought in, from the importer's own answer: another import running at
            // the same time must not slip its packages into this approval.
            val named = (importedMessage.find(message) ?: existsMessage.find(message))?.groupValues?.get(1)
            // A plugin brings its parts in; Orbit takes the parts, never the plugin itself.
            fun parts(name: String) = if (manager.isToolPkgContainer(name)) {
                after.keys.filter { it != name && manager.toolPkgContainerOf(it) == name }
            } else listOf(name)
            val names = named?.takeIf { it in after }?.let(::parts).orEmpty()
            if (names.isEmpty()) fileProblems[File(path).name] = message.lineSequence().first().take(160)
            wanted += names.filterNot { manager.isToolPkgContainer(it) }
        } }
        val had = OrbitPackages.state(context, orbit.id).imported
        val already = wanted.filter { it in had }
        val toImport = wanted - had
        val result = if (toImport.isEmpty()) OrbitPackages.ImportResult(emptySet(), emptyMap())
            else OrbitPackages.importSelected(context, orbit.id, manager, toImport)
        val unavailable = toImport.filter { it !in result.added && it !in result.failed }
        if (result.added.isNotEmpty()) OrbitPackages.refreshPromptWhenIdle(context, orbit)
        // What the new packages still need before they work.
        val available = manager.getAvailablePackages()
        val env = EnvPreferences.getInstance(context)
        val needKeys = result.added.mapNotNull { name ->
            val saved = OrbitVault.packageEnv(context, orbit.id, name)
            val missing = available[name]?.env.orEmpty()
                .filter { it.required && it.name.isNotBlank() }
                .map { it.name.trim() }
                .filter { saved[it].isNullOrEmpty() && env.getEnv(it).isNullOrEmpty() }
            missing.takeIf { it.isNotEmpty() }?.let { "$name (${it.joinToString()})" }
        }
        val needLogin = (result.added + already).filter { it in CHATGPT_PACKAGES }
        val signedIn = CodexAuthPreferences.getInstance(context).currentState() != null
        val needGrok = (result.added + already).filter { it in GROK_PACKAGES }
            .takeUnless { signedIn(context, ApiProviderType.GROK_ACCOUNT) }.orEmpty()
        val parts = mutableListOf<String>()
        if (english) {
            if (result.added.isNotEmpty()) parts += "Imported and switched on: ${result.added.joinToString()}."
            if (already.isNotEmpty()) parts += "Already imported: ${already.joinToString()}."
            result.failed.forEach { (name, e) -> parts += "Not imported $name: ${e.message.orEmpty().take(160)}" }
            if (unavailable.isNotEmpty()) parts += "Not available to import: ${unavailable.joinToString()}."
            fileProblems.forEach { (file, why) -> parts += "Could not import $file: $why" }
            if (needKeys.isNotEmpty()) parts += "Still need a key: ${needKeys.joinToString("; ")}."
            if (needLogin.isNotEmpty() && !signedIn) parts += "Need the ChatGPT login: ${needLogin.joinToString()}."
            if (needGrok.isNotEmpty()) parts += "Need the Grok account login (orbit_vault request_account_login provider=grok): ${needGrok.joinToString()}."
            if (parts.isEmpty()) parts += "Nothing was imported."
        } else {
            if (result.added.isNotEmpty()) parts += "已导入并打开：${result.added.joinToString("、")}。"
            if (already.isNotEmpty()) parts += "原本就有：${already.joinToString("、")}。"
            result.failed.forEach { (name, e) -> parts += "$name 没导入：${e.message.orEmpty().take(160)}" }
            if (unavailable.isNotEmpty()) parts += "这些没法导入：${unavailable.joinToString("、")}。"
            fileProblems.forEach { (file, why) -> parts += "$file 没导入：$why" }
            if (needKeys.isNotEmpty()) parts += "还缺密钥：${needKeys.joinToString("；")}。"
            if (needLogin.isNotEmpty() && !signedIn) parts += "需要登录 ChatGPT：${needLogin.joinToString("、")}。"
            if (needGrok.isNotEmpty()) parts += "需要登录 Grok 账号（orbit_vault request_account_login provider=grok）：${needGrok.joinToString("、")}。"
            if (parts.isEmpty()) parts += "什么都没导入。"
        }
        return parts.joinToString("\n")
    }

    private suspend fun toggleMcp(context: Context, orbit: OrbitProfile, action: JSONObject, english: Boolean): String {
        fun list(key: String) = action.optJSONArray(key)?.let { a ->
            (0 until a.length()).map { a.getString(it) }.distinct()
        }.orEmpty()
        val on = list("on")
        val off = list("off")
        require((on.isNotEmpty() || off.isNotEmpty()) && on.intersect(off.toSet()).isEmpty()) { "Invalid MCP switch request" }
        val known = OrbitMcp.configured(context).keys
        val gone = (on + off).filter { it !in known }
        val before = OrbitMcp.enabled(context, orbit.id)
        val after = OrbitMcp.set(context, orbit.id, on.filter { it in known }, off.filter { it in known })
        val opened = after - before
        val closed = before - after
        if (opened.isNotEmpty() || closed.isNotEmpty()) OrbitPackages.refreshPromptWhenIdle(context, orbit)
        val parts = mutableListOf<String>()
        if (english) {
            if (opened.isNotEmpty()) parts += "MCP switched on: ${opened.joinToString()}. Load one with use_package when you need it; it starts then if it is not running."
            if (closed.isNotEmpty()) parts += "MCP switched off: ${closed.joinToString()}. Do not use these any more."
            if (gone.isNotEmpty()) parts += "No longer set up in the app, unchanged: ${gone.joinToString()}."
            if (parts.isEmpty()) parts += "Nothing changed; they were already in that state."
        } else {
            if (opened.isNotEmpty()) parts += "已打开 MCP：${opened.joinToString("、")}。需要时用 use_package 加载，没启动会在那时启动。"
            if (closed.isNotEmpty()) parts += "已关闭 MCP：${closed.joinToString("、")}。不要再用它们。"
            if (gone.isNotEmpty()) parts += "主程序里已没有这些 MCP，未改动：${gone.joinToString("、")}。"
            if (parts.isEmpty()) parts += "没有变化，原本就是这个状态。"
        }
        return parts.joinToString("\n")
    }

    private suspend fun togglePackages(context: Context, orbit: OrbitProfile, action: JSONObject, english: Boolean): String {
        fun list(key: String) = action.optJSONArray(key)?.let { a ->
            (0 until a.length()).map { a.getString(it) }.distinct()
        }.orEmpty()
        val on = list("on")
        val off = list("off")
        val allowedEnabled = on.toSet()
        require(on.isNotEmpty() || off.isNotEmpty()) { "No packages to switch" }
        require(on.size + off.size <= MAX_ITEMS && on.intersect(off.toSet()).isEmpty()) { "Invalid package switch request" }
        val manager = packageManager(context)
        val opened = linkedSetOf<String>()
        val closed = linkedSetOf<String>()
        val unchanged = linkedMapOf<String, String>()
        fun why(e: Exception): String = when (e) {
            is OrbitPackages.RequiredException -> if (english) "always on; cannot switch off" else "始终开着，不能关闭"
            is OrbitPackages.NotImportedException -> if (english) "no longer imported" else "已不在导入列表里"
            is OrbitPackages.StillNeededException -> if (english) "still needed by ${e.dependents.joinToString()}"
                else "仍被这些包依赖：${e.dependents.joinToString("、")}"
            else -> e.message.orEmpty().take(160)
        }
        // A dependency requested off with its dependents is retried after they have been switched off.
        suspend fun switch(name: String, enable: Boolean, waiting: Set<String> = emptySet()): Boolean {
            try {
                val before = OrbitPackages.state(context, orbit.id)
                when {
                    !enable && name in OrbitPackages.REQUIRED -> throw OrbitPackages.RequiredException(name)
                    name !in before.imported -> throw OrbitPackages.NotImportedException(name)
                    (name in before.enabled) == enable -> if (name !in opened && name !in closed) {
                        unchanged[name] = if (english) "already ${if (enable) "on" else "off"}"
                            else "原本就${if (enable) "开着" else "关着"}"
                    }
                    name !in manager.getAvailablePackages() -> unchanged[name] =
                        if (english) "package is no longer available" else "工具包已不可用"
                    else -> {
                        val added = OrbitPackages.setEnabled(context, orbit.id, manager, name, enable, allowedEnabled)
                        if (enable) opened += added - before.enabled else closed += name
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is OrbitPackages.StillNeededException && e.dependents.any { it in waiting }) return false
                unchanged[name] = why(e)
            }
            return true
        }
        try {
            val waiting = off.toMutableSet()
            while (waiting.isNotEmpty()) {
                val completed = waiting.filter { switch(it, false, waiting - it) }
                if (completed.isEmpty()) {
                    waiting.forEach { switch(it, false) }
                    break
                }
                waiting.removeAll(completed.toSet())
            }
            on.forEach { switch(it, true) }
        } finally {
            if (opened.isNotEmpty() || closed.isNotEmpty()) OrbitPackages.refreshPromptWhenIdle(context, orbit)
        }
        val parts = mutableListOf<String>()
        if (english) {
            if (opened.isNotEmpty()) parts += "Switched on: ${opened.joinToString()}. Load the packages you need with use_package."
            if (closed.isNotEmpty()) parts += "Switched off: ${closed.joinToString()}. Do not use these packages any more."
            unchanged.forEach { (name, reason) -> parts += "Unchanged $name: $reason." }
        } else {
            if (opened.isNotEmpty()) parts += "已打开：${opened.joinToString("、")}。需要使用的包先用 use_package 加载。"
            if (closed.isNotEmpty()) parts += "已关闭：${closed.joinToString("、")}。不要再使用这些包。"
            unchanged.forEach { (name, reason) -> parts += "$name 没变：$reason。" }
        }
        return parts.joinToString("\n")
    }

    fun keyAction(configId: String, name: String): String = JSONObject()
        .put("type", UPDATE_MODEL_KEY).put("config_id", configId).put("config_name", name).toString()

    fun keyDetail(context: Context, name: String, provider: String, endpoint: String, models: List<String>,
        roles: List<String>, reason: String): String = buildString {
        append(context.getString(R.string.orbit_approval_key_config, name, provider))
        if (endpoint.isNotEmpty()) append("\n").append(context.getString(R.string.orbit_approval_model_endpoint, endpoint))
        if (models.isNotEmpty()) append("\n").append(context.getString(R.string.orbit_approval_key_models,
            models.take(5).joinToString("、") + if (models.size > 5) " …" else ""))
        if (roles.isNotEmpty()) append("\n").append(context.getString(R.string.orbit_approval_key_in_use, roles.joinToString("、")))
        append("\n").append(context.getString(R.string.orbit_approval_key_note))
        if (reason.isNotBlank()) append("\n\n").append(context.getString(R.string.orbit_approval_reason, reason.trim()))
    }

    /**
     * Tries the key the user typed on every model of this configuration that Orbit uses (or its
     * first model when Orbit uses none), and only puts it into the configuration when all of them
     * answer. A wrong key, or one without access to the model Orbit talks with, is never saved.
     */
    private suspend fun updateModelKey(context: Context, orbit: OrbitProfile, action: JSONObject, secret: String?,
        english: Boolean): String {
        val key = secret?.trim().orEmpty()
        require(key.isNotEmpty()) { "API key missing" }
        require(key.length <= 4000) { "API key too long" }
        val configs = ModelConfigManager(context)
        configs.initializeIfNeeded()
        val id = action.getString("config_id")
        val before = checkNotNull(configs.getModelConfig(id)) {
            if (english) "That model configuration was deleted" else "这个模型配置已经被删掉了"
        }
        require(!ApiProviderType.isRetiredId(before.apiProviderTypeId)) {
            com.ai.assistance.operit.api.chat.llmprovider.AIServiceFactory.retiredProviderMessage(
                context, checkNotNull(ApiProviderType.fromProviderTypeId(before.apiProviderTypeId)))
        }
        require(!before.useMultipleApiKeys) {
            if (english) "This configuration uses several keys now; change them in the model settings" else "这个配置现在用的是多个密钥，请到模型配置页里改"
        }
        val models = getModelList(before.modelName)
        val name = action.optString("config_name").ifEmpty { before.name }
        if (models.isEmpty()) {
            return if (english) "Did not change the key of \"$name\": it has no models to test the new key with. The old key is unchanged."
            else "没有换「$name」的密钥：它还没有模型，没法用新密钥试聊。旧密钥保持不变。"
        }
        val mine = OrbitModelPreferences(context).current(orbit.id)
        val tested = listOfNotNull(mine.main, mine.assistant, mine.multimodal)
            .filter { it.configId == id }.map { it.modelName }.filter { it in models }.distinct()
            .ifEmpty { listOf(models.first()) }
        for (model in tested) {
            val failed = try {
                OrbitSetup.checkModel(context.applicationContext, configs, before.copy(apiKey = key), models.indexOf(model), null) {
                    (if (key.length >= 6) it.replace(key, "***") else it).take(200)
                }
                null
            } catch (e: OrbitSetup.SetupException) {
                OrbitSetup.describe(context, e.problem)
            }
            if (failed != null) {
                return if (english) {
                    "Did not change the key of \"$name\": $model did not answer a test message with the new key: $failed " +
                        "The new key was not saved; the old key is unchanged."
                } else {
                    "没有换「$name」的密钥：用新密钥试聊 $model 没通过：$failed 新密钥没有保存，旧密钥保持不变。"
                }
            }
        }
        configs.updateSingleApiKey(id, key)
        runCatching { com.ai.assistance.operit.api.chat.EnhancedAIService.refreshAllServices(context.applicationContext) }
        val passed = tested.joinToString(if (english) ", " else "、")
        return if (english) {
            "Saved the new API key the user typed for the model configuration \"$name\". $passed answered a test message, so the key works."
        } else {
            "已为模型配置「$name」存好用户亲手填的新 API 密钥。$passed 通过了试聊，密钥能用。"
        }
    }

    private suspend fun createModel(context: Context, orbit: OrbitProfile, approvalId: String, m: ModelRequest,
        secret: String?, english: Boolean): String {
        // A card approved before the update may still name a removed provider: nothing is created.
        require(!m.provider.isRetired) {
            com.ai.assistance.operit.api.chat.llmprovider.AIServiceFactory.retiredProviderMessage(context, m.provider)
        }
        val key = secret?.trim().orEmpty()
        require(!m.needsKey || key.isNotEmpty()) { "API key missing" }
        require(key.length <= 4000) { "API key too long" }
        val configs = ModelConfigManager(context)
        configs.initializeIfNeeded()
        // Named after the approval, so saying yes again after a crash fills in the same config.
        val id = "orbit-${orbit.id.take(8)}-$approvalId"
        val existed = configs.getAllConfigSummaries().any { it.id == id }
        if (!existed) configs.createConfig(m.name, id)
        var auto = ModelAutoConfig.Result(emptyList(), emptyList())
        // Why the model was not put to use: it did not answer a short test.
        var failed: String? = null
        // Anything after the config exists that fails, or a cancel, takes the config away again.
        try {
            configs.updateModelConfig(id, key, m.endpoint, m.models.joinToString(","), m.provider)
            auto = ModelAutoConfig.fill(context, id)
            val first = m.models.first()
            // A model put to use must answer a short test first; otherwise it is kept but not used.
            if (m.useAs == USE_MAIN || m.useAs == USE_ASSISTANT) {
                val full = checkNotNull(configs.getModelConfig(id)) { "The model configuration could not be read" }
                failed = try {
                    OrbitSetup.checkModel(context.applicationContext, configs, full, 0, null) {
                        (if (key.length >= 6) it.replace(key, "***") else it).take(200)
                    }
                    null
                } catch (e: OrbitSetup.SetupException) {
                    OrbitSetup.describe(context, e.problem)
                }
            }
            if (failed == null) when (m.useAs) {
                USE_MAIN -> OrbitModelPreferences(context).update(orbit.id) { it.copy(main = OrbitModelRef(id, first)) }
                USE_ASSISTANT -> OrbitModelPreferences(context).update(orbit.id) { it.copy(assistant = OrbitModelRef(id, first)) }
            }
        } catch (e: Throwable) {
            if (!existed) withContext(NonCancellable) { runCatching { configs.deleteConfig(id) } }
            throw e
        }
        val first = m.models.first()
        return if (english) {
            "Added the model configuration \"${m.name}\" (${m.provider.name}, ${m.endpoint}, models ${m.models.joinToString()})" +
                (if (key.isNotEmpty()) " with the API key the user typed" else "") + "." + autoConfigNote(auto, m.models, true) +
                if (failed != null) " $first did not answer a test message, so it was not put to use; your models are unchanged. $failed"
                else when (m.useAs) {
                    USE_MAIN -> " It is now your main model, $first. If replies fail, tell the user to switch back in Orbit settings > Models."
                    USE_ASSISTANT -> " It is now your assistant model, $first."
                    else -> " It is not in use yet; the user can pick it in Orbit settings > Models."
                }
        } else {
            "已新建模型配置「${m.name}」（${m.provider.name}，${m.endpoint}，模型 ${m.models.joinToString("、")}）" +
                (if (key.isNotEmpty()) "，API 密钥是用户亲手填的" else "") + "。" + autoConfigNote(auto, m.models, false) +
                if (failed != null) "但 $first 没通过试聊，所以没有换上，原来的模型不变。$failed"
                else when (m.useAs) {
                    USE_MAIN -> "已设为你的主模型 $first。要是回复出错，请用户到 Orbit 设置 > 模型 换回去。"
                    USE_ASSISTANT -> "已设为你的辅助模型 $first。"
                    else -> "还没启用，用户可以在 Orbit 设置 > 模型 里选它。"
                }
        }
    }

    /**
     * What the model catalog filled in for [models], told plainly so Orbit knows whether a model's
     * protocol and picture support were set or left at the defaults.
     */
    fun autoConfigNote(result: ModelAutoConfig.Result, models: List<String>, english: Boolean): String {
        val unknown = models.filter { it !in result.protocols && it !in result.images }
        return if (english) buildString {
            if (result.protocols.isNotEmpty()) append(" Request protocol (and how thinking strength is sent) set from the model catalog for ${result.protocols.joinToString()}.")
            if (result.images.isNotEmpty()) append(" Reads pictures, per the catalog: ${result.images.joinToString()}.")
            if (unknown.isNotEmpty() && result.protocols.isEmpty() && result.images.isEmpty())
                append(" The model catalog does not list ${unknown.joinToString()}, so protocol and picture support stay at the defaults; the user can change them in the app's model settings.")
        } else buildString {
            if (result.protocols.isNotEmpty()) append("已按模型目录配好请求协议（含思考强度的传法）：${result.protocols.joinToString("、")}。")
            if (result.images.isNotEmpty()) append("按目录能看图：${result.images.joinToString("、")}。")
            if (unknown.isNotEmpty() && result.protocols.isEmpty() && result.images.isEmpty())
                append("模型目录里没有 ${unknown.joinToString("、")}，协议和看图能力保持默认，用户可以在应用的模型设置里改。")
        }
    }

    /** Providers Orbit may add, for the tool's list. Sign-in accounts need the user signed in first. */
    fun providers(): List<String> = ApiProviderType.values().filter { it.isOffered }.map { it.name }

    fun defaultEndpoint(provider: ApiProviderType): String = ApiProviderConfigs.getDefaultApiEndpoint(provider)

    fun requiresKey(provider: ApiProviderType, endpoint: String): Boolean =
        ApiProviderConfigs.requiresApiKey(provider, endpoint)

    fun splitModels(text: String): List<String> = getModelList(text.replace('\n', ',')).distinct()
}
