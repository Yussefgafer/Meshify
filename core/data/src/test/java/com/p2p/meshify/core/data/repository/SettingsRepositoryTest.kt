package com.p2p.meshify.core.data.repository

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import com.p2p.meshify.domain.model.TransportMode
import com.p2p.meshify.domain.repository.ThemeMode
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * SettingsRepositoryTest — exercises displayName trim/length validation,
 * the safeEdit Result wrapper for every setter, the export/importBackup
 * JSON round-trip, and clearCache file-system behavior. Uses a temp-file
 * DataStore (no Robolectric) and a mockk Context, since the only Android
 * surface is getPackageInfo() in getAppVersion() and context.filesDir /
 * context.cacheDir in clearCache().
 */
class SettingsRepositoryTest {

    private lateinit var tempDir: java.nio.file.Path
    private lateinit var dataStoreScope: CoroutineScope
    private lateinit var dataStore: DataStore<Preferences>
    private lateinit var context: android.content.Context
    private lateinit var repository: SettingsRepository

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("settings-repo-test")
        context = mockk(relaxed = true)
        dataStoreScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        dataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { tempDir.resolve("settings.preferences_pb").toFile() }
        )
        repository = SettingsRepository(context = context, prefsStore = dataStore)
    }

    @After
    fun tearDown() {
        dataStoreScope.cancel()
        tempDir.toFile().deleteRecursively()
    }

    @Test
    fun updateDisplayName_trimsAndPersists() = runTest {
        repository.updateDisplayName("  Alice  ")
        assertEquals("Alice", repository.displayName.first())
    }

    @Test
    fun updateDisplayName_emptyAfterTrimReturnsFailure() = runTest {
        val result = repository.updateDisplayName("   ")

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun updateDisplayName_over30CharsReturnsFailure() = runTest {
        val result = repository.updateDisplayName("x".repeat(31))

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IllegalArgumentException)
    }

    @Test
    fun updateDisplayName_exactly30CharsAccepted() = runTest {
        val name = "x".repeat(30)
        repository.updateDisplayName(name)
        assertEquals(name, repository.displayName.first())
    }

    @Test
    fun setThemeMode_dataStoreWriteFailureReturnsFailure() = runTest {
        val failingStore = mockk<DataStore<Preferences>>()
        every { failingStore.data } returns MutableStateFlow(emptyPreferences())
        coEvery { failingStore.updateData(any()) } throws IOException("disk full")
        val failingRepository = SettingsRepository(context = context, prefsStore = failingStore)

        val result = failingRepository.setThemeMode(ThemeMode.DARK)

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is IOException)
    }

    @Test
    fun getDeviceId_generatesUuidIfMissing() = runTest {
        val id = repository.getDeviceId()
        assertNotNull(id)
        assertTrue("UUID should be non-blank", id.isNotBlank())
        // Subsequent calls return the same id (persisted)
        assertEquals(id, repository.getDeviceId())
    }

    @Test
    fun themeMode_defaultsToSystem() = runTest {
        assertEquals(ThemeMode.SYSTEM, repository.themeMode.first())
    }

    @Test
    fun setThemeMode_roundTrip() = runTest {
        repository.setThemeMode(ThemeMode.DARK)
        assertEquals(ThemeMode.DARK, repository.themeMode.first())
    }

    @Test
    fun transportMode_defaultsToMultiPath() = runTest {
        assertEquals(TransportMode.MULTI_PATH, repository.transportMode.first())
    }

    @Test
    fun setTransportMode_roundTrip() = runTest {
        repository.setTransportMode(TransportMode.LAN_ONLY)
        assertEquals(TransportMode.LAN_ONLY, repository.transportMode.first())
    }

    @Test
    fun setHapticFeedback_roundTrip() = runTest {
        repository.setHapticFeedback(false)
        assertEquals(false, repository.hapticFeedbackEnabled.first())
    }

    @Test
    fun setDynamicColor_roundTrip() = runTest {
        repository.setDynamicColor(false)
        assertEquals(false, repository.dynamicColorEnabled.first())
    }

    @Test
    fun setBleEnabled_roundTrip() = runTest {
        repository.setBleEnabled(true)
        assertEquals(true, repository.bleEnabled.first())
    }

    @Test
    fun setAppLanguage_roundTrip() = runTest {
        repository.setAppLanguage("ar")
        assertEquals("ar", repository.appLanguage.first())
    }

    @Test
    fun setFontSizeScale_clampsToBounds() = runTest {
        repository.setFontSizeScale(0.1f) // below 0.8 floor
        assertEquals(0.8f, repository.fontSizeScale.first(), 0.001f)
        repository.setFontSizeScale(5.0f) // above 1.5 ceiling
        assertEquals(1.5f, repository.fontSizeScale.first(), 0.001f)
    }

    @Test
    fun setFontSizeScale_inRange_preserved() = runTest {
        repository.setFontSizeScale(1.2f)
        assertEquals(1.2f, repository.fontSizeScale.first(), 0.001f)
    }

    @Test
    fun setNotificationsEnabled_roundTrip() = runTest {
        repository.setNotificationsEnabled(false)
        assertEquals(false, repository.notificationsEnabled.first())
    }

    @Test
    fun setOnboardingCompleted_roundTrip() = runTest {
        assertEquals(false, repository.hasCompletedOnboarding.first())
        repository.setOnboardingCompleted()
        assertEquals(true, repository.hasCompletedOnboarding.first())
        repository.resetOnboardingCompleted()
        assertEquals(false, repository.hasCompletedOnboarding.first())
    }

    @Test
    fun updateAvatarHash_nullRemoves() = runTest {
        repository.updateAvatarHash("abc123")
        assertEquals("abc123", repository.avatarHash.first())
        repository.updateAvatarHash(null)
        assertNull(repository.avatarHash.first())
    }

    @Test
    fun exportBackup_producesJsonContainingAllFields() = runTest {
        repository.updateDisplayName("BackupUser")
        repository.setThemeMode(ThemeMode.LIGHT)
        repository.setBleEnabled(true)
        repository.setTransportMode(TransportMode.AUTO)
        val result = repository.exportBackup()
        assertTrue(result.isSuccess)
        val json = result.getOrThrow()
        assertTrue("json contains display_name", json.contains("\"display_name\""))
        assertTrue("json contains theme_mode", json.contains("\"theme_mode\""))
        assertTrue("json contains ble_enabled", json.contains("\"ble_enabled\""))
        assertTrue("json contains transport_mode", json.contains("\"transport_mode\""))
        assertTrue("json contains export_timestamp", json.contains("\"export_timestamp\""))
    }

    @Test
    fun importBackup_restoresValues() = runTest {
        val backup = mapOf(
            "display_name" to "Imported",
            "theme_mode" to "DARK",
            "dynamic_color" to "false",
            "haptic_feedback" to "false",
            "transport_mode" to "BLE_ONLY",
            "ble_enabled" to "true"
        )
        val json = kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            kotlinx.serialization.json.JsonObject(backup.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) })
        )
        val result = repository.importBackup(json)
        assertTrue(result.isSuccess)
        assertEquals("Imported", repository.displayName.first())
        assertEquals(ThemeMode.DARK, repository.themeMode.first())
        assertEquals(false, repository.dynamicColorEnabled.first())
        assertEquals(false, repository.hapticFeedbackEnabled.first())
        assertEquals(TransportMode.BLE_ONLY, repository.transportMode.first())
        assertEquals(true, repository.bleEnabled.first())
    }

    @Test
    fun importBackup_invalidJsonReturnsFailure() = runTest {
        val result = repository.importBackup("{not valid json")
        assertTrue(result.isFailure)
    }

    private fun backupJson(entries: Map<String, String>): String =
        kotlinx.serialization.json.Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            kotlinx.serialization.json.JsonObject(entries.mapValues { kotlinx.serialization.json.JsonPrimitive(it.value) })
        )

    @Test
    fun importBackup_invalidThemeModeRejectedAndNothingWritten() = runTest {
        repository.updateDisplayName("Before")
        val json = backupJson(
            mapOf(
                "display_name" to "After",
                "theme_mode" to "PURPLE"
            )
        )

        val result = repository.importBackup(json)

        assertTrue("invalid theme_mode must fail the import", result.isFailure)
        assertEquals("Before", repository.displayName.first())
        assertEquals(ThemeMode.SYSTEM, repository.themeMode.first())
    }

    @Test
    fun importBackup_invalidTransportModeRejectedAndNothingWritten() = runTest {
        repository.updateDisplayName("Before")
        val json = backupJson(
            mapOf(
                "display_name" to "After",
                "transport_mode" to "PIGEON"
            )
        )

        val result = repository.importBackup(json)

        assertTrue("invalid transport_mode must fail the import", result.isFailure)
        assertEquals("Before", repository.displayName.first())
        assertEquals(TransportMode.MULTI_PATH, repository.transportMode.first())
    }

    @Test
    fun clearCache_deletesStaleAvatarsAndCoilCacheButKeepsCurrentAvatar() = runTest {
        val filesRoot = Files.createTempDirectory("clearcache-files")
        val cacheRoot = Files.createTempDirectory("clearcache-cache")
        try {
            val avatarsDir = filesRoot.resolve("avatars")
            Files.createDirectories(avatarsDir)
            val current = avatarsDir.resolve("current-hash")
            val stale = avatarsDir.resolve("stale-hash")
            Files.write(current, byteArrayOf(1))
            Files.write(stale, byteArrayOf(2))
            val coilDir = cacheRoot.resolve("image_manager_disk_cache")
            Files.createDirectories(coilDir)
            Files.write(coilDir.resolve("entry"), byteArrayOf(3))
            every { context.filesDir } returns filesRoot.toFile()
            every { context.cacheDir } returns cacheRoot.toFile()
            repository.updateAvatarHash("current-hash")

            val result = repository.clearCache()

            assertTrue(result.isSuccess)
            assertTrue("current avatar must survive clearCache", Files.exists(current))
            assertTrue("stale avatar must be deleted", Files.notExists(stale))
            assertTrue("coil cache must be deleted", Files.notExists(coilDir))
        } finally {
            filesRoot.toFile().deleteRecursively()
            cacheRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearCache_avatarDeletionFailureReturnsFailure() = runTest {
        val filesRoot = Files.createTempDirectory("clearcache-files")
        val avatarsDir = filesRoot.resolve("avatars")
        try {
            Files.createDirectories(avatarsDir)
            val stale = avatarsDir.resolve("stale-hash")
            Files.write(stale, byteArrayOf(1))
            every { context.filesDir } returns filesRoot.toFile()
            every { context.cacheDir } returns filesRoot.toFile()
            // A read-only directory cannot lose entries, so delete() must fail.
            avatarsDir.toFile().setWritable(false)

            val result = repository.clearCache()

            avatarsDir.toFile().setWritable(true)
            assertTrue("failed avatar deletion must fail clearCache", result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue("undeletable file must remain on disk", Files.exists(stale))
        } finally {
            avatarsDir.toFile().setWritable(true)
            filesRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearCache_unlistableAvatarsDirectoryReturnsFailure() = runTest {
        val filesRoot = Files.createTempDirectory("clearcache-files")
        val avatarsDir = filesRoot.resolve("avatars")
        try {
            Files.createDirectories(avatarsDir)
            Files.write(avatarsDir.resolve("stale-hash"), byteArrayOf(1))
            every { context.filesDir } returns filesRoot.toFile()
            every { context.cacheDir } returns filesRoot.toFile()
            // Without read permission an existing directory cannot be listed,
            // so the clear cannot know whether avatars remain.
            avatarsDir.toFile().setReadable(false)

            val result = repository.clearCache()

            avatarsDir.toFile().setReadable(true)
            assertTrue("unlistable avatar directory must fail clearCache", result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue("file in unlistable directory must remain", Files.exists(avatarsDir.resolve("stale-hash")))
        } finally {
            avatarsDir.toFile().setReadable(true)
            filesRoot.toFile().deleteRecursively()
        }
    }

    @Test
    fun clearCache_coilDeletionFailureReturnsFailure() = runTest {
        val cacheRoot = Files.createTempDirectory("clearcache-cache")
        val coilDir = cacheRoot.resolve("image_manager_disk_cache")
        try {
            Files.createDirectories(coilDir)
            val entry = coilDir.resolve("entry")
            Files.write(entry, byteArrayOf(1))
            every { context.filesDir } returns cacheRoot.toFile()
            every { context.cacheDir } returns cacheRoot.toFile()
            // A read-only cache directory keeps its entry, so the recursive
            // delete cannot complete.
            coilDir.toFile().setWritable(false)

            val result = repository.clearCache()

            coilDir.toFile().setWritable(true)
            assertTrue("failed coil deletion must fail clearCache", result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
            assertTrue("undeletable entry must remain on disk", Files.exists(entry))
        } finally {
            coilDir.toFile().setWritable(true)
            cacheRoot.toFile().deleteRecursively()
        }
    }
}
