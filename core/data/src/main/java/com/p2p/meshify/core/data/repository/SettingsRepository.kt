package com.p2p.meshify.core.data.repository

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.preferencesDataStore
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

private val Context.dataStore by preferencesDataStore(name = "settings")

/**
 * Data layer implementation of Settings Repository.
 * Extended for MD3E - Central Source of Truth for all design variables.
 */
class SettingsRepository(
    private val context: Context,
    private val prefsStore: DataStore<Preferences> = context.dataStore
) : ISettingsRepository {

    companion object {
        val KEY_DISPLAY_NAME = stringPreferencesKey("display_name")
        val KEY_DEVICE_ID = stringPreferencesKey("device_id")
        val KEY_THEME_MODE = stringPreferencesKey("theme_mode")
        val KEY_DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val KEY_HAPTIC_FEEDBACK = booleanPreferencesKey("haptic_feedback")
        val KEY_NETWORK_VISIBLE = booleanPreferencesKey("network_visible")
        val KEY_AVATAR_HASH = stringPreferencesKey("avatar_hash")
        val KEY_SEED_COLOR = intPreferencesKey("seed_color")

        val KEY_BLE_ENABLED = booleanPreferencesKey("ble_enabled")
        val KEY_TRANSPORT_MODE = stringPreferencesKey("transport_mode")

        val KEY_ONBOARDING_COMPLETED = booleanPreferencesKey("onboarding_completed")

        val KEY_APP_LANGUAGE = stringPreferencesKey("app_language")
        val KEY_FONT_SIZE_SCALE = floatPreferencesKey("font_size_scale")
        val KEY_NOTIFICATIONS_ENABLED = booleanPreferencesKey("notifications_enabled")
        val KEY_NOTIFICATION_SOUND = booleanPreferencesKey("notification_sound")
        val KEY_NOTIFICATION_VIBRATE = booleanPreferencesKey("notification_vibrate")
    }

    override val displayName: Flow<String> = prefsStore.data.map { preferences ->
        preferences[KEY_DISPLAY_NAME] ?: "User_${preferences[KEY_DEVICE_ID]?.take(4) ?: "Unknown"}"
    }

    override val themeMode: Flow<ThemeMode> = prefsStore.data.map { preferences ->
        try {
            ThemeMode.valueOf(preferences[KEY_THEME_MODE] ?: "SYSTEM")
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Failed to read themeMode", e)
            ThemeMode.SYSTEM
        }
    }

    override val hapticFeedbackEnabled: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_HAPTIC_FEEDBACK] ?: true
    }

    override val dynamicColorEnabled: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_DYNAMIC_COLOR] ?: true
    }

    override val isNetworkVisible: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_NETWORK_VISIBLE] ?: true
    }

    override val avatarHash: Flow<String?> = prefsStore.data.map { preferences ->
        preferences[KEY_AVATAR_HASH]
    }

    override val seedColor: Flow<Int> = prefsStore.data.map { preferences ->
        preferences[KEY_SEED_COLOR] ?: 0xFF006D68.toInt()
    }

    override val bleEnabled: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_BLE_ENABLED] ?: false
    }

    override val transportMode: Flow<TransportMode> = prefsStore.data.map { preferences ->
        try {
            TransportMode.valueOf(preferences[KEY_TRANSPORT_MODE] ?: "MULTI_PATH")
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Failed to read transportMode", e)
            TransportMode.MULTI_PATH
        }
    }

    override val hasCompletedOnboarding: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_ONBOARDING_COMPLETED] ?: false
    }

    override val appLanguage: Flow<String> = prefsStore.data.map { preferences ->
        preferences[KEY_APP_LANGUAGE] ?: "en"
    }

    override val fontSizeScale: Flow<Float> = prefsStore.data.map { preferences ->
        preferences[KEY_FONT_SIZE_SCALE] ?: 1.0f
    }

    override val notificationsEnabled: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_NOTIFICATIONS_ENABLED] ?: true
    }

    override val notificationSound: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_NOTIFICATION_SOUND] ?: true
    }

    override val notificationVibrate: Flow<Boolean> = prefsStore.data.map { preferences ->
        preferences[KEY_NOTIFICATION_VIBRATE] ?: true
    }

    override suspend fun getDeviceId(): String {
        return try {
            val prefs = prefsStore.data.map { it[KEY_DEVICE_ID] }.firstOrNull()
            if (prefs != null) return prefs
            val newId = UUID.randomUUID().toString()
            safeEdit { it[KEY_DEVICE_ID] = newId }.onFailure { e ->
                Logger.e("SettingsRepository -> Failed to save device ID", e)
            }
            newId
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Failed to read deviceId", e)
            UUID.randomUUID().toString()
        }
    }

    override suspend fun updateDisplayName(name: String): Result<Unit> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) {
            return Result.failure(IllegalArgumentException("Display name must be at least 1 character"))
        }
        if (trimmed.length > 30) {
            return Result.failure(IllegalArgumentException("Display name must be 30 characters or less"))
        }
        return safeEdit { it[KEY_DISPLAY_NAME] = trimmed }
    }

    override suspend fun setThemeMode(mode: ThemeMode): Result<Unit> =
        safeEdit { it[KEY_THEME_MODE] = mode.name }

    override suspend fun setHapticFeedback(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_HAPTIC_FEEDBACK] = enabled }

    override suspend fun setDynamicColor(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_DYNAMIC_COLOR] = enabled }

    override suspend fun setNetworkVisibility(visible: Boolean): Result<Unit> =
        safeEdit { it[KEY_NETWORK_VISIBLE] = visible }

    override suspend fun updateAvatarHash(hash: String?): Result<Unit> =
        if (hash != null) {
            safeEdit { it[KEY_AVATAR_HASH] = hash }
        } else {
            safeEdit { it.remove(KEY_AVATAR_HASH) }
        }

    override suspend fun setSeedColor(color: Int): Result<Unit> =
        safeEdit { it[KEY_SEED_COLOR] = color }

    override suspend fun setBleEnabled(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_BLE_ENABLED] = enabled }

    override suspend fun setTransportMode(mode: TransportMode): Result<Unit> =
        safeEdit { it[KEY_TRANSPORT_MODE] = mode.name }

    override suspend fun setOnboardingCompleted(): Result<Unit> =
        safeEdit { it[KEY_ONBOARDING_COMPLETED] = true }

    override suspend fun resetOnboardingCompleted(): Result<Unit> =
        safeEdit { it.remove(KEY_ONBOARDING_COMPLETED) }

    override suspend fun setAppLanguage(language: String): Result<Unit> =
        safeEdit { it[KEY_APP_LANGUAGE] = language }

    override suspend fun setFontSizeScale(scale: Float): Result<Unit> =
        safeEdit { it[KEY_FONT_SIZE_SCALE] = scale.coerceIn(0.8f, 1.5f) }

    override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_NOTIFICATIONS_ENABLED] = enabled }

    override suspend fun setNotificationSound(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_NOTIFICATION_SOUND] = enabled }

    override suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit> =
        safeEdit { it[KEY_NOTIFICATION_VIBRATE] = enabled }

    override suspend fun clearCache(): Result<Unit> {
        return try {
            // Only clear avatar files that are not the current avatar. Every
            // deletion is attempted (best effort), but a surviving file means
            // the clear did not finish, so the failure is reported instead of
            // claiming success.
            var firstFailure: Exception? = null
            val currentAvatarHash = prefsStore.data.map { it[KEY_AVATAR_HASH] }.firstOrNull()
            val avatarsDir = java.io.File(context.filesDir, "avatars")
            if (avatarsDir.exists() && avatarsDir.isDirectory) {
                val avatarFiles = avatarsDir.listFiles()
                if (avatarFiles == null) {
                    firstFailure = java.io.IOException("Failed to list cached avatars")
                } else {
                    avatarFiles.forEach { file ->
                        if (file.name != currentAvatarHash && !file.delete() && firstFailure == null) {
                            firstFailure = java.io.IOException("Failed to delete cached avatar: ${file.name}")
                        }
                    }
                }
            }
            val coilCacheDir = java.io.File(context.cacheDir, "image_manager_disk_cache")
            if (coilCacheDir.exists() && !coilCacheDir.deleteRecursively() && firstFailure == null) {
                firstFailure = java.io.IOException("Failed to delete image cache directory")
            }
            val failure = firstFailure
            if (failure != null) {
                Logger.e("SettingsRepository -> Failed to clear cache", failure)
                return Result.failure(failure)
            }
            Logger.d("SettingsRepository -> Cache cleared successfully")
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Failed to clear cache", e)
            Result.failure(e)
        }
    }

    override suspend fun exportBackup(): Result<String> {
        return try {
            val prefs = try {
                prefsStore.data.first()
            } catch (e: Exception) {
                return Result.failure(Exception("Failed to read preferences: ${e.message}", e))
            }

            val backupData = mapOf(
                "display_name" to prefs[KEY_DISPLAY_NAME],
                "theme_mode" to prefs[KEY_THEME_MODE],
                "dynamic_color" to prefs[KEY_DYNAMIC_COLOR],
                "haptic_feedback" to prefs[KEY_HAPTIC_FEEDBACK],
                "network_visible" to prefs[KEY_NETWORK_VISIBLE],
                "avatar_hash" to prefs[KEY_AVATAR_HASH],
                "seed_color" to prefs[KEY_SEED_COLOR]?.toString(),
                "app_language" to prefs[KEY_APP_LANGUAGE],
                "font_size_scale" to prefs[KEY_FONT_SIZE_SCALE]?.toString(),
                "notifications_enabled" to prefs[KEY_NOTIFICATIONS_ENABLED],
                "notification_sound" to prefs[KEY_NOTIFICATION_SOUND],
                "notification_vibrate" to prefs[KEY_NOTIFICATION_VIBRATE],
                "ble_enabled" to prefs[KEY_BLE_ENABLED],
                "transport_mode" to prefs[KEY_TRANSPORT_MODE],
                "export_timestamp" to System.currentTimeMillis().toString()
            ).filterValues { it != null }.mapValues { it.value.toString() }
            val json = Json.encodeToString(backupData)
            Result.success(json)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override suspend fun importBackup(json: String): Result<Unit> {
        return try {
            val backupData: Map<String, String> = Json.decodeFromString(json)
            // Enum-backed values are validated before anything is written, so a
            // corrupt backup fails the whole import instead of storing values
            // the readers would silently discard as their defaults.
            backupData["theme_mode"]?.let { value ->
                try {
                    ThemeMode.valueOf(value)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Invalid theme_mode in backup: $value", e)
                }
            }
            backupData["transport_mode"]?.let { value ->
                try {
                    TransportMode.valueOf(value)
                } catch (e: IllegalArgumentException) {
                    throw IllegalArgumentException("Invalid transport_mode in backup: $value", e)
                }
            }
            prefsStore.edit { prefs ->
                backupData.forEach { (key, value) ->
                    when (key) {
                        "display_name" -> prefs[KEY_DISPLAY_NAME] = value
                        "theme_mode" -> prefs[KEY_THEME_MODE] = value
                        "dynamic_color" -> prefs[KEY_DYNAMIC_COLOR] = value.toBoolean()
                        "haptic_feedback" -> prefs[KEY_HAPTIC_FEEDBACK] = value.toBoolean()
                        "network_visible" -> prefs[KEY_NETWORK_VISIBLE] = value.toBoolean()
                        "avatar_hash" -> prefs[KEY_AVATAR_HASH] = value
                        "seed_color" -> prefs[KEY_SEED_COLOR] = value.toInt()
                        "app_language" -> prefs[KEY_APP_LANGUAGE] = value
                        "font_size_scale" -> prefs[KEY_FONT_SIZE_SCALE] = value.toFloat()
                        "notifications_enabled" -> prefs[KEY_NOTIFICATIONS_ENABLED] = value.toBoolean()
                        "notification_sound" -> prefs[KEY_NOTIFICATION_SOUND] = value.toBoolean()
                        "notification_vibrate" -> prefs[KEY_NOTIFICATION_VIBRATE] = value.toBoolean()
                        "ble_enabled" -> prefs[KEY_BLE_ENABLED] = value.toBoolean()
                        "transport_mode" -> prefs[KEY_TRANSPORT_MODE] = value
                    }
                }
            }
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    override fun getAppVersion(): String {
        return try {
            val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
            packageInfo.versionName ?: "1.0"
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Failed to read app version", e)
            "1.0"
        }
    }

    private suspend fun safeEdit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit): Result<Unit> {
        return try {
            prefsStore.edit { block(it) }
            Result.success(Unit)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("SettingsRepository -> Write Failed", e)
            Result.failure(e)
        }
    }
}
