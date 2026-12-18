package com.p2p.meshify.core.crypto

import com.google.crypto.tink.CleartextKeysetHandle
import com.google.crypto.tink.JsonKeysetWriter
import com.google.crypto.tink.KeysetHandle
import com.google.crypto.tink.hybrid.HybridConfig
import com.google.crypto.tink.hybrid.HybridKeyTemplates
import com.google.crypto.tink.signature.SignatureConfig
import com.google.crypto.tink.signature.SignatureKeyTemplates
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.Base64

/**
 * A differing key advertised for a pinned peer is retained as a pending change
 * and replaces the pinned key only through [PeerPublicKeyStore.acceptChangedKey],
 * which exists solely for the user's explicit confirmation. Without that call
 * the pinned key and fingerprint never change.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PeerKeyChangeAcceptTest {
    private lateinit var store: PeerPublicKeyStore

    @Before
    fun setUp() {
        HybridConfig.register()
        SignatureConfig.register()
        store = PeerPublicKeyStore(defaultWaitTimeoutMs = 200L)
    }

    private fun generateKeyset(): KeysetHandle = KeysetHandle.generateNew(HybridKeyTemplates.ECIES_P256_HKDF_HMAC_SHA256_AES128_GCM)

    private fun exportKeyBase64(handle: KeysetHandle): String {
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle, JsonKeysetWriter.withOutputStream(output))
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    private fun exportPublicBase64(handle: KeysetHandle): String = exportKeyBase64(handle.publicKeysetHandle)

    private fun generateSigningPublicBase64(): String {
        val handle = KeysetHandle.generateNew(SignatureKeyTemplates.ED25519)
        val output = ByteArrayOutputStream()
        CleartextKeysetHandle.write(handle.publicKeysetHandle, JsonKeysetWriter.withOutputStream(output))
        return Base64.getEncoder().encodeToString(output.toByteArray())
    }

    @Test
    fun conflict_retainsTheRejectedKeyUntilTheUserAccepts() {
        val peerId = "peer-conflict"
        val firstKey = exportPublicBase64(generateKeyset())
        val secondKey = exportPublicBase64(generateKeyset())
        assertNotEquals(firstKey, secondKey)

        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, firstKey))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, secondKey))

        // Until the accept, the pinned key is untouched.
        assertEquals(firstKey, exportKeyBase64(store.getIfKnown(peerId)!!))

        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(secondKey, exportKeyBase64(store.getIfKnown(peerId)!!))
    }

    @Test
    fun accept_replacesPinnedKeyAndItsFingerprint_andConsumesThePendingChange() {
        val peerId = "peer-accept"
        val firstKey = exportPublicBase64(generateKeyset())
        val secondKey = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, firstKey))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, secondKey))
        val pinnedBefore = store.getIfKnown(peerId)
        assertNotNull(pinnedBefore)

        assertTrue(store.acceptChangedKey(peerId))

        val pinnedAfter = store.getIfKnown(peerId)
        assertNotNull(pinnedAfter)
        assertNotSame(pinnedBefore, pinnedAfter)
        assertEquals(secondKey, exportKeyBase64(pinnedAfter!!))
        // The fingerprint map followed the new key: re-advertising it is
        // idempotent now instead of raising another conflict.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, secondKey))
        // The pending change was consumed, so a second accept finds nothing.
        assertFalse(store.acceptChangedKey(peerId))
    }

    @Test
    fun accept_withNoPendingChange_returnsFalseAndChangesNothing() {
        assertFalse(store.acceptChangedKey("never-seen"))

        val peerId = "peer-no-pending"
        val key = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, key))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(key, exportKeyBase64(store.getIfKnown(peerId)!!))
    }

    @Test
    fun awaitKey_afterAccept_returnsTheAcceptedKey() =
        runTest {
            val peerId = "peer-await-accept"
            val firstKey = exportPublicBase64(generateKeyset())
            val secondKey = exportPublicBase64(generateKeyset())
            assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, firstKey))
            assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, secondKey))

            assertTrue(store.acceptChangedKey(peerId))

            val key = store.awaitKey(peerId, timeoutMs = 100L)
            assertNotNull(key)
            assertEquals(secondKey, exportKeyBase64(key!!))
        }

    @Test
    fun accept_signingOnlyChange_leavesInFlightEncryptionWaiterUntouched() =
        runTest {
            val peerId = "peer-signing-waiter"
            // No encryption key is pinned for this peer, so awaitKey really waits.
            assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, generateSigningPublicBase64()))
            assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, generateSigningPublicBase64()))

            val waiter = async { store.awaitKey(peerId, timeoutMs = 150L) }
            runCurrent()

            assertTrue(store.acceptChangedKey(peerId))

            // Only a signing change was pending; the encryption waiter must not
            // be completed by the accept.
            assertNull(waiter.await())
        }

    @Test
    fun accept_replacesThePinnedSigningKey() {
        val peerId = "peer-signing"
        val firstSigning = generateSigningPublicBase64()
        val secondSigning = generateSigningPublicBase64()
        assertNotEquals(firstSigning, secondSigning)

        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, firstSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, secondSigning))
        assertEquals(firstSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))

        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(secondSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
        // The signing fingerprint followed the new key as well.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.storeSigningKey(peerId, secondSigning))
    }

    @Test
    fun accept_withOnlyPendingSigningKey_leavesTheEncryptionKeyUntouched() {
        val peerId = "peer-encryption-untouched"
        val encryptionKey = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, encryptionKey))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, generateSigningPublicBase64()))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, generateSigningPublicBase64()))

        assertTrue(store.acceptChangedKey(peerId))

        assertEquals(encryptionKey, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertFalse(store.acceptChangedKey(peerId))
    }

    @Test
    fun applyHandshake_withoutPinnedSigningKey_retainsTheCandidateWithTheEncryptionConflict() {
        val peerId = "peer-candidate"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val candidate = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))

        val result = store.applyHandshake(peerId, differingEncryption, candidate)

        assertEquals(PeerKeyStoreResult.Conflict, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Conflict, result.signingResult)
        // The candidate is not exposed as the peer's signing key before accept.
        assertNull(store.getSigningKeyIfKnown(peerId))
        assertTrue(store.hasPendingKeyChange(peerId))

        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(candidate, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
        assertFalse(store.hasPendingKeyChange(peerId))
    }

    @Test
    fun applyHandshake_conflictWithPinnedSigningKey_tracksOnlyADifferingKey() {
        val peerId = "peer-candidate-pinned"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinned = generateSigningPublicBase64()
        val differing = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinned))
        assertNotEquals(pinned, differing)

        // Re-advertising the pinned signing alongside the differing encryption
        // retains only the encryption change.
        val matching = store.applyHandshake(peerId, differingEncryption, pinned)
        assertEquals(PeerKeyStoreResult.Conflict, matching.encryptionResult)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, matching.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))
        assertEquals(pinned, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))

        // A differing signing key is retained without replacing the pinned one.
        val differingResult = store.applyHandshake(peerId, differingEncryption, differing)
        assertEquals(PeerKeyStoreResult.Conflict, differingResult.encryptionResult)
        assertEquals(PeerKeyStoreResult.Conflict, differingResult.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))
        assertEquals(pinned, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))

        // Returning to the pinned encryption key drops the whole pending change.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, pinnedEncryption))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinned, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun applyHandshake_conflictWithMalformedSigningKey_leavesSigningStateUntouched() {
        val peerId = "peer-candidate-invalid"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinned = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinned))

        val result = store.applyHandshake(peerId, differingEncryption, "not-a-keyset")

        assertEquals(PeerKeyStoreResult.Conflict, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Invalid, result.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))
        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinned, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun hasPendingKeyChange_isTrueOnlyWhileARejectedKeyIsRetained() {
        val peerId = "peer-pending"
        val firstKey = exportPublicBase64(generateKeyset())
        val secondKey = exportPublicBase64(generateKeyset())
        assertFalse(store.hasPendingKeyChange(peerId))

        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, firstKey))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, secondKey))
        assertTrue(store.hasPendingKeyChange(peerId))

        assertTrue(store.acceptChangedKey(peerId))
        assertFalse(store.hasPendingKeyChange(peerId))
    }

    @Test
    fun rejectChangedKey_dropsThePendingChangeAndKeepsThePinnedKeys() {
        val peerId = "peer-reject"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differingSigning))
        assertTrue(store.hasPendingKeyChange(peerId))

        store.rejectChangedKey(peerId)

        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun readvertisingBothPinnedKeysAfterAConflict_dropsTheWholePendingChange() {
        val peerId = "peer-return-both"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differingSigning))
        assertTrue(store.hasPendingKeyChange(peerId))

        // Returning to the pinned encryption key drops the whole pending
        // change, including the signing half the peer no longer advertises.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, pinnedEncryption))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.storeSigningKey(peerId, pinnedSigning))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun readvertisingThePinnedEncryptionKeyWithoutASigningKey_dropsTheSigningCandidateToo() {
        val peerId = "peer-return-encryption-only"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differingSigning))
        assertTrue(store.hasPendingKeyChange(peerId))

        // The pinned encryption key returns without any signing key: the whole
        // pending change is dropped, so the retained signing key cannot be
        // pinned later.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, pinnedEncryption))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun newEncryptionConflictWithoutSigningKey_dropsTheEarlierSigningCandidate() {
        val peerId = "peer-new-encryption-conflict"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val signingCandidate = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        // A signing conflict leaves a signing candidate pending.
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, signingCandidate))
        assertTrue(store.hasPendingKeyChange(peerId))

        // A new encryption conflict without a signing key replaces the whole
        // pending change, so the earlier signing candidate is gone.
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertTrue(store.hasPendingKeyChange(peerId))
        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
        assertFalse(store.hasPendingKeyChange(peerId))
    }

    @Test
    fun applyHandshake_conflict_keepsAnAlreadyPendingEncryptionKeyAlongsideTheSigningCandidate() {
        val peerId = "peer-candidate-with-encryption"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val candidateSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))

        val result = store.applyHandshake(peerId, differingEncryption, candidateSigning)

        assertEquals(PeerKeyStoreResult.Conflict, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Conflict, result.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))
        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(candidateSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun readvertisingThePinnedSigningKeyWhileEncryptionIsPending_keepsTheEncryptionChange() {
        val peerId = "peer-return-signing-with-encryption"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differingSigning))

        // Matching the pinned signing key drops only the signing half; the
        // pending encryption change is still accepted.
        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.storeSigningKey(peerId, pinnedSigning))
        assertTrue(store.hasPendingKeyChange(peerId))
        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun firstSigningKeyPin_keepsThePendingEncryptionChange() {
        val peerId = "peer-first-signing"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val firstSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingEncryption))
        assertTrue(store.hasPendingKeyChange(peerId))

        // Pinning the first signing key drops only a pending signing
        // candidate; the pending encryption change survives for its own
        // explicit accept and does not overwrite the just-pinned signing key.
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, firstSigning))
        assertTrue(store.hasPendingKeyChange(peerId))
        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(firstSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
        assertFalse(store.hasPendingKeyChange(peerId))
    }

    @Test
    fun advertisingThePinnedEncryptionKeyAgain_dropsThePendingEncryptionChange() {
        val peerId = "peer-return-encryption"
        val pinnedKey = exportPublicBase64(generateKeyset())
        val differingKey = exportPublicBase64(generateKeyset())
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedKey))
        assertEquals(PeerKeyStoreResult.Conflict, store.store(peerId, differingKey))
        assertTrue(store.hasPendingKeyChange(peerId))

        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.store(peerId, pinnedKey))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinnedKey, exportKeyBase64(store.getIfKnown(peerId)!!))
    }

    @Test
    fun advertisingThePinnedSigningKeyAgain_dropsThePendingSigningChange() {
        val peerId = "peer-return-signing"
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differingSigning))
        assertTrue(store.hasPendingKeyChange(peerId))

        assertEquals(PeerKeyStoreResult.AlreadyPinned, store.storeSigningKey(peerId, pinnedSigning))
        assertFalse(store.hasPendingKeyChange(peerId))
        assertFalse(store.acceptChangedKey(peerId))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun applyHandshake_storesBothKeysOnFirstSight() {
        val peerId = "peer-handshake-first"
        val encryption = exportPublicBase64(generateKeyset())
        val signing = generateSigningPublicBase64()

        val result = store.applyHandshake(peerId, encryption, signing)

        assertEquals(PeerKeyStoreResult.Stored, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Stored, result.signingResult)
        assertEquals(encryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(signing, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
        assertFalse(store.hasPendingKeyChange(peerId))
    }

    @Test
    fun applyHandshake_conflict_retainsBothHalvesForOneAccept() {
        val peerId = "peer-handshake-conflict"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        val differingSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))

        val result = store.applyHandshake(peerId, differingEncryption, differingSigning)

        assertEquals(PeerKeyStoreResult.Conflict, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.Conflict, result.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))

        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(differingSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun applyHandshake_conflictWithThePinnedSigningKey_retainsOnlyTheEncryptionHalf() {
        val peerId = "peer-handshake-conflict-matching-signing"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val differingEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))

        val result = store.applyHandshake(peerId, differingEncryption, pinnedSigning)

        assertEquals(PeerKeyStoreResult.Conflict, result.encryptionResult)
        assertEquals(PeerKeyStoreResult.AlreadyPinned, result.signingResult)
        assertTrue(store.hasPendingKeyChange(peerId))

        assertTrue(store.acceptChangedKey(peerId))
        assertEquals(differingEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun applyHandshake_invalidEncryptionKey_leavesSigningStateUntouched() {
        val peerId = "peer-handshake-invalid"
        val pinnedEncryption = exportPublicBase64(generateKeyset())
        val pinnedSigning = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.store(peerId, pinnedEncryption))
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinnedSigning))

        val result = store.applyHandshake(peerId, "not-a-keyset", generateSigningPublicBase64())

        assertEquals(PeerKeyStoreResult.Invalid, result.encryptionResult)
        assertNull(result.signingResult)
        assertFalse(store.hasPendingKeyChange(peerId))
        assertEquals(pinnedEncryption, exportKeyBase64(store.getIfKnown(peerId)!!))
        assertEquals(pinnedSigning, exportKeyBase64(store.getSigningKeyIfKnown(peerId)!!))
    }

    @Test
    fun markPeerAsUnsupported_dropsARetainedSigningCandidate() {
        val peerId = "peer-unsupported-pending"
        val pinned = generateSigningPublicBase64()
        val differing = generateSigningPublicBase64()
        assertEquals(PeerKeyStoreResult.Stored, store.storeSigningKey(peerId, pinned))
        assertEquals(PeerKeyStoreResult.Conflict, store.storeSigningKey(peerId, differing))
        assertTrue(store.hasPendingKeyChange(peerId))

        store.markPeerAsUnsupported(peerId)

        assertFalse(store.hasPendingKeyChange(peerId))
        assertTrue(store.isKnownUnsupported(peerId))
    }
}
