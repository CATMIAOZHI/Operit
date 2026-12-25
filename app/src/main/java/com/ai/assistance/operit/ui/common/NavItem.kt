package com.ai.assistance.operit.ui.common

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.automirrored.filled.Help
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tune
import androidx.compose.ui.graphics.vector.ImageVector
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.common.dynamicui.CardIcons

// 应用导航项
sealed class NavItem(val route: String, val titleResId: Int, val icon: ImageVector) {
        object AssistantConfig :
                NavItem("assistant_config", R.string.nav_assistant_config, Icons.Default.Tune)
        object Settings : NavItem("settings", R.string.nav_settings, Icons.Default.Settings)
        object ToolPermissions :
                NavItem("tool_permissions", R.string.tool_permissions, Icons.Default.Security)
        object UserPreferencesSettings :
                NavItem(
                        "user_preferences_settings",
                        R.string.user_preferences_settings,
                        Icons.Default.Face
                )
        object ChatHistorySettings :
                NavItem(
                        "chat_history_settings",
                        R.string.chat_history_settings,
                        Icons.Default.History
                )
        object Packages : NavItem("packages", R.string.nav_packages, Icons.Default.Extension)
        object MemoryBase :
                NavItem("memory_base", R.string.nav_memory_base, Icons.Default.Storage)
        object About : NavItem("about", R.string.nav_about, Icons.Default.Info)
        object Help : NavItem("help", R.string.nav_help, Icons.AutoMirrored.Filled.Help)
        object Orbit :
                NavItem(
                        "orbit",
                        R.string.nav_orbit,
                        CardIcons.get("lucide:orbit") ?: Icons.Default.Face
                )
}
