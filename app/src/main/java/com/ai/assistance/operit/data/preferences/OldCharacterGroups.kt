package com.ai.assistance.operit.data.preferences

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONObject

private val Context.characterGroupDataStore by preferencesDataStore(name = "character_groups")

/** What is left of the role groups made before group chats were removed. */
object OldCharacterGroups {
    private val GROUP_IDS = stringSetPreferencesKey("character_group_list")
    private val ACTIVE_GROUP_ID = stringPreferencesKey("active_character_group_id")

    /** Group names by group id: the groups' chats are still listed under them. */
    fun namesFlow(context: Context): Flow<Map<String, String>> =
        context.applicationContext.characterGroupDataStore.data
            .map { preferences ->
                preferences[GROUP_IDS].orEmpty().mapNotNull { id ->
                    val raw = preferences[stringPreferencesKey("character_group_${id}_data")]
                    val name = runCatching { JSONObject(raw.orEmpty()).optString("name") }.getOrNull()
                    name?.takeIf { it.isNotBlank() }?.let { id to it }
                }.toMap()
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.Default)

    /**
     * A group that was active when groups were removed left its look applied to the app, where the next
     * edit of the look would save it over the card's own. [activateCard] puts the card's back, once.
     */
    suspend fun leaveActiveGroup(context: Context, activateCard: suspend () -> Unit) {
        val store = context.applicationContext.characterGroupDataStore
        if (store.data.first()[ACTIVE_GROUP_ID].isNullOrBlank()) return
        activateCard()
        store.edit { it.remove(ACTIVE_GROUP_ID) }
    }
}
