package dev.openvalet.glasses.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.IOException
import java.util.UUID

private val Context.glassesSettingsStore: DataStore<Preferences> by preferencesDataStore(name = "glasses_settings")

/** App settings in DataStore `glasses_settings`. The constructor does no I/O; loading runs in [scope]. */
class SettingsRepository(context: Context, scope: CoroutineScope) {
    private val store = context.applicationContext.glassesSettingsStore

    val settings: StateFlow<GlassesSettings> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map { prefs -> SettingsMapper.fromMap(prefs.asMap().mapKeys { it.key.name }) }
        .stateIn(scope, SharingStarted.Eagerly, GlassesSettings())

    suspend fun update(f: (GlassesSettings) -> GlassesSettings) {
        store.edit { prefs ->
            val current = SettingsMapper.fromMap(prefs.asMap().mapKeys { it.key.name })
            val next = SettingsMapper.toMap(f(current))
            SETTINGS_KEYS.forEach { prefs.remove(it) }
            next.forEach { (k, v) -> prefs.put(k, v) }
        }
    }

    /** A UUID created once per install (`hello.device_id`). */
    suspend fun deviceId(): String {
        store.data.first()[DEVICE_ID]?.let { return it }
        var id = ""
        store.edit { prefs ->
            id = prefs[DEVICE_ID] ?: UUID.randomUUID().toString().also { prefs[DEVICE_ID] = it }
        }
        return id
    }

    private fun MutablePreferences.put(key: String, value: Any) {
        when (value) {
            is String -> this[stringPreferencesKey(key)] = value
            is Int -> this[intPreferencesKey(key)] = value
            is Boolean -> this[booleanPreferencesKey(key)] = value
            is Float -> this[floatPreferencesKey(key)] = value
            else -> error("unsupported settings value type for $key")
        }
    }

    private companion object {
        val DEVICE_ID = stringPreferencesKey("device_id")
        val SETTINGS_KEYS: List<Preferences.Key<*>> = listOf(
            stringPreferencesKey(SettingsMapper.HOSTS),
            intPreferencesKey(SettingsMapper.PORT),
            stringPreferencesKey(SettingsMapper.NAME),
        )
    }
}
