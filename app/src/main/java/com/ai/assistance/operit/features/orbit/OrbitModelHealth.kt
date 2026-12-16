package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.ModelConfigSummary
import com.ai.assistance.operit.data.model.multimodalCapabilitiesForModel
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.OrbitModelPreferences
import com.ai.assistance.operit.data.preferences.OrbitModelRef
import com.ai.assistance.operit.data.preferences.OrbitModelSettings
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.withContext

/**
 * Which of an Orbit's model choices are gone (their configuration or model deleted, or the provider
 * retired), and which Orbits use a configuration, so deleting one can say what it breaks.
 */
internal object OrbitModelHealth {
    const val MAIN = "main"
    const val ASSISTANT = "assistant"
    const val MULTIMODAL = "multimodal"

    fun valid(ref: OrbitModelRef?, summaries: List<ModelConfigSummary>): Boolean {
        if (ref == null) return false
        val summary = summaries.firstOrNull { it.id == ref.configId } ?: return false
        return !ApiProviderType.isRetiredId(summary.apiProviderTypeId) &&
            ref.resolveIndex(summary.modelName, summary.apiProviderTypeId) >= 0
    }

    /** Whether [ref]'s model is set to see images; false when it cannot be found. */
    suspend fun seesImages(configs: ModelConfigManager, ref: OrbitModelRef): Boolean {
        val config = configs.getModelConfig(ref.configId) ?: return false
        val index = ref.resolveIndex(config.modelName, config.apiProviderTypeId)
        return index >= 0 && config.multimodalCapabilitiesForModel(index).image
    }

    /**
     * Whether the multimodal model is ever turned to, as [OrbitModels.mappingForOrbit] does: a model
     * for image work that works but cannot see images, unless the user chose it there in advanced mode.
     */
    suspend fun needsMultimodal(settings: OrbitModelSettings, summaries: List<ModelConfigSummary>,
        seesImages: suspend (OrbitModelRef) -> Boolean): Boolean =
        listOf(FunctionType.IMAGE_RECOGNITION, FunctionType.UI_CONTROLLER).any { function ->
            val selected = settings.selection(function)
            val explicit = settings.advanced && function.name in settings.overrides
            !explicit && selected != null && valid(selected, summaries) && !seesImages(selected)
        }

    /**
     * The choices in use, by role: main, assistant, each override with advanced on (a [FunctionType]
     * name), and the multimodal model while it is turned to.
     */
    suspend fun choices(settings: OrbitModelSettings, summaries: List<ModelConfigSummary>,
        seesImages: suspend (OrbitModelRef) -> Boolean): List<Pair<String, OrbitModelRef>> =
        listOfNotNull(settings.main?.let { MAIN to it }, settings.assistant?.let { ASSISTANT to it }) +
            (if (settings.advanced) settings.overrides.toList() else emptyList()) +
            listOfNotNull(settings.multimodal?.takeIf { needsMultimodal(settings, summaries, seesImages) }?.let { MULTIMODAL to it })

    /** Roles whose model is gone. */
    suspend fun broken(settings: OrbitModelSettings, summaries: List<ModelConfigSummary>,
        seesImages: suspend (OrbitModelRef) -> Boolean): List<String> =
        choices(settings, summaries, seesImages).filter { (_, ref) -> !valid(ref, summaries) }.map { it.first }.distinct()

    /**
     * Roles that must see images but whose model, still there, cannot (its image ability turned
     * off after it was chosen), where [OrbitModels.mappingForOrbit] then refuses: an image function
     * chosen in advanced mode, and the multimodal model while it is turned to.
     */
    suspend fun blind(settings: OrbitModelSettings, summaries: List<ModelConfigSummary>,
        seesImages: suspend (OrbitModelRef) -> Boolean): List<String> {
        val explicit = if (!settings.advanced) emptyList() else
            listOf(FunctionType.IMAGE_RECOGNITION, FunctionType.UI_CONTROLLER).mapNotNull { function ->
                settings.overrides[function.name]?.takeIf { valid(it, summaries) && !seesImages(it) }?.let { function.name }
            }
        val multimodal = settings.multimodal?.takeIf {
            valid(it, summaries) && needsMultimodal(settings, summaries, seesImages) && !seesImages(it)
        }?.let { MULTIMODAL }
        return explicit + listOfNotNull(multimodal)
    }

    /**
     * What stops an Orbit's models from working: the main or assistant model never chosen
     * ([missing]), the roles whose model is gone ([broken]), and those whose model can no longer
     * see the images they are for ([blind]). The multimodal model left unchosen is not counted: it
     * is only needed for pictures, and many never choose one.
     */
    data class Status(
        val missing: List<String> = emptyList(),
        val broken: List<String> = emptyList(),
        val blind: List<String> = emptyList(),
    ) {
        val ok get() = missing.isEmpty() && broken.isEmpty() && blind.isEmpty()
    }

    fun missing(settings: OrbitModelSettings): List<String> =
        listOfNotNull(MAIN.takeIf { settings.main == null }, ASSISTANT.takeIf { settings.assistant == null })

    // The last status read per Orbit, so a page shown again starts from it instead of an empty
    // status and does not move its content when the read comes in.
    private val lastKnown = java.util.concurrent.ConcurrentHashMap<String, Status>()

    fun lastKnown(orbitId: String): Status = lastKnown[orbitId] ?: Status()

    /**
     * [Status] of [orbitId]'s models as they change. Nothing is reported before the Orbit's models
     * are first set up (they are copied on first use), nor when they cannot be read: the models
     * page is where that shows.
     */
    fun observe(context: Context, orbitId: String): Flow<Status> {
        val app = context.applicationContext
        val configs = ModelConfigManager(app)
        return combine(OrbitModelPreferences(app).observe(orbitId), configs.configSummariesFlow) { settings, summaries ->
            if (settings == null) Status()
            else {
                // Each model's configuration is read once per check.
                val seen = HashMap<OrbitModelRef, Boolean>()
                val sees: suspend (OrbitModelRef) -> Boolean = { ref -> seen[ref] ?: seesImages(configs, ref).also { seen[ref] = it } }
                Status(missing(settings), broken(settings, summaries, sees), blind(settings, summaries, sees))
            }
        }.onEach { lastKnown[orbitId] = it }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)
            .catch { e ->
                if (e is kotlinx.coroutines.CancellationException) throw e
                com.ai.assistance.operit.util.AppLogger.w("OrbitModelHealth", "Could not check the models: ${e.message}")
                emit(Status())
            }
    }

    data class Use(val orbitName: String, val roles: List<String>)

    /** Per Orbit, the roles that use [configId], or only its [models] when given. */
    suspend fun users(context: Context, configId: String, models: Set<String>? = null): List<Use> = withContext(Dispatchers.Default) {
        val orbits = OrbitPreferences.getInstance(context).current().orbits.filter { !it.deleting }
        val preferences = OrbitModelPreferences(context)
        val configs = ModelConfigManager(context)
        val summaries = configs.getAllConfigSummaries()
        orbits.mapNotNull { orbit ->
            val settings = preferences.observe(orbit.id).first() ?: return@mapNotNull null
            val roles = choices(settings, summaries) { seesImages(configs, it) }
                .filter { (_, ref) -> ref.configId == configId && (models == null || ref.modelName in models) }
                .map { it.first }.distinct()
            if (roles.isEmpty()) null
            else Use(orbit.name.ifBlank { context.getString(R.string.nav_orbit) }, roles)
        }
    }

    fun roleTitle(role: String): Int = when (role) {
        MAIN -> R.string.orbit_model_main
        ASSISTANT -> R.string.orbit_model_assistant
        MULTIMODAL -> R.string.orbit_model_multimodal
        else -> functionTitle(FunctionType.entries.firstOrNull { it.name == role })
    }

    fun functionTitle(function: FunctionType?): Int = when (function) {
        FunctionType.PERMISSION_REVIEWER -> R.string.function_type_permission_reviewer
        FunctionType.PERMISSION_RISK_SCORER -> R.string.function_type_permission_risk_scorer
        FunctionType.TITLE_GENERATION -> R.string.function_type_title_generation
        FunctionType.MEMORY -> R.string.function_type_memory
        FunctionType.IMAGE_RECOGNITION -> R.string.function_type_image_recognition
        FunctionType.SUMMARY -> R.string.function_type_summary
        FunctionType.UI_CONTROLLER -> R.string.function_type_ui_controller
        FunctionType.TRANSLATION -> R.string.function_type_translation
        FunctionType.AUDIO_RECOGNITION -> R.string.function_type_audio_recognition
        FunctionType.VIDEO_RECOGNITION -> R.string.function_type_video_recognition
        else -> R.string.orbit_model_assistant
    }

    /** The roles, joined: "辅助模型、主模型". */
    fun roles(context: Context, roles: List<String>): String =
        roles.joinToString(context.getString(R.string.orbit_model_role_separator)) { context.getString(roleTitle(it)) }

    /** Each Orbit with its roles: "Rainy 的辅助模型、主模型；Sunny 的主模型". */
    fun describe(context: Context, uses: List<Use>): String =
        uses.joinToString(context.getString(R.string.orbit_model_user_separator)) {
            context.getString(R.string.orbit_model_user, it.orbitName, roles(context, it.roles))
        }
}
