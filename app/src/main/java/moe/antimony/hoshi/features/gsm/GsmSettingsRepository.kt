package moe.antimony.hoshi.features.gsm

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

internal class GsmSettingsRepository(
    private val dataStore: DataStore<Preferences>,
) {
    val settings: Flow<GsmSettings> =
        dataStore.data.map { preferences -> preferences.toGsmSettings() }

    suspend fun update(transform: (GsmSettings) -> GsmSettings) {
        dataStore.edit { preferences ->
            val next = transform(preferences.toGsmSettings())
            preferences[KEY_ENABLED] = next.enabled
            preferences[KEY_BASE_URL] = next.baseUrl.trim()
            preferences[KEY_AUTO_SYNC_ON_CLOSE] = next.autoSyncOnClose
            preferences[KEY_AUTO_SYNC_ON_STARTUP] = next.autoSyncOnStartup
        }
    }

    private fun Preferences.toGsmSettings(): GsmSettings = GsmSettings(
        enabled = this[KEY_ENABLED] ?: false,
        baseUrl = this[KEY_BASE_URL] ?: "",
        autoSyncOnClose = this[KEY_AUTO_SYNC_ON_CLOSE] ?: true,
        autoSyncOnStartup = this[KEY_AUTO_SYNC_ON_STARTUP] ?: true,
    )

    private companion object {
        val KEY_ENABLED = booleanPreferencesKey("gsmEnabled")
        val KEY_BASE_URL = stringPreferencesKey("gsmBaseUrl")
        val KEY_AUTO_SYNC_ON_CLOSE = booleanPreferencesKey("gsmAutoSyncOnClose")
        val KEY_AUTO_SYNC_ON_STARTUP = booleanPreferencesKey("gsmAutoSyncOnStartup")
    }
}

private val Context.gsmSettingsDataStore by preferencesDataStore(name = "gsm-settings")

internal fun Context.gsmSettingsRepository(): GsmSettingsRepository =
    GsmSettingsRepository(gsmSettingsDataStore)
