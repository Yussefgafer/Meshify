package com.p2p.meshify.feature.settings

import androidx.annotation.StringRes
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.Context
import android.net.Uri
import com.p2p.meshify.core.util.FileUtils
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val displayName: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColorEnabled: Boolean = true,
    val hapticFeedbackEnabled: Boolean = true,
    val isNetworkVisible: Boolean = true,
    val avatarHash: String? = null,
    val deviceId: String = "",
    val deviceIdLoaded: Boolean = false,
    val seedColor: Int = 0xFF006D68.toInt(),
    val appLanguage: String = "en",
    val fontSizeScale: Float = 1.0f,
    val notificationsEnabled: Boolean = true,
    val notificationSound: Boolean = true,
    val notificationVibrate: Boolean = true,
    val bleEnabled: Boolean = false,
    val transportMode: TransportMode = TransportMode.MULTI_PATH,
    val bleRuntimeActive: Boolean = false,
    @StringRes val displayNameError: Int? = null
)

class SettingsViewModel @Inject constructor(
    val settingsRepository: ISettingsRepository,
    private val transportManager: TransportManager
) : ViewModel() {

    private val _settingsUiState = MutableStateFlow(SettingsUiState())
    val settingsUiState: StateFlow<SettingsUiState> = _settingsUiState

    // Error feedback for failed DataStore writes, held as a string resource
    // id so the UI resolves it in the current locale. The UI observes this
    // for a snackbar.
    private val _errorMessage = MutableStateFlow<Int?>(null)
    val errorMessage: StateFlow<Int?> = _errorMessage

    private val _deviceId = MutableStateFlow("")
    val deviceId: StateFlow<String> = _deviceId

    init {
        val repo = settingsRepository
        repo.displayName.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(displayName = value) }.launchIn(viewModelScope)
        repo.themeMode.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(themeMode = value) }.launchIn(viewModelScope)
        repo.dynamicColorEnabled.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(dynamicColorEnabled = value) }.launchIn(viewModelScope)
        repo.hapticFeedbackEnabled.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(hapticFeedbackEnabled = value) }.launchIn(viewModelScope)
        repo.isNetworkVisible.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(isNetworkVisible = value) }.launchIn(viewModelScope)
        repo.avatarHash.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(avatarHash = value) }.launchIn(viewModelScope)
        repo.seedColor.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(seedColor = value) }.launchIn(viewModelScope)
        repo.appLanguage.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(appLanguage = value) }.launchIn(viewModelScope)
        repo.fontSizeScale.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(fontSizeScale = value) }.launchIn(viewModelScope)
        repo.notificationsEnabled.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(notificationsEnabled = value) }.launchIn(viewModelScope)
        repo.notificationSound.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(notificationSound = value) }.launchIn(viewModelScope)
        repo.notificationVibrate.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(notificationVibrate = value) }.launchIn(viewModelScope)
        repo.bleEnabled.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(bleEnabled = value) }.launchIn(viewModelScope)
        repo.transportMode.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(transportMode = value) }.launchIn(viewModelScope)
        transportManager.bleRuntimeActive.onEach { value -> _settingsUiState.value = _settingsUiState.value.copy(bleRuntimeActive = value) }.launchIn(viewModelScope)

        viewModelScope.launch {
            val deviceId = repo.getDeviceId()
            _settingsUiState.value = _settingsUiState.value.copy(deviceId = deviceId, deviceIdLoaded = true)
            _deviceId.value = deviceId
        }
    }

    val appVersion: String = settingsRepository.getAppVersion()

    companion object {
        private const val MAX_DISPLAY_NAME_LENGTH = 30

        // Resource ids are held as plain ints: the UI resolves them with
        // stringResource() so the message follows the current locale.
        private val SAVE_FAILED_RES = com.p2p.meshify.feature.settings.R.string.settings_error_save_failed
        private val AVATAR_FAILED_RES = com.p2p.meshify.feature.settings.R.string.settings_error_avatar_failed
        private val REMOVE_AVATAR_FAILED_RES = com.p2p.meshify.feature.settings.R.string.settings_error_avatar_remove_failed
        private val DISPLAY_NAME_EMPTY_RES = com.p2p.meshify.core.common.R.string.settings_error_display_name_empty
        private val DISPLAY_NAME_LONG_RES = com.p2p.meshify.core.common.R.string.settings_error_display_name_long
    }

    private fun displayNameValidationError(trimmedName: String): Int? = when {
        trimmedName.isEmpty() -> DISPLAY_NAME_EMPTY_RES
        trimmedName.length > MAX_DISPLAY_NAME_LENGTH -> DISPLAY_NAME_LONG_RES
        else -> null
    }

    /**
     * Runs a settings write and surfaces failures through [errorMessage].
     * [onSuccess] runs only when the write succeeded, so callers such as the
     * language change (which recreates the activity) never act on a value
     * that was not persisted.
     */
    private suspend fun saveSetting(
        @StringRes errorRes: Int = SAVE_FAILED_RES,
        onSuccess: () -> Unit = {},
        write: suspend () -> Result<Unit>
    ) {
        try {
            val result = write()
            if (result.isSuccess) {
                onSuccess()
            } else {
                _errorMessage.value = errorRes
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.e("SettingsViewModel -> Failed to save setting", e)
            _errorMessage.value = errorRes
        }
    }

    /**
     * Validates and saves the display name. [onSaved] runs only when the save
     * succeeded, so the name field can keep its draft (with its error text)
     * on a rejected value and clear the error on success.
     */
    fun updateDisplayName(name: String, onSaved: () -> Unit = {}) {
        val trimmed = name.trim()
        val validationError = displayNameValidationError(trimmed)
        if (validationError != null) {
            _settingsUiState.value = _settingsUiState.value.copy(displayNameError = validationError)
            return
        }
        viewModelScope.launch {
            try {
                val result = settingsRepository.updateDisplayName(name)
                if (result.isSuccess) {
                    _settingsUiState.value = _settingsUiState.value.copy(displayNameError = null)
                    onSaved()
                } else {
                    val failure = result.exceptionOrNull()
                    val errorRes = if (failure is IllegalArgumentException) {
                        displayNameValidationError(trimmed) ?: SAVE_FAILED_RES
                    } else {
                        SAVE_FAILED_RES
                    }
                    _settingsUiState.value = _settingsUiState.value.copy(displayNameError = errorRes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: IllegalArgumentException) {
                val errorRes = displayNameValidationError(trimmed) ?: SAVE_FAILED_RES
                _settingsUiState.value = _settingsUiState.value.copy(displayNameError = errorRes)
            } catch (e: Exception) {
                Logger.e("SettingsViewModel -> Failed to save display name", e)
                _settingsUiState.value = _settingsUiState.value.copy(displayNameError = SAVE_FAILED_RES)
            }
        }
    }

    fun clearError() {
        _errorMessage.value = null
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { saveSetting { settingsRepository.setThemeMode(mode) } }
    }

    fun setHapticFeedback(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setHapticFeedback(enabled) } }
    }

    fun setDynamicColor(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setDynamicColor(enabled) } }
    }

    fun setNetworkVisibility(visible: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setNetworkVisibility(visible) } }
    }

    fun updateAvatar(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                // Reading the URI, hashing the bytes, and writing the file are
                // blocking IO and must stay off the main dispatcher that
                // viewModelScope runs on. Both IO failures (unreadable URI,
                // unwritable file) collapse to null here and report the same
                // localized error below.
                val hash = withContext(Dispatchers.IO) {
                    val bytes = FileUtils.getBytesFromUri(context, uri) ?: return@withContext null
                    val computedHash = FileUtils.calculateHash(bytes)
                    val savedPath = FileUtils.saveBytesToInternalStorage(context, computedHash, bytes, "avatars")
                    if (savedPath == null) null else computedHash
                }
                if (hash == null) {
                    _errorMessage.value = AVATAR_FAILED_RES
                    return@launch
                }
                val result = settingsRepository.updateAvatarHash(hash)
                if (result.isFailure) {
                    _errorMessage.value = AVATAR_FAILED_RES
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.e("SettingsViewModel -> Failed to update avatar", e)
                _errorMessage.value = AVATAR_FAILED_RES
            }
        }
    }

    /** Clears the stored avatar hash. There is no write path without a clear path. */
    fun removeAvatar() {
        viewModelScope.launch {
            saveSetting(errorRes = REMOVE_AVATAR_FAILED_RES) { settingsRepository.updateAvatarHash(null) }
        }
    }

    fun setSeedColor(color: Color) {
        viewModelScope.launch {
            saveSetting {
                val colorInt = android.graphics.Color.argb(
                    (color.alpha * 255).toInt(),
                    (color.red * 255).toInt(),
                    (color.green * 255).toInt(),
                    (color.blue * 255).toInt()
                )
                settingsRepository.setSeedColor(colorInt)
            }
        }
    }

    fun setAppLanguage(language: String, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            saveSetting(onSuccess = onSaved) { settingsRepository.setAppLanguage(language) }
        }
    }

    fun setFontSizeScale(scale: Float) {
        viewModelScope.launch { saveSetting { settingsRepository.setFontSizeScale(scale) } }
    }

    fun setNotificationsEnabled(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setNotificationsEnabled(enabled) } }
    }

    fun setNotificationSound(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setNotificationSound(enabled) } }
    }

    fun setNotificationVibrate(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setNotificationVibrate(enabled) } }
    }

    fun setBleEnabled(enabled: Boolean) {
        viewModelScope.launch { saveSetting { settingsRepository.setBleEnabled(enabled) } }
    }

    fun setTransportMode(mode: TransportMode) {
        viewModelScope.launch { saveSetting { settingsRepository.setTransportMode(mode) } }
    }

    fun clearCache(onResult: (Result<Unit>) -> Unit) {
        viewModelScope.launch {
            val result = try {
                settingsRepository.clearCache()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            onResult(result)
        }
    }
}
