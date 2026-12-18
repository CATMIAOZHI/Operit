package com.ai.assistance.operit.util

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * Operit opens any file, so an APK view intent would otherwise ask the user to pick between the
 * system installer and Operit itself. When the system resolves APKs to one installer (such as
 * InstallerX the user set as default), that installer is used; otherwise the phone's own (system)
 * installer. The chosen one must name the APK type itself, so an app that only opens any file,
 * such as another Operit build, is never taken for it; among system apps one naming the APK type
 * comes before a file manager. A phone with no system app for APKs (or a failed query) gets the
 * intent unchanged, and may show the system's picker.
 */
object ApkInstallIntent {
    private const val APK_TYPE = "application/vnd.android.package-archive"

    fun toInstaller(context: Context, intent: Intent): Intent {
        val own = context.packageName
        val pm = context.packageManager
        runCatching {
            val candidates = pm.queryIntentActivities(
                intent, PackageManager.MATCH_DEFAULT_ONLY or PackageManager.GET_RESOLVED_FILTER,
            ).filter { it.activityInfo.packageName != own }
            // The system's picker (when nothing is preferred) is no candidate, so it is passed over.
            val default = pm.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo
            val chosen = candidates.firstOrNull {
                default != null && it.activityInfo.packageName == default.packageName &&
                    it.activityInfo.name == default.name && it.filter.namesApkType()
            }?.activityInfo
            if (chosen != null) {
                intent.setClassName(chosen.packageName, chosen.name)
            } else {
                val system = candidates.filter {
                    (it.activityInfo.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                }
                (system.firstOrNull { it.filter.namesApkType() } ?: system.firstOrNull())
                    ?.let { intent.setPackage(it.activityInfo.packageName) }
            }
        }
        return intent
    }

    /** An installer names the APK type itself; an app that opens any file only says star-slash-star. */
    private fun IntentFilter?.namesApkType(): Boolean =
        this != null && (0 until countDataTypes()).any { getDataType(it) == APK_TYPE }
}
