package com.ai.assistance.operit.ui.features.settings.screens.theme

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.NonRestartableComposable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.ui.features.settings.components.SettingsSearchFocus
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.ui.features.settings.sections.SaveThemeSettingsAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

internal data class ThemeSettingsShared(
    val context: android.content.Context,
    val preferencesManager: UserPreferencesManager,
    val displayPreferencesManager: DisplayPreferencesManager,
    val scope: CoroutineScope,
    val activePrompt: ActivePrompt,
    val activeCharacterCard: CharacterCard?,
    val activeThemeTargetName: String?,
    val activeThemeTargetAvatarUri: String?,
    val saveThemeSettingsWithCharacterCard: SaveThemeSettingsAction,
)

@OptIn(ExperimentalMaterial3Api::class)
@NonRestartableComposable
@Composable
internal fun ThemeSettingsContent() {
    val context = LocalContext.current
    val preferencesManager = remember { UserPreferencesManager.getInstance(context) }
    val displayPreferencesManager = remember { DisplayPreferencesManager.getInstance(context) }
    val scope = rememberCoroutineScope()
    val characterCardManager = remember { CharacterCardManager.getInstance(context) }
    val activePromptManager = remember { ActivePromptManager.getInstance(context) }

    val activePrompt by activePromptManager.activePromptFlow.collectAsState(
        initial = ActivePrompt.CharacterCard(CharacterCardManager.DEFAULT_CHARACTER_CARD_ID),
    )
    val activeCharacterCard by remember(activePrompt) {
        characterCardManager.getCharacterCardFlow(activePrompt.id)
    }.collectAsState(initial = null)

    ThemeSettingsContentEditor(
        preferencesManager = preferencesManager,
        displayPreferencesManager = displayPreferencesManager,
        scope = scope,
        activePrompt = activePrompt,
        activeCharacterCard = activeCharacterCard,
    )
}

@Composable
internal fun ThemeSettingsContentEditor(
    preferencesManager: UserPreferencesManager,
    displayPreferencesManager: DisplayPreferencesManager,
    scope: CoroutineScope,
    activePrompt: ActivePrompt,
    activeCharacterCard: CharacterCard?,
) {
    val context = LocalContext.current
    val activeCardAvatarUri by remember(activeCharacterCard?.id) {
        activeCharacterCard?.id?.let { preferencesManager.getAiAvatarForCharacterCardFlow(it) }
            ?: flowOf(null)
    }.collectAsState(initial = null)
    val hasBackgroundImage by preferencesManager.useBackgroundImage.collectAsState(initial = false)
    val cardColors = CardDefaults.cardColors(
        containerColor = settingsCardColor(hasBackgroundImage),
    )
    // A settings search result opens the tab that holds the option.
    val searchTab = remember { themeSettingsTabForSearch(context, SettingsSearchFocus.peek()) }
    var selectedThemeTab by remember { mutableStateOf(searchTab ?: ThemeSettingsTab.BASIC) }
    var saveToast by remember { mutableStateOf<ThemeSettingsToast?>(null) }
    val scrollState = rememberScrollState()
    val activeThemeTargetName = activeCharacterCard?.name
    val activeThemeTargetAvatarUri = activeCardAvatarUri

    fun saveThemeToActiveTarget() {
        scope.launch {
            activeCharacterCard?.id?.let {
                preferencesManager.saveCurrentThemeToCharacterCard(it)
            }
        }
    }

    fun saveThemeSettingsWithCharacterCard(saveAction: suspend () -> Unit) {
        scope.launch {
            saveAction()
            saveThemeToActiveTarget()
        }
    }

    val shared = ThemeSettingsShared(
        context = context,
        preferencesManager = preferencesManager,
        displayPreferencesManager = displayPreferencesManager,
        scope = scope,
        activePrompt = activePrompt,
        activeCharacterCard = activeCharacterCard,
        activeThemeTargetName = activeThemeTargetName,
        activeThemeTargetAvatarUri = activeThemeTargetAvatarUri,
        saveThemeSettingsWithCharacterCard = ::saveThemeSettingsWithCharacterCard,
    )

    Box(modifier = Modifier.fillMaxSize()) {
        ThemeSettingsTabbedContent(
            selectedTab = selectedThemeTab,
            onSelectedTabChange = { selectedThemeTab = it },
            scrollState = scrollState,
            modifier = Modifier.fillMaxSize(),
            basicContent = {
                ThemeSettingsBasicTab(
                    shared = shared,
                    cardColors = cardColors,
                    onShowSaveSuccessMessage = { saveToast = ThemeSettingsToast(R.string.theme_saved) },
                )
            },
            backgroundContent = {
                ThemeSettingsBackgroundTab(
                    shared = shared,
                    cardColors = cardColors,
                    scrollState = scrollState,
                    onShowSaveSuccessMessage = { saveToast = ThemeSettingsToast(R.string.theme_saved) },
                )
            },
            chatContent = {
                ThemeSettingsChatTab(
                    shared = shared,
                    cardColors = cardColors,
                )
            },
            inputContent = {
                ThemeSettingsInputTab(
                    shared = shared,
                    cardColors = cardColors,
                    onShowSaveSuccessMessage = { saveToast = ThemeSettingsToast(R.string.theme_saved) },
                )
            },
            interfaceContent = {
                ThemeSettingsInterfaceTab(
                    shared = shared,
                    cardColors = cardColors,
                    onShowSaveSuccessMessage = { saveToast = ThemeSettingsToast(R.string.theme_saved) },
                )
            },
            footerContent = {
                ThemeSettingsFooter(
                    onReset = {
                        scope.launch {
                            preferencesManager.resetThemeSettings()
                            activeCharacterCard?.id?.let { preferencesManager.deleteCharacterCardTheme(it) }
                            saveToast = ThemeSettingsToast(R.string.theme_reset_done)
                        }
                    },
                )
            },
        )

        ThemeSettingsToastHost(
            toast = saveToast,
            onDismiss = { saveToast = null },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 24.dp),
        )
    }
}
