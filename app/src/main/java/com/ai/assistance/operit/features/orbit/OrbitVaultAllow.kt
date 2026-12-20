package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import org.json.JSONObject

/**
 * Orbit asking to use a password the user saved themselves (added, imported, or saved from another
 * app). The user allows it once on a card, with their fingerprint or screen lock; from then on
 * Orbit uses it like its own, until the user turns it off in the vault.
 */
internal object OrbitVaultAllow {
    const val ACTION = "vault_allow"

    /** Puts the card in [chatId] for [entry], or returns the same open card when asked again. */
    suspend fun ask(context: Context, orbit: OrbitProfile, chatId: String, entry: OrbitVault.Entry): OrbitApprovals.Approval {
        val detail = context.getString(
            when {
                entry.envName.isNotEmpty() && entry.appPackage.isNotEmpty() -> R.string.orbit_vault_allow_detail_env_app
                entry.envName.isNotEmpty() -> R.string.orbit_vault_allow_detail_env
                entry.appPackage.isNotEmpty() -> R.string.orbit_vault_allow_detail_app
                else -> R.string.orbit_vault_allow_detail
            },
            // The account is shown masked, as in Orbit's own list: the card's text is also told to Orbit.
            orbit.name, entry.site, OrbitVault.masked(entry.username).ifEmpty { "—" })
        // Only the entry and its version are kept with the card (the approval list is a plain file):
        // a yes covers this login exactly as shown, and nothing once it was edited.
        val action = JSONObject().put("type", ACTION).put("entry", entry.id).put("saved_at", entry.savedAt).toString()
        return OrbitApprovals.request(context, orbit.id, chatId,
            context.getString(R.string.orbit_vault_allow_title, orbit.name, entry.site).take(OrbitApprovals.MAX_TITLE),
            detail.take(OrbitApprovals.MAX_DETAIL), action)
    }

    /** The user said yes (after their fingerprint or screen lock). The result is shown to the user and told to Orbit. */
    suspend fun run(context: Context, orbit: OrbitProfile, action: JSONObject): String =
        if (OrbitVault.allowIfUnchanged(context, orbit.id, action.getString("entry"), action.getLong("saved_at")))
            context.getString(R.string.orbit_vault_allow_done, orbit.name)
        else context.getString(R.string.orbit_vault_allow_changed)
}
