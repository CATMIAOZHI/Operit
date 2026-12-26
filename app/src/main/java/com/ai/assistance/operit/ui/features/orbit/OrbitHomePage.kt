package com.ai.assistance.operit.ui.features.orbit

import android.widget.Toast
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.features.orbit.OrbitCompanion
import com.ai.assistance.operit.features.orbit.OrbitSetup
import com.ai.assistance.operit.ui.common.centeredMaxWidth
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitName
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsIconBadge
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.SettingsSectionTitle
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.ui.main.LaunchReveal
import com.ai.assistance.operit.ui.main.LocalTopBarActions
import com.ai.assistance.operit.ui.theme.FillsCaptionStrips
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "OrbitHomePage"

/** The pages that open over [OrbitHomePage]; none of them needs a running Orbit. */
private enum class OrbitHomeSubPage { MODEL_CONFIG, ROLE_CARDS, BACKUP, HELP, ABOUT, UPDATE_HISTORY }

/** While every Orbit is paused, the one shown and started again: the one that ran last, else the newest. */
internal val OrbitSettings.pausedOrbit: OrbitProfile?
    get() {
        if (activeOrbitId != null) return null
        val kept = orbits.filterNot { it.deleting }
        return kept.firstOrNull { it.id == lastPausedOrbitId } ?: kept.maxByOrNull { it.createdAt }
    }

/** Stands for the first Orbit being made, among the ids of the ones started again. */
private const val NEW_ORBIT = "new"

/**
 * The page while no Orbit runs. A paused Orbit keeps its own look here, with one button to go on;
 * without any Orbit it says what Orbit is and starts one. What is needed meanwhile (models, backup,
 * help, updates) opens as Orbit's own pages over it, so pausing never drops into the old app.
 */
@Composable
internal fun OrbitHomePage(
    settings: OrbitSettings,
    hasBackgroundImage: Boolean,
    /** The names of the pages open over this one, kept by the caller. */
    pageNames: String,
    onPageNames: (String) -> Unit,
    onOpenSetup: () -> Unit,
    /** The settings from before Orbit, for the few things only they have. */
    onOpenAppSettings: () -> Unit,
) {
    val context = LocalContext.current
    // Above the theme, which changes as the last Orbit goes: a deletion keeps running through that.
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<OrbitProfile?>(null) }
    var startingId by remember { mutableStateOf<String?>(null) }
    var removingId by remember { mutableStateOf<String?>(null) }
    // The Orbit at the top is the one being deleted: it stays there, so its row shows the progress.
    var removingShown by remember { mutableStateOf(false) }
    val idle = startingId == null && removingId == null
    // The chat page puts its buttons in the top bar; this page has none.
    val setTopBarActions = LocalTopBarActions.current
    LaunchedEffect(Unit) { setTopBarActions {} }
    // Pausing fades this page in where the chat was; under the launch mark it shows at once.
    val shown = remember { Animatable(if (LaunchReveal.covering.value) 1f else 0f) }
    LaunchedEffect(Unit) { shown.animateTo(1f, tween(180)) }

    val pages = remember(pageNames) {
        pageNames.split(',').mapNotNull { name -> OrbitHomeSubPage.entries.firstOrNull { it.name == name } }
    }
    fun push(page: OrbitHomeSubPage) {
        // A second tap while the page slides in does not open it twice.
        if (pages.lastOrNull() != page) onPageNames((pages + page).joinToString(",") { it.name })
    }
    fun pop() = onPageNames(pages.dropLast(1).joinToString(",") { it.name })

    fun start(orbitId: String, action: suspend () -> Unit) {
        if (startingId != null || removingId != null) return
        startingId = orbitId
        scope.launch {
            try {
                action()
            } catch (e: CancellationException) {
                // Starting an Orbit swaps this page for its chat, which cancels this scope. That is success.
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Could not start Orbit", e)
                Toast.makeText(context, context.getString(R.string.orbit_open_chat_failed), Toast.LENGTH_SHORT).show()
            }
            startingId = null
        }
    }

    fun remove(orbit: OrbitProfile) {
        if (startingId != null || removingId != null) return
        removingShown = settings.pausedOrbit?.id == orbit.id
        removingId = orbit.id
        scope.launch {
            try {
                OrbitCompanion.remove(context, orbit.id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Orbit deletion did not finish", e)
                Toast.makeText(context, context.getString(R.string.orbit_delete_incomplete), Toast.LENGTH_SHORT).show()
            } finally {
                removingId = null
                removingShown = false
            }
        }
    }

    val removingPaused = if (removingShown) settings.orbits.firstOrNull { it.id == removingId } else null
    val paused = removingPaused ?: settings.pausedOrbit
    val content: @Composable () -> Unit = {
        OrbitPushHost(
            entries = pages,
            onPop = { pop() },
            base = {
                Column(
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { alpha = shown.value }
                        // Outside the scroll, so nothing scrolls up into the see-through status bar.
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .verticalScroll(rememberScrollState())
                        .centeredMaxWidth(ORBIT_FORM_MAX_WIDTH)
                        .padding(horizontal = 16.dp, vertical = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp),
                ) {
                    val cardColor = settingsCardColor(hasBackgroundImage && settings.orbits.isEmpty())
                    if (paused != null) {
                        PausedOrbitHeader(
                            orbit = paused,
                            enabled = idle,
                            starting = startingId == paused.id,
                            removing = removingPaused != null,
                            onResume = { start(paused.id) { OrbitCompanion.resume(context, paused.id) } },
                        )
                    }
                    if (settings.orbits.isEmpty()) {
                        OrbitHeroCard(cardColor = cardColor)
                        // Starts with the main app's models and greets the user, like the setup page does.
                        // Without a model that can answer, the quick setup opens instead of an Orbit that cannot talk.
                        HomeButton(
                            text = stringResource(R.string.orbit_create), icon = "orbit", enabled = idle,
                            busy = startingId == NEW_ORBIT,
                            onClick = {
                                start(NEW_ORBIT) {
                                    if (OrbitSetup.existing(context) == null) onOpenSetup()
                                    else OrbitSetup.startWithExisting(context)
                                }
                            },
                        )
                    }
                    // Orbits from before there was only one, and one whose deletion is not finished.
                    val others = settings.orbits.filter { it.id != paused?.id }.sortedByDescending { it.createdAt }
                    if (others.isNotEmpty()) {
                        OtherOrbits(
                            orbits = others,
                            title = stringResource(
                                if (paused == null) R.string.orbit_section_my_orbits else R.string.orbit_section_other_orbits),
                            cardColor = cardColor,
                            cardsCovered = OrbitHomeSubPage.ROLE_CARDS in pages,
                            enabled = idle,
                            startingId = startingId,
                            removingId = removingId,
                            onResume = { orbit -> start(orbit.id) { OrbitCompanion.resume(context, orbit.id) } },
                            onDelete = { pendingDelete = it },
                        )
                    }
                    SettingsCard(backgroundColor = cardColor) {
                        if (settings.orbits.isEmpty()) {
                            HomeRow(R.string.orbit_setup_entry, "key-round", R.string.orbit_setup_entry_note, onOpenSetup)
                            SettingsRowDivider()
                        }
                        HomeRow(R.string.orbit_models_config_entry, "brain") { push(OrbitHomeSubPage.MODEL_CONFIG) }
                        SettingsRowDivider()
                        HomeRow(R.string.orbit_manage_role_cards, "square-user") { push(OrbitHomeSubPage.ROLE_CARDS) }
                        SettingsRowDivider()
                        HomeRow(R.string.orbit_backup_title, "database-backup") { push(OrbitHomeSubPage.BACKUP) }
                        SettingsRowDivider()
                        HomeRow(R.string.nav_help, "life-buoy") { push(OrbitHomeSubPage.HELP) }
                        SettingsRowDivider()
                        HomeRow(R.string.nav_about, "info") { push(OrbitHomeSubPage.ABOUT) }
                        SettingsRowDivider()
                        HomeRow(R.string.orbit_old_settings, "archive", R.string.orbit_old_settings_desc, onOpenAppSettings)
                    }
                    if (paused != null) {
                        SettingsCard(backgroundColor = cardColor) {
                            SettingsNavRow(
                                title = stringResource(R.string.orbit_delete_row, orbitName(paused)),
                                // The hint speaks of the only Orbit, so it is left out next to older ones.
                                subtitle = when {
                                    removingPaused != null -> stringResource(R.string.orbit_deleting)
                                    others.isEmpty() -> stringResource(R.string.orbit_paused_hint)
                                    else -> null
                                },
                                icon = orbitIcon("trash-2"),
                                destructive = true,
                                searchable = false,
                                trailing = if (removingPaused == null) null else {
                                    { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) }
                                },
                                onClick = { if (idle) pendingDelete = paused },
                            )
                        }
                    }
                }
            },
            page = { page ->
                // As wide as Orbit's other pages on a tablet, with this page hidden at the sides.
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    Box(readableWidth.fillMaxHeight()) {
                        when (page) {
                            OrbitHomeSubPage.MODEL_CONFIG -> OrbitModelConfigPage(onBack = ::pop)
                            OrbitHomeSubPage.ROLE_CARDS -> OrbitRoleCardsPage(onBack = ::pop)
                            OrbitHomeSubPage.BACKUP -> OrbitBackupSettingsPage(onBack = ::pop)
                            OrbitHomeSubPage.HELP -> OrbitHelpPage(onBack = ::pop)
                            OrbitHomeSubPage.ABOUT -> OrbitAboutPage(onBack = ::pop, startUpdate = false,
                                onUpdateStarted = {}, onOpenUpdateHistory = { push(OrbitHomeSubPage.UPDATE_HISTORY) })
                            OrbitHomeSubPage.UPDATE_HISTORY -> OrbitUpdateHistoryPage(onBack = ::pop)
                        }
                    }
                }
            },
        )
        pendingDelete?.let { orbit ->
            OrbitDeleteDialog(
                orbit = orbit,
                onDismiss = { pendingDelete = null },
                onConfirm = {
                    pendingDelete = null
                    remove(orbit)
                },
            )
        }
    }
    // An Orbit being deleted keeps its look until it is gone.
    val look = paused ?: settings.orbits.maxByOrNull { it.createdAt }
    if (look == null) {
        content()
    } else {
        CompositionLocalProvider(LocalOrbitName provides orbitName(look)) {
            OrbitAppearanceTheme(look) {
                FillsCaptionStrips(MaterialTheme.colorScheme.background)
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                    contentColor = MaterialTheme.colorScheme.onBackground,
                    content = content,
                )
            }
        }
    }
}

/** The paused Orbit itself: its picture and name, what pausing means, and the button to go on. */
@Composable
private fun PausedOrbitHeader(
    orbit: OrbitProfile,
    enabled: Boolean,
    starting: Boolean,
    removing: Boolean,
    onResume: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth().padding(top = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        OrbitAvatar(orbit = orbit, size = 112)
        Spacer(Modifier.height(16.dp))
        Text(
            text = orbitName(orbit),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.clip(RoundedCornerShape(50)).background(colors.surfaceVariant)
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon(if (removing) "trash-2" else "pause"), null, Modifier.size(14.dp), tint = colors.onSurfaceVariant)
            Spacer(Modifier.width(6.dp))
            Text(stringResource(if (removing) R.string.orbit_deleting else R.string.orbit_paused_state), style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant)
        }
        if (!removing) {
            Spacer(Modifier.height(16.dp))
            Text(
                text = stringResource(R.string.orbit_paused_note),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 16.dp),
            )
        }
        Spacer(Modifier.height(24.dp))
        HomeButton(stringResource(R.string.orbit_resume), "play", enabled = enabled, busy = starting, onClick = onResume)
    }
}

/** The page's one main action, in Orbit's dark pill. */
@Composable
private fun HomeButton(text: String, icon: String, enabled: Boolean, busy: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Button(
        enabled = enabled,
        onClick = onClick,
        shape = RoundedCornerShape(50),
        colors = ButtonDefaults.buttonColors(
            containerColor = colors.onSurface,
            contentColor = colors.surface,
            // Busy with this very action it stays as it is, with a turning mark; otherwise it is off.
            disabledContainerColor = if (busy) colors.onSurface else colors.onSurface.copy(alpha = 0.12f),
            disabledContentColor = if (busy) colors.surface else colors.onSurface.copy(alpha = 0.38f),
        ),
        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp, color = colors.surface)
        else Icon(orbitIcon(icon), contentDescription = null, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = MaterialTheme.typography.titleMedium)
    }
}

@Composable
private fun HomeRow(title: Int, icon: String, subtitle: Int? = null, onClick: () -> Unit) {
    SettingsNavRow(
        title = stringResource(title),
        subtitle = subtitle?.let { stringResource(it) },
        icon = orbitIcon(icon),
        searchable = false,
        onClick = onClick,
    )
}

@Composable
private fun OtherOrbits(
    orbits: List<OrbitProfile>,
    title: String,
    cardColor: Color,
    /** True while the role card page is open: the names are read again after. */
    cardsCovered: Boolean,
    enabled: Boolean,
    startingId: String?,
    removingId: String?,
    onResume: (OrbitProfile) -> Unit,
    onDelete: (OrbitProfile) -> Unit,
) {
    val context = LocalContext.current
    val cardManager = remember { CharacterCardManager.getInstance(context) }
    val cardIds by cardManager.characterCardListFlow.collectAsState(initial = emptyList())
    val cards by
        // Read again when the role card page closes, since a card renamed there keeps its id.
        produceState(initialValue = emptyList<CharacterCard>(), cardIds, cardsCovered) {
            if (cardsCovered) return@produceState
            value = withContext(Dispatchers.Default) { cardManager.getAllCharacterCards() }
        }
    Column {
        SettingsSectionTitle(text = title, icon = orbitIcon("orbit"))
        SettingsCard(backgroundColor = cardColor) {
            orbits.forEachIndexed { index, orbit ->
                if (index > 0) SettingsRowDivider()
                val card = cards.firstOrNull { it.id == orbit.sourceRoleCardId }
                OrbitRow(
                    orbit = orbit,
                    // New Orbits run under the default card; only older ones made from a role show it.
                    roleName = card?.name?.takeIf { orbit.sourceRoleCardId != CharacterCardManager.DEFAULT_CHARACTER_CARD_ID },
                    enabled = enabled,
                    starting = startingId == orbit.id,
                    removing = removingId == orbit.id,
                    onResume = { onResume(orbit) },
                    onDelete = { onDelete(orbit) },
                )
            }
        }
    }
}

@Composable
private fun OrbitRow(
    orbit: OrbitProfile,
    roleName: String?,
    enabled: Boolean,
    starting: Boolean,
    removing: Boolean,
    onResume: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OrbitAvatar(orbit = orbit, size = 44)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = orbitName(orbit),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // The role card only seeded this Orbit; once it is deleted there is nothing to show.
            if (orbit.deleting) {
                Text(
                    stringResource(if (removing) R.string.orbit_deleting else R.string.orbit_delete_incomplete),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (roleName != null) {
                Text(
                    text = stringResource(R.string.orbit_role_label, roleName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(enabled = enabled, onClick = onDelete) {
            Icon(
                imageVector = orbitIcon("trash-2"),
                contentDescription = stringResource(R.string.orbit_delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FilledTonalButton(enabled = enabled, onClick = if (orbit.deleting) onDelete else onResume) {
            if (starting || removing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(stringResource(if (orbit.deleting) R.string.orbit_retry_delete else R.string.orbit_resume))
        }
    }
}

@Composable
private fun OrbitHeroCard(cardColor: Color) {
    SettingsCard(backgroundColor = cardColor, contentPadding = PaddingValues(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SettingsIconBadge(
                icon = orbitIcon("orbit"),
                size = 56,
                containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(
                    text = stringResource(R.string.nav_orbit),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.orbit_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Text(text = stringResource(R.string.orbit_intro), style = MaterialTheme.typography.bodyLarge)
        Spacer(modifier = Modifier.height(14.dp))
        val pillars =
            listOf(
                Triple("contact-round", R.string.orbit_pillar_role_title, R.string.orbit_pillar_role_desc),
                Triple("brain", R.string.orbit_pillar_memory_title, R.string.orbit_pillar_memory_desc),
                Triple("heart-handshake", R.string.orbit_pillar_proactive_title, R.string.orbit_pillar_proactive_desc),
                Triple("calendar-clock", R.string.orbit_pillar_task_title, R.string.orbit_pillar_task_desc),
            )
        BoxWithConstraints {
            // Two columns fit a six-character title from about 260dp; narrower screens stack them.
            val columns = if (maxWidth < 260.dp) 1 else 2
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                pillars.chunked(columns).forEach { rowPillars ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowPillars.forEach { (icon, title, description) ->
                            PillarTile(
                                icon = icon,
                                title = stringResource(title),
                                description = stringResource(description),
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PillarTile(icon: String, title: String, description: String, modifier: Modifier = Modifier) {
    Column(
        modifier =
            modifier.clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                .padding(14.dp),
    ) {
        Icon(
            imageVector = orbitIcon(icon),
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}
