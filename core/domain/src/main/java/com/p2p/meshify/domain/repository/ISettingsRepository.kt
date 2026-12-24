package com.p2p.meshify.domain.repository

import com.p2p.meshify.domain.model.TransportMode
import kotlinx.coroutines.flow.Flow

enum class ThemeMode { LIGHT, DARK, SYSTEM }

interface ISettingsRepository {
    val displayName: Flow<String>
    val themeMode: Flow<ThemeMode>
    val dynamicColorEnabled: Flow<Boolean>
    val hapticFeedbackEnabled: Flow<Boolean>
    val isNetworkVisible: Flow<Boolean>
    val avatarHash: Flow<String?>
    val seedColor: Flow<Int>

    val bleEnabled: Flow<Boolean>
    val transportMode: Flow<TransportMode>

    val hasCompletedOnboarding: Flow<Boolean>

    val appLanguage: Flow<String>
    val fontSizeScale: Flow<Float>
    val notificationsEnabled: Flow<Boolean>
    val notificationSound: Flow<Boolean>
    val notificationVibrate: Flow<Boolean>

    suspend fun getDeviceId(): String

    // Write setters report persistence failures as [Result.failure] instead of
    // swallowing them, so callers can surface an error and skip any follow-up
    // action that depends on the write having landed.
    suspend fun updateDisplayName(name: String): Result<Unit>
    suspend fun setThemeMode(mode: ThemeMode): Result<Unit>
    suspend fun setDynamicColor(enabled: Boolean): Result<Unit>
    suspend fun setHapticFeedback(enabled: Boolean): Result<Unit>
    suspend fun setNetworkVisibility(visible: Boolean): Result<Unit>
    suspend fun updateAvatarHash(hash: String?): Result<Unit>
    suspend fun setSeedColor(color: Int): Result<Unit>

    suspend fun setBleEnabled(enabled: Boolean): Result<Unit>
    suspend fun setTransportMode(mode: TransportMode): Result<Unit>

    suspend fun setOnboardingCompleted(): Result<Unit>
    suspend fun resetOnboardingCompleted(): Result<Unit>

    suspend fun setAppLanguage(language: String): Result<Unit>
    suspend fun setFontSizeScale(scale: Float): Result<Unit>
    suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit>
    suspend fun setNotificationSound(enabled: Boolean): Result<Unit>
    suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit>
    suspend fun clearCache(): Result<Unit>
    suspend fun exportBackup(): Result<String>
    suspend fun importBackup(json: String): Result<Unit>
    fun getAppVersion(): String
}
