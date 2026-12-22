package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.preferences.OrbitProfile
import org.json.JSONObject

/**
 * Orbit asking to use a password, two-step key or passkey the user saved themselves (added, imported, or
 * saved from another app). The user allows it once on a card, with their fingerprint or screen lock; from then on
 * Orbit uses it like its own, until the user turns it off in the vault. A passkey can also be allowed
 * for one sign-in only ([OrbitPasskeyGrants]).
 */
internal object OrbitVaultAllow {
    const val ACTION = "vault_allow"

    /** Whether [action] offers "allow once" next to "always allow": a passkey, unless it is always allowed already. */
    fun offersAlways(action: String): Boolean = passkeyAction(action)?.optBoolean("check") == false

    private fun passkeyAction(action: String): JSONObject? = runCatching {
        JSONObject(action).takeIf { it.optString("type") == ACTION && it.optString("kind") == OrbitVault.PASSKEY }
    }.getOrNull()

    /**
     * Puts the card in [chatId] for [entry], or returns the same open card when asked again. For a passkey
     * the user always allows, it asks only that they confirm the next sign-in, which some sites want.
     */
    suspend fun ask(context: Context, orbit: OrbitProfile, chatId: String, entry: OrbitVault.Entry): OrbitApprovals.Approval {
        val totp = entry.kind == OrbitVault.TOTP
        val passkey = entry.kind == OrbitVault.PASSKEY
        val check = passkey && OrbitVault.usableByOrbit(entry)
        // The account is shown masked, as in Orbit's own list: the card's text is also told to Orbit.
        val account = OrbitVault.masked(entry.username).ifEmpty { "—" }
        val detail = if (passkey) passkeyDetail(context, entry, account, check) else context.getString(
            when {
                totp -> R.string.orbit_vault_allow_detail_totp
                entry.envName.isNotEmpty() && entry.appPackage.isNotEmpty() -> R.string.orbit_vault_allow_detail_env_app
                entry.envName.isNotEmpty() -> R.string.orbit_vault_allow_detail_env
                entry.appPackage.isNotEmpty() -> R.string.orbit_vault_allow_detail_app
                else -> R.string.orbit_vault_allow_detail
            },
            orbit.name, entry.site, account)
        // Only the entry and its version are kept with the card (the approval list is a plain file):
        // a yes covers this entry exactly as shown, and nothing once it was edited.
        val action = JSONObject().put("type", ACTION).put("entry", entry.id).put("saved_at", entry.savedAt)
            .apply { if (totp || passkey) put("kind", entry.kind) }.apply { if (check) put("check", true) }.toString()
        return OrbitApprovals.request(context, orbit.id, chatId,
            context.getString(when {
                totp -> R.string.orbit_vault_allow_title_totp
                check -> R.string.orbit_vault_allow_title_passkey_check
                passkey -> R.string.orbit_vault_allow_title_passkey
                else -> R.string.orbit_vault_allow_title
            }, orbit.name, entry.site).take(OrbitApprovals.MAX_TITLE),
            detail.take(OrbitApprovals.MAX_DETAIL), action)
    }

    /**
     * The user said yes (after their fingerprint or screen lock); [always] counts for a passkey only,
     * the others are always allowed for good. A yes for one sign-in is for [chatId], which asked.
     * The result is shown to the user and told to Orbit.
     */
    suspend fun run(context: Context, orbit: OrbitProfile, chatId: String, action: JSONObject, always: Boolean): String {
        if (action.optString("kind") == OrbitVault.PASSKEY) return allowPasskey(context, orbit, chatId, action, always)
        val totp = action.optString("kind") == OrbitVault.TOTP
        return if (OrbitVault.allowIfUnchanged(context, orbit.id, action.getString("entry"), action.getLong("saved_at")))
            context.getString(if (totp) R.string.orbit_vault_allow_done_totp else R.string.orbit_vault_allow_done, orbit.name)
        else context.getString(if (totp) R.string.orbit_vault_allow_changed_totp else R.string.orbit_vault_allow_changed)
    }

    private fun passkeyDetail(context: Context, entry: OrbitVault.Entry, account: String, check: Boolean): String =
        context.getString(if (check) R.string.orbit_vault_allow_detail_passkey_check else R.string.orbit_vault_allow_detail_passkey,
            entry.site, account)

    /**
     * A waiting passkey request's text with the account in full, for the screen only: two accounts of a
     * site can look the same masked. Null when the request is something else or the passkey is gone.
     */
    suspend fun detailForUser(context: Context, orbit: OrbitProfile, approval: OrbitApprovals.Approval): String? {
        val action = passkeyAction(approval.action)?.takeIf { approval.pending } ?: return null
        val entry = OrbitVault.entries(context, orbit.id)
            .firstOrNull { it.id == action.optString("entry") && it.savedAt == action.optLong("saved_at") } ?: return null
        val name = entry.username.ifBlank { entry.passkey?.displayName.orEmpty() }.trim().replace(Regex("\\s+"), " ")
        return passkeyDetail(context, entry, name.ifBlank { "—" }, action.optBoolean("check"))
    }

    private suspend fun allowPasskey(context: Context, orbit: OrbitProfile, chatId: String, action: JSONObject, always: Boolean): String {
        val id = action.getString("entry")
        val savedAt = action.getLong("saved_at")
        val entry = OrbitVault.entries(context, orbit.id)
            .firstOrNull { it.id == id && it.savedAt == savedAt && it.kind == OrbitVault.PASSKEY }
        if (entry == null || always && !OrbitVault.allowIfUnchanged(context, orbit.id, id, savedAt)) {
            return context.getString(R.string.orbit_vault_allow_changed_passkey)
        }
        // Either way the user just confirmed the sign-in Orbit is at, with this account.
        OrbitPasskeyGrants.allowOnce(orbit.id, chatId, entry)
        return context.getString(if (always) R.string.orbit_vault_allow_done_passkey
            else R.string.orbit_vault_allow_done_passkey_once, orbit.name)
    }
}
