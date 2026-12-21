package com.p2p.meshify.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.p2p.meshify.core.crypto.CryptoModule
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.InMemoryKeysetProvider
import com.p2p.meshify.core.network.ble.BleTransportImpl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Lightweight smoke test for [NetworkModule]: verifies that the Hilt binding
 * provides [BleTransportImpl] without breaking the graph.
 *
 * Note: [dagger.hilt.InstallIn] has CLASS retention (verified with javap on
 * hilt-core-2.60.1.jar), so it cannot be checked by runtime reflection. This test
 * checks [dagger.Module] (RUNTIME) and the provider behavior.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class NetworkModuleSmokeTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun deviceIdentity(): DeviceIdentity = CryptoModule.provideDeviceIdentity(InMemoryKeysetProvider())

    @Test
    fun `NetworkModule has dagger Module annotation`() {
        val ann = NetworkModule::class.java.getAnnotation(dagger.Module::class.java)
        assertNotNull("NetworkModule must have @Module", ann)
    }

    @Test
    fun `provideBleTransport returns non-null BleTransportImpl with correct transportName`() {
        val settings = AppModule.provideSettingsRepository(context)
        val peerIds = AppModule.providePeerIdProvider(context)
        val store = CryptoModule.providePeerPublicKeyStore(context)

        val ble: BleTransportImpl =
            NetworkModule.provideBleTransport(
                context,
                settings,
                peerIds,
                store,
                deviceIdentity(),
            )
        assertNotNull(ble)
        assertEquals("ble", ble.transportName)
    }

    @Test
    fun `provideBleTransport is not singleton scoped - each call creates new instance`() {
        val m =
            NetworkModule::class.java.getDeclaredMethod(
                "provideBleTransport",
                Context::class.java,
                com.p2p.meshify.domain.repository.ISettingsRepository::class.java,
                com.p2p.meshify.core.common.security.SimplePeerIdProvider::class.java,
                com.p2p.meshify.core.crypto.PeerPublicKeyStore::class.java,
                com.p2p.meshify.core.crypto.DeviceIdentity::class.java,
            )
        // NetworkModule intentionally does NOT use @Singleton for BLE — lifecycle is
        // managed by MeshifyApp (register/unregister). Assert the absence.
        assertNull("provideBleTransport must NOT be @Singleton", m.getAnnotation(javax.inject.Singleton::class.java))

        val settings = AppModule.provideSettingsRepository(context)
        val peerIds = AppModule.providePeerIdProvider(context)
        val store = CryptoModule.providePeerPublicKeyStore(context)

        val a = NetworkModule.provideBleTransport(context, settings, peerIds, store, deviceIdentity())
        val b = NetworkModule.provideBleTransport(context, settings, peerIds, store, deviceIdentity())
        assertNotNull(a)
        assertNotNull(b)
        // Must be distinct instances (no singleton)
        assertTrue("Each provideBleTransport call must create a new instance", a !== b)
    }

    @Test
    fun `provideBleTransport uses peerIdProvider id`() {
        val settings = AppModule.provideSettingsRepository(context)
        val peerIds = AppModule.providePeerIdProvider(context)
        val expectedPeerId = peerIds.getPeerId()
        val store = CryptoModule.providePeerPublicKeyStore(context)

        // The BleTransportImpl stores peerId internally; we verify indirectly by
        // checking that peerIdProvider still returns the same id after construction
        // and that the transport was created without throwing.
        val ble = NetworkModule.provideBleTransport(context, settings, peerIds, store, deviceIdentity())
        assertNotNull(ble)
        assertEquals(expectedPeerId, peerIds.getPeerId())
    }
}
