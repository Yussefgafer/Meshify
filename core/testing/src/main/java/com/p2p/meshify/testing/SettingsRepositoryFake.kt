package com.p2p.meshify.testing

import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * In-memory [ISettingsRepository] for tests. Backed by [MutableStateFlow]s instead of a real
 * DataStore, so it runs on plain JVM with no Android context and no Robolectric. Purely a fixture
 * for ViewModel/use-case tests — it does NOT exercise DataStore serialization or persistence.
 */
class SettingsRepositoryFake : ISettingsRepository {

    private val _displayName = MutableStateFlow("Tester")
    private val _themeMode = MutableStateFlow(ThemeMode.SYSTEM)
    private val _dynamicColorEnabled = MutableStateFlow(true)
    private val _hapticFeedbackEnabled = MutableStateFlow(true)
    private val _isNetworkVisible = MutableStateFlow(true)
    private val _avatarHash = MutableStateFlow<String?>(null)
    private val _seedColor = MutableStateFlow(0)
    private val _bleEnabled = MutableStateFlow(false)
    private val _transportMode = MutableStateFlow(TransportMode.MULTI_PATH)
    private val _hasCompletedOnboarding = MutableStateFlow(false)
    private val _appLanguage = MutableStateFlow("en")
    private val _fontSizeScale = MutableStateFlow(1f)
    private val _notificationsEnabled = MutableStateFlow(true)
    private val _notificationSound = MutableStateFlow(true)
    private val _notificationVibrate = MutableStateFlow(true)

    var deviceId = "00000000-0000-0000-0000-0000000000aa"
    var clearedCacheCount = 0

    override val displayName = _displayName.asStateFlow()
    override val themeMode = _themeMode.asStateFlow()
    override val dynamicColorEnabled = _dynamicColorEnabled.asStateFlow()
    override val hapticFeedbackEnabled = _hapticFeedbackEnabled.asStateFlow()
    override val isNetworkVisible = _isNetworkVisible.asStateFlow()
    override val avatarHash = _avatarHash.asStateFlow()
    override val seedColor = _seedColor.asStateFlow()
    override val bleEnabled = _bleEnabled.asStateFlow()
    override val transportMode = _transportMode.asStateFlow()
    override val hasCompletedOnboarding = _hasCompletedOnboarding.asStateFlow()
    override val appLanguage = _appLanguage.asStateFlow()
    override val fontSizeScale = _fontSizeScale.asStateFlow()
    override val notificationsEnabled = _notificationsEnabled.asStateFlow()
    override val notificationSound = _notificationSound.asStateFlow()
    override val notificationVibrate = _notificationVibrate.asStateFlow()

    override suspend fun getDeviceId(): String = deviceId

    override suspend fun updateDisplayName(name: String): Result<Unit> {
        _displayName.value = name
        return Result.success(Unit)
    }

    override suspend fun setThemeMode(mode: ThemeMode): Result<Unit> {
        _themeMode.value = mode
        return Result.success(Unit)
    }

    override suspend fun setDynamicColor(enabled: Boolean): Result<Unit> {
        _dynamicColorEnabled.value = enabled
        return Result.success(Unit)
    }

    override suspend fun setHapticFeedback(enabled: Boolean): Result<Unit> {
        _hapticFeedbackEnabled.value = enabled
        return Result.success(Unit)
    }

    override suspend fun setNetworkVisibility(visible: Boolean): Result<Unit> {
        _isNetworkVisible.value = visible
        return Result.success(Unit)
    }

    override suspend fun updateAvatarHash(hash: String?): Result<Unit> {
        _avatarHash.value = hash
        return Result.success(Unit)
    }

    override suspend fun setSeedColor(color: Int): Result<Unit> {
        _seedColor.value = color
        return Result.success(Unit)
    }

    override suspend fun setBleEnabled(enabled: Boolean): Result<Unit> {
        _bleEnabled.value = enabled
        return Result.success(Unit)
    }

    override suspend fun setTransportMode(mode: TransportMode): Result<Unit> {
        _transportMode.value = mode
        return Result.success(Unit)
    }

    override suspend fun setOnboardingCompleted(): Result<Unit> {
        _hasCompletedOnboarding.value = true
        return Result.success(Unit)
    }

    override suspend fun resetOnboardingCompleted(): Result<Unit> {
        _hasCompletedOnboarding.value = false
        return Result.success(Unit)
    }

    override suspend fun setAppLanguage(language: String): Result<Unit> {
        _appLanguage.value = language
        return Result.success(Unit)
    }

    override suspend fun setFontSizeScale(scale: Float): Result<Unit> {
        _fontSizeScale.value = scale
        return Result.success(Unit)
    }

    override suspend fun setNotificationsEnabled(enabled: Boolean): Result<Unit> {
        _notificationsEnabled.value = enabled
        return Result.success(Unit)
    }

    override suspend fun setNotificationSound(enabled: Boolean): Result<Unit> {
        _notificationSound.value = enabled
        return Result.success(Unit)
    }

    override suspend fun setNotificationVibrate(enabled: Boolean): Result<Unit> {
        _notificationVibrate.value = enabled
        return Result.success(Unit)
    }

    override suspend fun clearCache(): Result<Unit> {
        clearedCacheCount++
        return Result.success(Unit)
    }

    override suspend fun exportBackup(): Result<String> = Result.success("{}")

    override suspend fun importBackup(json: String): Result<Unit> = Result.success(Unit)

    override fun getAppVersion(): String = "1.1.4"
}
