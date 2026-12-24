package com.p2p.meshify.core.crypto

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64

/**
 * On-device tests for [SharedPreferencesPeerKeyPersistence].
 *
 * A second [PeerPublicKeyStore] backed by a fresh
 * [SharedPreferencesPeerKeyPersistence] over the same context resolves the
 * persisted entries again. Because Android caches SharedPreferences per
 * process, the tests also read the real prefs file on disk to prove the
 * commits reached storage, which is what a new process reads after a restart.
 */
@RunWith(AndroidJUnit4::class)
class SharedPreferencesPeerKeyPersistenceTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        clearPersistedPeerKeys()
    }

    @After
    fun tearDown() {
        clearPersistedPeerKeys()
    }

    private fun createStore(): PeerPublicKeyStore = PeerPublicKeyStore(persistence = SharedPreferencesPeerKeyPersistence(context))

    private fun clearPersistedPeerKeys() {
        context
            .getSharedPreferences(SharedPreferencesPeerKeyPersistence.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    // Reads the real prefs file SharedPreferences writes for this context.
    // A second store in this process would only see the in-memory cache, so
    // this is the proof that a commit actually reached disk.
    private fun peerKeyPrefsFileText(): String {
        val prefsFile = File(context.dataDir, "shared_prefs/${SharedPreferencesPeerKeyPersistence.PREFS_NAME}.xml")
        return if (prefsFile.exists()) prefsFile.readText(Charsets.UTF_8) else ""
    }

    // Peer-key commits run on a background executor, so assertions on disk
    // state wait for the queued writes to land before creating a new store.
    private fun awaitPrefsFile(condition: (String) -> Boolean, message: String) {
        val deadlineNanos = System.nanoTime() + PERSISTENCE_WAIT_TIMEOUT_MS * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            if (condition(peerKeyPrefsFileText())) return
            Thread.sleep(PERSISTENCE_POLL_INTERVAL_MS)
        }
        fail(message)
    }

    private fun exportKeyBase64(handle: KeysetHandle): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(output))
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    @Test
    fun pinnedKeysSurviveRestart_secondStoreResolvesBothKeysIdentically() {
        val peerIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val encryptionKey = peerIdentity.publicKeyBase64
        val signingKey = peerIdentity.signingPublicKeyBase64

        val first = createStore()
        assertEquals(PeerKeyStoreResult.Stored, first.store("restart-peer", encryptionKey))
        assertEquals(PeerKeyStoreResult.Stored, first.storeSigningKey("restart-peer", signingKey))

        // Before the second store reads anything, wait for the first store's
        // commits to reach the real prefs file on disk.
        awaitPrefsFile(
            {
                it.contains("restart-peer") &&
                    it.contains(encryptionKey) &&
                    it.contains(signingKey)
            },
            "prefs file must contain the peer id, encryption key, and signing key after pinning",
        )

        val second = createStore()
        assertNotNull(second.getIfKnown("restart-peer"))
        assertEquals(encryptionKey, exportKeyBase64(second.getIfKnown("restart-peer")!!))
        assertEquals(signingKey, exportKeyBase64(second.getSigningKeyIfKnown("restart-peer")!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, second.store("restart-peer", encryptionKey))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, second.storeSigningKey("restart-peer", signingKey))
    }

    @Test
    fun differingKeyAfterRestart_conflictsAndKeepsPinnedKey() {
        val pinnedIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val differingIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val pinnedKey = pinnedIdentity.publicKeyBase64
        val differingKey = differingIdentity.publicKeyBase64
        assertNotEquals(pinnedKey, differingKey)

        val first = createStore()
        assertEquals(PeerKeyStoreResult.Stored, first.store("restart-peer", pinnedKey))
        awaitPrefsFile({ it.contains(pinnedKey) }, "pinned key must reach storage before restart")

        val second = createStore()
        assertEquals(PeerKeyStoreResult.Conflict, second.store("restart-peer", differingKey))
        assertEquals(pinnedKey, exportKeyBase64(second.getIfKnown("restart-peer")!!))
    }

    @Test
    fun acceptChangedKeyAfterRestart_persistsReplacement() {
        val oldIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val newIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val oldKey = oldIdentity.publicKeyBase64
        val newKey = newIdentity.publicKeyBase64
        assertNotEquals(oldKey, newKey)

        val first = createStore()
        assertEquals(PeerKeyStoreResult.Stored, first.store("restart-peer", oldKey))
        assertEquals(PeerKeyStoreResult.Conflict, first.store("restart-peer", newKey))
        awaitPrefsFile({ it.contains(oldKey) }, "original pinned key must reach storage before restart")

        // Pending changes are memory-only, so after the restart the change
        // must be offered again before it can be accepted explicitly.
        val second = createStore()
        assertEquals(oldKey, exportKeyBase64(second.getIfKnown("restart-peer")!!))
        assertEquals(PeerKeyStoreResult.Conflict, second.store("restart-peer", newKey))
        assertTrue(second.acceptChangedKey("restart-peer"))
        assertEquals(newKey, exportKeyBase64(second.getIfKnown("restart-peer")!!))
        awaitPrefsFile(
            { it.contains(newKey) && !it.contains(oldKey) },
            "replacement key must reach storage before restart",
        )

        val third = createStore()
        assertEquals(newKey, exportKeyBase64(third.getIfKnown("restart-peer")!!))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, third.store("restart-peer", newKey))
        assertEquals(PeerKeyStoreResult.Conflict, third.store("restart-peer", oldKey))
    }

    @Test
    fun markingSigningOnlyPeerUnsupported_removesPersistedEntry() {
        val peerIdentity = DeviceIdentity(InMemoryKeysetProvider())
        val signingKey = peerIdentity.signingPublicKeyBase64

        val first = createStore()
        assertEquals(PeerKeyStoreResult.Stored, first.storeSigningKey("signing-only-peer", signingKey))
        awaitPrefsFile({ it.contains(signingKey) }, "signing-only key must reach storage before restart")

        val preferences =
            context.getSharedPreferences(SharedPreferencesPeerKeyPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        assertNotNull(preferences.getString("signing-only-peer", null))

        val second = createStore()
        assertEquals(signingKey, exportKeyBase64(second.getSigningKeyIfKnown("signing-only-peer")!!))
        second.markPeerAsUnsupported("signing-only-peer")
        assertNull(second.getSigningKeyIfKnown("signing-only-peer"))
        assertNull(preferences.getString("signing-only-peer", null))
        awaitPrefsFile(
            { !it.contains("signing-only-peer") },
            "prefs file must no longer contain the peer entry after the remove commit",
        )

        val third = createStore()
        assertNull(third.getSigningKeyIfKnown("signing-only-peer"))
        assertNull(third.getIfKnown("signing-only-peer"))
    }

    private companion object {
        const val PERSISTENCE_WAIT_TIMEOUT_MS = 5_000L
        const val PERSISTENCE_POLL_INTERVAL_MS = 25L
    }
}
