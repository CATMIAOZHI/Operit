package com.ai.assistance.operit.core.config

object DistributionConfig {
    const val OWNER = "CATMIAOZHI"
    const val SOURCE_REPOSITORY = "orbit"
    const val NIGHTLY_REPOSITORY = "OperitNightlyRelease"

    const val PROJECT_URL = "https://github.com/CATMIAOZHI/orbit"
    const val WEBSITE_URL = "https://orbit.waterraincat.com"
    const val ISSUES_URL = "$PROJECT_URL/issues"
    const val UPSTREAM_PROJECT_URL = "https://github.com/AAswordman/Operit"
    const val HELP_URL = "https://github.com/CATMIAOZHI/orbit/tree/main"
    const val SCRIPT_GUIDE_URL =
        "https://github.com/CATMIAOZHI/orbit/blob/main/docs/SCRIPT_DEV_SKILL.md"
    const val EXECUTABLE_INSTALLER_URL =
        "https://raw.githubusercontent.com/CATMIAOZHI/orbit/main/tools/sandboxpackage_dev_install_or_update.js"
    const val PLUGIN_DENYLIST_POINTER_URL =
        "https://raw.githubusercontent.com/CATMIAOZHI/orbit/main/distribution/plugin-denylist/latest.json"
    const val DISABLED_ANNOUNCEMENT_POINTER_URL =
        "https://announcements.operit.disabled.invalid/latest.json"

    /** The terminal project this build points at; injected into the terminal module at startup. */
    const val TERMINAL_OWNER = "CATMIAOZHI"
    const val TERMINAL_REPOSITORY = "OperitTerminal"
}
