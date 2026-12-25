package com.p2p.meshify.core.data.repository

import com.p2p.meshify.core.crypto.EncryptResult
import com.p2p.meshify.core.crypto.MessageCipher
import com.p2p.meshify.core.network.base.IMeshTransport
import com.p2p.meshify.core.network.base.TransportCapability
import com.p2p.meshify.core.network.base.TransportEvent
import com.p2p.meshify.core.util.NotificationHelper
import com.p2p.meshify.domain.model.Payload
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.IFileManager
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import io.mockk.mockk
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/** Strict transport boundary with a configurable send behavior. */
internal class FakeMeshTransport(
    override val transportName: String = "lan",
    onlinePeers: Set<String> = emptySet(),
) : IMeshTransport {
    override val isAvailable: Boolean = true
    override val capabilities: Set<TransportCapability> = emptySet()
    override val events: Flow<TransportEvent> = MutableSharedFlow()
    private val _onlinePeers = MutableStateFlow(onlinePeers)
    override val onlinePeers: StateFlow<Set<String>> = _onlinePeers.asStateFlow()
    override val typingPeers: StateFlow<Set<String>> = MutableStateFlow<Set<String>>(emptySet()).asStateFlow()
    override val runtimeActive: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
    val sentPayloads = mutableListOf<Payload>()
    var sendBehavior: suspend (String, Payload) -> Result<Unit> = { _, _ -> Result.success(Unit) }

    override suspend fun start() = Unit

    override suspend fun stop() = Unit

    override suspend fun startDiscovery() = Unit

    override suspend fun stopDiscovery() = Unit

    override suspend fun sendPayload(
        targetDeviceId: String,
        payload: Payload,
    ): Result<Unit> {
        sentPayloads += payload
        return sendBehavior(targetDeviceId, payload)
    }
}

/** Strict in-memory settings boundary for send-path integration tests. */
internal class FakeSettingsRepository : ISettingsRepository {
    var deviceId: String = "self-id"

    private val _notificationsEnabled = MutableStateFlow(false)
    private val _notificationSound = MutableStateFlow(false)
    private val _notificationVibrate = MutableStateFlow(false)
    private val _transportMode = MutableStateFlow(TransportMode.MULTI_PATH)

    override val displayName: Flow<String> = MutableStateFlow("Alice")
    override val themeMode: Flow<ThemeMode> = MutableStateFlow(ThemeMode.SYSTEM)
    override val dynamicColorEnabled: Flow<Boolean> = MutableStateFlow(true)
    override val hapticFeedbackEnabled: Flow<Boolean> = MutableStateFlow(true)
    override val isNetworkVisible: Flow<Boolean> = MutableStateFlow(true)
    override val avatarHash: Flow<String?> = MutableStateFlow(null)
    override val seedColor: Flow<Int> = MutableStateFlow(0)
    override val bleEnabled: Flow<Boolean> = MutableStateFlow(false)
    override val transportMode: Flow<TransportMode> = _transportMode.asStateFlow()
    override val hasCompletedOnboarding: Flow<Boolean> = MutableStateFlow(true)
    override val appLanguage: Flow<String> = MutableStateFlow("en")
    override val fontSizeScale: Flow<Float> = MutableStateFlow(1f)
    override val notificationsEnabled: Flow<Boolean> = _notificationsEnabled.asStateFlow()
    override val notificationSound: Flow<Boolean> = _notificationSound.asStateFlow()
    override val notificationVibrate: Flow<Boolean> = _notificationVibrate.asStateFlow()

    override suspend fun getDeviceId(): String = deviceId
    override suspend fun updateDisplayName(name: String) = Result.success(Unit)
    override suspend fun setThemeMode(mode: ThemeMode) = Result.success(Unit)
    override suspend fun setDynamicColor(enabled: Boolean) = Result.success(Unit)
    override suspend fun setHapticFeedback(enabled: Boolean) = Result.success(Unit)
    override suspend fun setNetworkVisibility(visible: Boolean) = Result.success(Unit)
    override suspend fun updateAvatarHash(hash: String?) = Result.success(Unit)
    override suspend fun setSeedColor(color: Int) = Result.success(Unit)
    override suspend fun setBleEnabled(enabled: Boolean) = Result.success(Unit)
    override suspend fun setTransportMode(mode: TransportMode) = Result.success(Unit)
    override suspend fun setOnboardingCompleted() = Result.success(Unit)
    override suspend fun resetOnboardingCompleted() = Result.success(Unit)
    override suspend fun setAppLanguage(language: String) = Result.success(Unit)
    override suspend fun setFontSizeScale(scale: Float) = Result.success(Unit)
    override suspend fun setNotificationsEnabled(enabled: Boolean) = Result.success(Unit)
    override suspend fun setNotificationSound(enabled: Boolean) = Result.success(Unit)
    override suspend fun setNotificationVibrate(enabled: Boolean) = Result.success(Unit)
    override suspend fun clearCache() = Result.success(Unit)
    override suspend fun exportBackup(): Result<String> = Result.success("{}")
    override suspend fun importBackup(json: String) = Result.success(Unit)
    override fun getAppVersion(): String = "test"
}

/** Strict file boundary: no staging or saving is expected on the TEXT send path. */
internal class FakeFileManager : IFileManager {
    override suspend fun saveMedia(
        fileName: String,
        data: ByteArray,
    ): String? = throw UnsupportedOperationException("Unexpected saveMedia($fileName)")

    override suspend fun stageFile(
        fileName: String,
        source: File,
    ): String? = throw UnsupportedOperationException("Unexpected stageFile($fileName)")

    override suspend fun stageBytes(
        fileName: String,
        data: ByteArray,
    ): String? = throw UnsupportedOperationException("Unexpected stageBytes($fileName)")
}

/** Strict crypto boundary: only the configured encryptFor behavior is allowed. */
internal class FakeMessageCipher(
    var encryptResult: EncryptResult = EncryptResult.Success("cipher".toByteArray()),
    var onEncrypt: (suspend (String, String, String, ByteArray) -> Unit)? = null,
) : MessageCipher {
    override suspend fun encryptFor(
        recipientId: String,
        senderId: String,
        messageId: String,
        plaintext: ByteArray,
    ): EncryptResult {
        onEncrypt?.invoke(recipientId, senderId, messageId, plaintext)
        return encryptResult
    }

    override fun decrypt(
        ciphertext: ByteArray,
        senderId: String,
        recipientId: String,
        messageId: String,
    ): ByteArray = throw UnsupportedOperationException("Unexpected decrypt($messageId)")
}

/** Strict notification boundary: any unexpected notification call fails the test. */
internal fun strictNotificationHelper(): NotificationHelper = mockk()
