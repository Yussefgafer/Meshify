package com.p2p.meshify

import android.Manifest
import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2p.meshify.domain.repository.ISettingsRepository
import com.p2p.meshify.testing.android.AppDataIsolation
import com.p2p.meshify.testing.android.DeviceCapabilities
import com.p2p.meshify.testing.android.DeviceTestWait
import com.p2p.meshify.testing.android.FailureDiagnosticsRule
import com.p2p.meshify.testing.android.PermissionTestHelper
import dagger.hilt.android.testing.HiltAndroidRule
import dagger.hilt.android.testing.HiltAndroidTest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import javax.inject.Inject

@RunWith(AndroidJUnit4::class)
@HiltAndroidTest
class HiltInstrumentationSmokeTest {
    @get:Rule(order = 0)
    val hiltRule = HiltAndroidRule(this)

    @get:Rule(order = 1)
    val diagnosticsRule = FailureDiagnosticsRule(ApplicationProvider.getApplicationContext())

    @Inject
    lateinit var settingsRepository: ISettingsRepository

    @Before
    fun setUp() {
        hiltRule.inject()
    }

    @Test
    fun hiltInjectsIntoTestClass() {
        assertNotNull(settingsRepository)
    }

    @Test
    fun androidEntryPointActivityReceivesInjection() {
        ActivityScenario.launch(HiltSmokeActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertNotNull(activity.settingsRepository)
            }
        }
    }

    @Test
    fun waitUntilObservesCondition() {
        var attempts = 0
        DeviceTestWait.waitUntil(timeoutMs = 1_000L) {
            attempts += 1
            attempts >= 2
        }
        assertEquals(2, attempts)
    }

    @Test
    fun waitUntilFailsClearlyOnTimeout() {
        val error = assertThrows(AssertionError::class.java) {
            DeviceTestWait.waitUntil(timeoutMs = 0L) { false }
        }
        assertTrue(error.message.orEmpty().contains("Condition was not met"))
    }

    @Test
    fun deviceCapabilityAssertionAcceptsSupportedApi() {
        DeviceCapabilities.requireApiLevel(26)
    }

    @Test
    fun permissionHelperGrantsRuntimePermission() {
        DeviceCapabilities.requireApiLevel(33)
        val context = ApplicationProvider.getApplicationContext<Context>()
        // The test APK package has no running process, so grant and revoke are both safe there.
        val helper = PermissionTestHelper(context, targetPackage = testPackageName)
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val originallyGranted = helper.isGranted(permission)
        try {
            helper.grant(permission)
            assertTrue(helper.isGranted(permission))
        } finally {
            if (!originallyGranted) helper.revoke(permission)
        }
    }

    @Test
    fun permissionHelperRevokesRuntimePermission() {
        DeviceCapabilities.requireApiLevel(33)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = PermissionTestHelper(context, targetPackage = testPackageName)
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val originallyGranted = helper.isGranted(permission)
        try {
            helper.grant(permission)
            helper.revoke(permission)
            assertFalse(helper.isGranted(permission))
        } finally {
            if (originallyGranted) helper.grant(permission)
        }
    }

    @Test
    fun permissionHelperRevokeOnInstrumentedPackageFailsFast() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val helper = PermissionTestHelper(context)
        val permission = Manifest.permission.POST_NOTIFICATIONS
        val grantedBefore = helper.isGranted(permission)
        val error = assertThrows(AssertionError::class.java) { helper.revoke(permission) }
        assertTrue(error.message.orEmpty().contains("instrumentation runner"))
        // Reaching this line proves the refused revoke left the process and its state untouched.
        assertEquals(grantedBefore, helper.isGranted(permission))
    }

    private val testPackageName: String
        get() = InstrumentationRegistry.getInstrumentation().context.packageName

    @Test
    fun appDataIsolationResetsAndRestoresPreferences() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val preferencesName = "meshify_android_test_isolation_smoke"
        val isolation = AppDataIsolation(context, preferenceNames = setOf(preferencesName))
        val original = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).all.toMap()
        val snapshot = isolation.snapshot()
        try {
            isolation.reset()
            val preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
            assertTrue(preferences.all.isEmpty())
            assertTrue(preferences.edit().putString("smoke", "value").commit())
        } finally {
            snapshot.restore()
        }
        assertEquals(original, context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE).all)
    }

    @Test
    fun appDataIsolationResetsAndRestoresDatabase() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val databaseName = "meshify-android-test-isolation-smoke.db"
        val isolation = AppDataIsolation(context, databaseNames = setOf(databaseName))
        val databaseFile = context.getDatabasePath(databaseName)
        val original = if (databaseFile.isFile) databaseFile.readBytes() else null
        val snapshot = isolation.snapshot()
        try {
            isolation.reset()
            val database = context.openOrCreateDatabase(databaseName, Context.MODE_PRIVATE, null)
            try {
                database.execSQL("CREATE TABLE smoke (value TEXT)")
            } finally {
                database.close()
            }
            assertTrue(databaseFile.isFile)
        } finally {
            snapshot.restore()
        }
        if (original == null) {
            assertFalse(databaseFile.exists())
        } else {
            assertArrayEquals(original, databaseFile.readBytes())
        }
    }
}
