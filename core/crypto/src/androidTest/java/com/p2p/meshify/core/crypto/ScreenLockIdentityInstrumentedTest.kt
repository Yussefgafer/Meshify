package com.p2p.meshify.core.crypto

import android.app.Instrumentation
import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.UiDevice
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.p2p.meshify.testing.android.DeviceCapabilities
import com.p2p.meshify.testing.android.DeviceTestWait
import org.junit.After
import org.junit.Assume
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Asserts that the device identity survives screen sleep and wake. Production
 * identity keys are created without user-authentication binding, so this test
 * covers screen sleep/wake only; credential change or removal is out of scope.
 */
@RunWith(AndroidJUnit4::class)
class ScreenLockIdentityInstrumentedTest {
    private lateinit var context: Context
    private lateinit var instrumentation: Instrumentation
    private lateinit var device: UiDevice

    @Before
    fun setUp() {
        DeviceCapabilities.requireApiLevel(26)
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        instrumentation = InstrumentationRegistry.getInstrumentation()
        device = UiDevice.getInstance(instrumentation)
    }

    @After
    fun tearDown() {
        if (::device.isInitialized) {
            device.wakeUp()
            device.waitForIdle()
        }
    }

    @Test
    fun screenSleepWake_identityRemainsUsableAndScreenIsRestored() {
        val powerManager =
            context.getSystemService(PowerManager::class.java)
                ?: throw AssertionError("PowerManager is unavailable")
        Assume.assumeTrue(
            "Device screen must be interactive before the sleep/wake test",
            powerManager.isInteractive,
        )

        val identity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))
        val encryptionPublicKey = identity.publicKeyBase64
        val signingPublicKey = identity.signingPublicKeyBase64
        val plaintext = "screen-lock identity proof".toByteArray(Charsets.UTF_8)
        val ciphertext =
            identity
                .encryptionPrivateKeyset()
                .publicKeysetHandle
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))

        device.sleep()
        DeviceTestWait.waitUntil(timeoutMs = 10_000L) { !powerManager.isInteractive }
        device.wakeUp()
        DeviceTestWait.waitUntil(timeoutMs = 10_000L) { powerManager.isInteractive }

        val reloaded = DeviceIdentity(AndroidKeystoreKeysetProvider(context))
        assertEquals(encryptionPublicKey, reloaded.publicKeyBase64)
        assertEquals(signingPublicKey, reloaded.signingPublicKeyBase64)
        assertArrayEquals(
            plaintext,
            reloaded
                .encryptionPrivateKeyset()
                .getPrimitive(HybridDecrypt::class.java)
                .decrypt(ciphertext, ByteArray(0)),
        )
        assertTrue("The screen must be interactive after the test", powerManager.isInteractive)
    }
}
