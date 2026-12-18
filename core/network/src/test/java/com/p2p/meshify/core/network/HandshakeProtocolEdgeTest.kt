package com.p2p.meshify.core.network

import android.content.Context
import com.p2p.meshify.core.crypto.DeviceKeysetManager
import com.p2p.meshify.core.crypto.KeysetSource
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.crypto.TinkRegistration
import com.p2p.meshify.domain.model.Handshake
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Failure paths of the shared crypto handshake: a corrupt JSON payload must be
 * reported as malformed, and an unusable advertised key must leave the peer's
 * existing key state untouched so a working key is never wiped by bad input.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HandshakeProtocolEdgeTest {
    private fun validPublicKey(): String {
        TinkRegistration.register()
        val context = RuntimeEnvironment.getApplication() as Context
        return DeviceKeysetManager(context, KeysetSource.IN_MEMORY).getPublicKeyBase64()
    }

    @Test
    fun parse_corruptJson_isMalformed() {
        val parsed = HandshakeProtocol.parse("""{"version":4,"name":"Bob" "publicKeyBase64":}""")

        assertTrue(parsed is HandshakeProtocol.ParsedHandshake.Malformed)
    }

    @Test
    fun parse_emptyString_isMalformed() {
        assertTrue(HandshakeProtocol.parse("") is HandshakeProtocol.ParsedHandshake.Malformed)
    }

    @Test
    fun absorb_unusableKey_keepsPreviouslyStoredKey() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)
        store.store("peerBob", validPublicKey())

        HandshakeProtocol.absorb(store, "peerBob", Handshake(name = "Bob", publicKeyBase64 = "not-a-key"))

        assertTrue(store.hasKnownKey("peerBob"))
        assertFalse(store.isKnownUnsupported("peerBob"))
    }

    @Test
    fun absorb_unusableKeyOnFreshPeer_changesNoKeyState() {
        val store = PeerPublicKeyStore(defaultWaitTimeoutMs = 50L)

        HandshakeProtocol.absorb(store, "freshPeer", Handshake(name = "Bob", publicKeyBase64 = "not-a-key"))

        assertFalse(store.hasKnownKey("freshPeer"))
        assertFalse(store.isKnownUnsupported("freshPeer"))
    }
}
