package com.p2p.meshify.feature.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import com.p2p.meshify.core.network.TransportManager
import com.p2p.meshify.core.util.FileUtils
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.domain.repository.ThemeMode
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Unit tests for [SettingsViewModel].
 *
 * Scope:
 *   Drives SettingsViewModel as a plain class (no Hilt). Both constructor
 *   dependencies are interfaces: [ISettingsRepository] (mocked relaxed) and
 *   [TransportManager] (mocked relaxed). The init block fans 14 repository
 *   flows + `transportManager.bleRuntimeActive` into the uiState via `onEach`
 *   collectors — each Flow property must be stubbed to a real [MutableStateFlow]
 *   (relaxed mockk returns null for Flow getters, which would NPE the collector).
 *
 * Why no Robolectric:
 *   SettingsViewModel never reads Android resources / Context. `appVersion` is a
 *   plain non-suspend `getAppVersion()` call; `updateAvatar` is driven with a
 *   mocked `FileUtils` object and mock Context/Uri so its error branches are
 *   asserted without disk IO. With `unitTests.isReturnDefaultValues = true`,
 *   the occasional `Logger` -> `android.util.Log` call returns 0 instead of
 *   throwing.
 *
 * What's tested:
 *   - init fan-in: a representative repo flow (displayName) and the
 *     bleRuntimeActive flow both land in uiState.
 *   - `getDeviceId` seeds deviceId + deviceIdLoaded in uiState.
 *   - `updateDisplayName` success nulls displayNameError.
 *   - `updateDisplayName` with an empty or over-long name sets the matching
 *     localized displayNameError resource id.
 *   - `setThemeMode` / `setBleEnabled` success leave errorMessage null.
 *   - `setThemeMode` failure surfaces the save-failed resource id in
 *     errorMessage.
 *   - `updateAvatar` read, write, hash-persistence, and exception failures all
 *     surface the localized avatar error.
 *   - `setAppLanguage` gates `onSaved` on a successful write.
 *   - `clearError` resets errorMessage.
 *   - `setTransportMode` delegates to the repository.
 *
 * Limitations:
 *   - Only a subset of the 14 set* delegate methods are asserted explicitly; the
 *     ones not named share the identical try/catch(errorMessage) shape.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SettingsViewModelTest {

    @get:Rule
    val mainRule = MainDispatcherRule(kotlinx.coroutines.test.StandardTestDispatcher())

    private lateinit var repository: ISettingsRepository
    private lateinit var transportManager: TransportManager
    private var currentVm: SettingsViewModel? = null

    private val saveFailedRes = com.p2p.meshify.feature.settings.R.string.settings_error_save_failed
    private val avatarFailedRes = com.p2p.meshify.feature.settings.R.string.settings_error_avatar_failed
    private val removeAvatarFailedRes = com.p2p.meshify.feature.settings.R.string.settings_error_avatar_remove_failed
    private val displayNameEmptyRes = com.p2p.meshify.core.common.R.string.settings_error_display_name_empty
    private val displayNameLongRes = com.p2p.meshify.core.common.R.string.settings_error_display_name_long

    // Controllable flows backing each repository property.
    private val displayNameFlow = MutableStateFlow("")
    private val themeModeFlow = MutableStateFlow(ThemeMode.SYSTEM)
    private val dynamicColorFlow = MutableStateFlow(true)
    private val hapticFlow = MutableStateFlow(true)
    private val networkVisibleFlow = MutableStateFlow(true)
    private val avatarHashFlow = MutableStateFlow<String?>(null)
    private val seedColorFlow = MutableStateFlow(0xFF006D68.toInt())
    private val bleEnabledFlow = MutableStateFlow(false)
    private val transportModeFlow = MutableStateFlow(TransportMode.MULTI_PATH)
    private val hasOnboardingFlow = MutableStateFlow(true)
    private val appLanguageFlow = MutableStateFlow("en")
    private val fontSizeFlow = MutableStateFlow(1.0f)
    private val notificationsFlow = MutableStateFlow(true)
    private val notificationSoundFlow = MutableStateFlow(true)
    private val notificationVibrateFlow = MutableStateFlow(true)
    private val bleRuntimeActiveFlow = MutableStateFlow(false)

    @Before
    fun setUpDispatchers() {
        Dispatchers.setMain(mainRule.dispatcher)
    }

    @After
    fun tearDownDispatchers() {
        currentVm?.viewModelScope?.cancel()
        currentVm = null
        Dispatchers.resetMain()
    }

    @Before
    fun setUp() {
        repository = mockk(relaxed = true)
        transportManager = mockk(relaxed = true)

        every { repository.displayName } returns displayNameFlow
        every { repository.themeMode } returns themeModeFlow
        every { repository.dynamicColorEnabled } returns dynamicColorFlow
        every { repository.hapticFeedbackEnabled } returns hapticFlow
        every { repository.isNetworkVisible } returns networkVisibleFlow
        every { repository.avatarHash } returns avatarHashFlow
        every { repository.seedColor } returns seedColorFlow
        every { repository.bleEnabled } returns bleEnabledFlow
        every { repository.transportMode } returns transportModeFlow
        every { repository.hasCompletedOnboarding } returns hasOnboardingFlow
        every { repository.appLanguage } returns appLanguageFlow
        every { repository.fontSizeScale } returns fontSizeFlow
        every { repository.notificationsEnabled } returns notificationsFlow
        every { repository.notificationSound } returns notificationSoundFlow
        every { repository.notificationVibrate } returns notificationVibrateFlow
        every { transportManager.bleRuntimeActive } returns bleRuntimeActiveFlow

        every { repository.getAppVersion() } returns "1.1.4"
        coEvery { repository.getDeviceId() } returns "device-1"
        coEvery { repository.updateDisplayName(any()) } returns Result.success(Unit)
        coEvery { repository.setThemeMode(any()) } returns Result.success(Unit)
        coEvery { repository.setBleEnabled(any()) } returns Result.success(Unit)
        coEvery { repository.setTransportMode(any()) } returns Result.success(Unit)
    }

    private fun newVm(): SettingsViewModel =
        SettingsViewModel(repository, transportManager).also { currentVm = it }

    /**
     * `updateAvatar` hops to `Dispatchers.IO` for file work, which the test
     * scheduler does not control. Drain both dispatchers until [condition]
     * holds (bounded, so a broken hop fails the following assertion instead
     * of hanging the suite).
     */
    private fun awaitCondition(scope: TestScope, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline) {
            scope.advanceUntilIdle()
            if (condition()) return
            Thread.sleep(20)
        }
        scope.advanceUntilIdle()
    }

    // ===== init fan-in =====

    @Test
    fun `init — displayName flow lands in uiState`() = runTest {
        displayNameFlow.value = "Yussef"
        val vm = newVm()
        runCurrent()

        assertEquals("Yussef", vm.settingsUiState.value.displayName)
    }

    @Test
    fun `init — bleRuntimeActive flow lands in uiState`() = runTest {
        bleRuntimeActiveFlow.value = true
        val vm = newVm()
        runCurrent()

        assertTrue(vm.settingsUiState.value.bleRuntimeActive)
    }

    @Test
    fun `init — getDeviceId seeds deviceId and deviceIdLoaded`() = runTest {
        val vm = newVm()
        runCurrent()

        assertEquals("device-1", vm.settingsUiState.value.deviceId)
        assertTrue(vm.settingsUiState.value.deviceIdLoaded)
    }

    @Test
    fun `init — eager main dispatcher does not crash when getDeviceId completes immediately`() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        try {
            val vm = newVm()

            assertEquals("device-1", vm.deviceId.value)
            assertEquals("device-1", vm.settingsUiState.value.deviceId)
            assertTrue(vm.settingsUiState.value.deviceIdLoaded)
        } finally {
            Dispatchers.setMain(mainRule.dispatcher)
        }
    }

    @Test
    fun `appVersion — surfaces the repository version`() = runTest {
        val vm = newVm()
        runCurrent()

        assertEquals("1.1.4", vm.appVersion)
    }

    // ===== display name =====

    @Test
    fun `updateDisplayName — success nulls a prior displayNameError`() = runTest {
        // First call fails, leaving a displayNameError; subsequent calls succeed.
        var firstCall = true
        coEvery { repository.updateDisplayName(any()) } coAnswers {
            if (firstCall) {
                firstCall = false
                Result.failure(IllegalArgumentException("write failed"))
            } else Result.success(Unit)
        }
        val vm = newVm()
        runCurrent()

        vm.updateDisplayName("Bob")
        runCurrent()
        assertEquals(saveFailedRes, vm.settingsUiState.value.displayNameError)

        vm.updateDisplayName("Bob")
        runCurrent()

        assertNull(vm.settingsUiState.value.displayNameError)
        coVerify(exactly = 2) { repository.updateDisplayName("Bob") }
    }

    @Test
    fun `updateDisplayName — illegal argument surfaces displayNameError`() = runTest {
        coEvery { repository.updateDisplayName("") } throws IllegalArgumentException("Name cannot be empty")
        val vm = newVm()
        runCurrent()

        vm.updateDisplayName("")
        runCurrent()

        assertEquals(displayNameEmptyRes, vm.settingsUiState.value.displayNameError)
    }

    @Test
    fun `updateDisplayName — overlong name surfaces long-name displayNameError`() = runTest {
        val vm = newVm()
        runCurrent()

        vm.updateDisplayName("x".repeat(31))
        runCurrent()

        assertEquals(displayNameLongRes, vm.settingsUiState.value.displayNameError)
    }

    /**
     * SND-01 contract: the name dialog closes only when the save succeeded, so
     * [SettingsViewModel.updateDisplayName] must invoke onSaved exactly once on
     * success and never on a validation failure.
     */
    @Test
    fun `updateDisplayName — onSaved runs only on success`() = runTest {
        var saveCount = 0
        coEvery { repository.updateDisplayName("Ok") } returns Result.success(Unit)
        coEvery { repository.updateDisplayName("Bad") } returns
            Result.failure(IllegalArgumentException("nope"))
        val vm = newVm()
        runCurrent()

        vm.updateDisplayName("Ok") { saveCount++ }
        runCurrent()
        assertEquals("onSaved must fire on success", 1, saveCount)

        vm.updateDisplayName("Bad") { saveCount++ }
        runCurrent()
        assertEquals("onSaved must not fire on validation failure", 1, saveCount)
    }

    // ===== set* delegate methods =====

    @Test
    fun `setThemeMode — success leaves errorMessage null`() = runTest {
        val vm = newVm()
        runCurrent()

        vm.setThemeMode(ThemeMode.DARK)
        runCurrent()

        assertNull(vm.errorMessage.value)
        coVerify(exactly = 1) { repository.setThemeMode(ThemeMode.DARK) }
    }

    @Test
    fun `setBleEnabled — success delegates to the repository`() = runTest {
        val vm = newVm()
        runCurrent()

        vm.setBleEnabled(true)
        runCurrent()

        coVerify(exactly = 1) { repository.setBleEnabled(true) }
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `setThemeMode — failure surfaces the exception message`() = runTest {
        coEvery { repository.setThemeMode(any()) } returns
            Result.failure(RuntimeException("disk write failed"))
        val vm = newVm()
        runCurrent()

        vm.setThemeMode(ThemeMode.DARK)
        runCurrent()

        assertEquals(saveFailedRes, vm.errorMessage.value)
    }

    @Test
    fun `setTransportMode — delegates to the repository`() = runTest {
        val vm = newVm()
        runCurrent()

        vm.setTransportMode(TransportMode.LAN_ONLY)
        runCurrent()

        coVerify(exactly = 1) { repository.setTransportMode(TransportMode.LAN_ONLY) }
    }

    @Test
    fun `clearError — resets errorMessage`() = runTest {
        coEvery { repository.setThemeMode(any()) } returns
            Result.failure(RuntimeException("boom"))
        val vm = newVm()
        runCurrent()

        vm.setThemeMode(ThemeMode.DARK)
        runCurrent()
        assertEquals(saveFailedRes, vm.errorMessage.value)

        vm.clearError()
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `updateAvatar — null read reports localized avatar error`() = runTest {
        mockkObject(FileUtils)
        try {
            every { FileUtils.getBytesFromUri(any(), any()) } returns null
            val vm = newVm()
            runCurrent()

            vm.updateAvatar(mockk<Context>(relaxed = true), mockk<Uri>(relaxed = true))
            awaitCondition(this) { vm.errorMessage.value == avatarFailedRes }

            assertEquals(avatarFailedRes, vm.errorMessage.value)
        } finally {
            unmockkObject(FileUtils)
        }
    }

    @Test
    fun `updateAvatar — null write reports localized avatar error`() = runTest {
        mockkObject(FileUtils)
        try {
            every { FileUtils.getBytesFromUri(any(), any()) } returns byteArrayOf(1, 2, 3)
            every { FileUtils.calculateHash(any()) } returns "avatar-hash"
            every { FileUtils.saveBytesToInternalStorage(any(), any(), any(), any()) } returns null
            val vm = newVm()
            runCurrent()

            vm.updateAvatar(mockk<Context>(relaxed = true), mockk<Uri>(relaxed = true))
            awaitCondition(this) { vm.errorMessage.value == avatarFailedRes }

            assertEquals(avatarFailedRes, vm.errorMessage.value)
        } finally {
            unmockkObject(FileUtils)
        }
    }

    @Test
    fun `updateAvatar — hash persistence failure reports localized avatar error`() = runTest {
        mockkObject(FileUtils)
        try {
            every { FileUtils.getBytesFromUri(any(), any()) } returns byteArrayOf(1, 2, 3)
            every { FileUtils.calculateHash(any()) } returns "avatar-hash"
            every { FileUtils.saveBytesToInternalStorage(any(), any(), any(), any()) } returns
                "/data/avatars/avatar-hash"
            coEvery { repository.updateAvatarHash("avatar-hash") } returns
                Result.failure(RuntimeException("disk full"))
            val vm = newVm()
            runCurrent()

            vm.updateAvatar(mockk<Context>(relaxed = true), mockk<Uri>(relaxed = true))
            awaitCondition(this) { vm.errorMessage.value == avatarFailedRes }

            assertEquals(avatarFailedRes, vm.errorMessage.value)
        } finally {
            unmockkObject(FileUtils)
        }
    }

    @Test
    fun `updateAvatar — thrown exception reports localized avatar error`() = runTest {
        mockkObject(FileUtils)
        try {
            every { FileUtils.getBytesFromUri(any(), any()) } throws RuntimeException("unreadable")
            val vm = newVm()
            runCurrent()

            vm.updateAvatar(mockk<Context>(relaxed = true), mockk<Uri>(relaxed = true))
            awaitCondition(this) { vm.errorMessage.value == avatarFailedRes }

            assertEquals(avatarFailedRes, vm.errorMessage.value)
        } finally {
            unmockkObject(FileUtils)
        }
    }

    @Test
    fun `updateAvatar — reads, hashes, and writes off the main dispatcher`() = runTest {
        mockkObject(FileUtils)
        try {
            val callerThreads = CopyOnWriteArrayList<Thread>()
            val mainThread = Thread.currentThread()
            every { FileUtils.getBytesFromUri(any(), any()) } answers {
                callerThreads += Thread.currentThread()
                byteArrayOf(1, 2, 3)
            }
            every { FileUtils.calculateHash(any()) } answers {
                callerThreads += Thread.currentThread()
                "avatar-hash"
            }
            every { FileUtils.saveBytesToInternalStorage(any(), any(), any(), any()) } answers {
                callerThreads += Thread.currentThread()
                "/data/avatars/avatar-hash"
            }
            val updated = java.util.concurrent.atomic.AtomicBoolean(false)
            coEvery { repository.updateAvatarHash("avatar-hash") } answers {
                updated.set(true)
                Result.success(Unit)
            }
            val vm = newVm()
            runCurrent()

            vm.updateAvatar(mockk<Context>(relaxed = true), mockk<Uri>(relaxed = true))
            awaitCondition(this) { updated.get() }
            advanceUntilIdle()

            assertEquals(3, callerThreads.size)
            assertTrue(
                "avatar file work must not run on the main (test) thread",
                callerThreads.none { it == mainThread }
            )
            coVerify(exactly = 1) { repository.updateAvatarHash("avatar-hash") }
            assertNull(vm.errorMessage.value)
        } finally {
            unmockkObject(FileUtils)
        }
    }

    @Test
    fun `removeAvatar — hash removal failure reports localized remove error`() = runTest {
        coEvery { repository.updateAvatarHash(null) } returns
            Result.failure(RuntimeException("disk full"))
        val vm = newVm()
        runCurrent()

        vm.removeAvatar()
        runCurrent()

        assertEquals(removeAvatarFailedRes, vm.errorMessage.value)
    }

    @Test
    fun `setAppLanguage — onSaved runs only on success`() = runTest {
        var saveCount = 0
        coEvery { repository.setAppLanguage("ar") } returns Result.success(Unit)
        val vm = newVm()
        runCurrent()

        vm.setAppLanguage("ar") { saveCount++ }
        runCurrent()

        assertEquals(1, saveCount)
        assertNull(vm.errorMessage.value)
    }

    @Test
    fun `setAppLanguage — onSaved does not run on failure`() = runTest {
        var saveCount = 0
        coEvery { repository.setAppLanguage("ar") } returns
            Result.failure(RuntimeException("disk full"))
        val vm = newVm()
        runCurrent()

        vm.setAppLanguage("ar") { saveCount++ }
        runCurrent()

        assertEquals(0, saveCount)
        assertEquals(saveFailedRes, vm.errorMessage.value)
    }
}
