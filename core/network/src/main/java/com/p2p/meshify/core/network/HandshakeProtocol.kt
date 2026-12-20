package com.p2p.meshify.core.network

import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerKeyStoreResult
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.util.Logger
import com.p2p.meshify.domain.model.Handshake
import com.p2p.meshify.domain.model.Payload
import kotlinx.serialization.json.Json

/**
 * Single source of truth for handshake parsing, key absorption and replies,
 * shared by every transport.
 *
 * Why this exists: LAN used to only answer a handshake when the peer was not
 * already in `peerMap`, but the inbound collector registers the sender before
 * dispatching, so the reply was never sent and the initiating peer stayed
 * without a public key (messages then failed with PublicKeyUnavailable and were
 * rolled back). BLE had no handshake-with-key path at all and marked every
 * peer as encryption-unsupported. Both transports now speak the same protocol:
 *
 *  - a fresh handshake is ALWAYS answered exactly once;
 *  - the answer carries our public key and is tagged as a reply via `version`;
 *  - the first key seen for a peer is pinned; a later handshake carrying a
 *    different key for that peer is rejected and the pinned key is kept;
 *  - both the encryption key and the ED25519 verification key are pinned on
 *    first sight, so messages can be authenticated before they are decrypted;
 *  - a handshake without a key marks the peer as legacy only when no key is
 *    pinned; a pinned key is never removed by a keyless handshake;
 *  - malformed input changes NO key state. It must never wipe a working key.
 *
 * The reply marker lives in the existing `version` Int. The `signingPublicKeyBase64`
 * field is a deliberate wire-format addition for sender authentication: builds
 * before it decoded `Handshake` with a strict `Json` and would reject an unknown
 * field. There are no released users, so no compatibility path is kept; both
 * keys are exchanged only by builds that understand this schema.
 */
object HandshakeProtocol {
    const val VERSION_FRESH: Int = 4
    const val VERSION_REPLY: Int = 5
    const val UNKNOWN_NAME: String = "Unknown"

    private val json =
        Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

    /** Parse outcome. [Malformed] must never be fed to [absorb]. */
    sealed interface ParsedHandshake {
        data class Valid(
            val handshake: Handshake,
        ) : ParsedHandshake

        data object Malformed : ParsedHandshake
    }

    /**
     * Parses the JSON handshake. Any other frame, including the old
     * `HELO_<name>` form, is [ParsedHandshake.Malformed]: treating it as a
     * keyless peer would mark an encryption-capable peer as unsupported.
     */
    fun parse(raw: String): ParsedHandshake =
        try {
            if (raw.trimStart().startsWith("{")) {
                ParsedHandshake.Valid(json.decodeFromString<Handshake>(raw))
            } else {
                ParsedHandshake.Malformed
            }
        } catch (e: Exception) {
            Logger.e("Handshake -> Malformed handshake, leaving peer key state untouched", e, tag = "Handshake")
            ParsedHandshake.Malformed
        }

    /**
     * Applies an incoming handshake to the shared key store, keyed by the
     * transport peer id (the same id the cipher is later asked to encrypt for).
     * The first key for a peer is pinned. A failed decode or a differing key
     * leaves the previous state intact, so neither can replace a pinned key.
     */
    fun absorb(
        store: PeerPublicKeyStore?,
        senderId: String,
        handshake: Handshake,
    ) {
        if (store == null) {
            Logger.w("Handshake -> No PeerPublicKeyStore wired; cannot record key for $senderId", tag = "Handshake")
            return
        }
        val key = handshake.publicKeyBase64
        if (key != null) {
            // One lock for both halves, so a concurrent handshake cannot mix
            // this handshake's signing key with another one's encryption key.
            val result = store.applyHandshake(senderId, key, handshake.signingPublicKeyBase64)
            if (result.encryptionResult == PeerKeyStoreResult.Conflict) {
                Logger.e(
                    "Handshake -> Peer $senderId advertised a differing key; rejected it and kept the pinned key",
                    tag = "Handshake",
                )
            }
            if (!store.hasKnownKey(senderId)) {
                Logger.w("Handshake -> Peer $senderId advertised an unusable public key; keeping prior state", tag = "Handshake")
            }
            val signingResult = result.signingResult
            when {
                signingResult == PeerKeyStoreResult.Invalid -> {
                    Logger.e(
                        "Handshake -> Peer $senderId advertised an unusable signing key; left verification state untouched",
                        tag = "Handshake",
                    )
                }

                signingResult == PeerKeyStoreResult.Conflict &&
                    result.encryptionResult != PeerKeyStoreResult.Conflict -> {
                    // A signing conflict under an encryption conflict has already
                    // been retained as the signing half of the same pending change
                    // by applyHandshake; the encryption conflict emitted the event.
                    Logger.e(
                        "Handshake -> Peer $senderId advertised a differing signing key; kept the pinned signing key and retained the advertised one as a pending change",
                        tag = "Handshake",
                    )
                }
            }
        } else {
            store.markPeerAsUnsupported(senderId)
        }
    }

    /** A fresh handshake starts the exchange and must be answered exactly once. */
    fun requiresReply(handshake: Handshake): Boolean = handshake.version != VERSION_REPLY

    /**
     * Builds our own handshake payload, including our public key when available.
     * Returns null when encryption is configured but our public key cannot be
     * read (e.g. the Android Keystore master key was invalidated): a receiver
     * that has no key for us would mark us as not supporting encryption,
     * while a receiver that already pinned our key keeps it. The caller skips
     * the send.
     */
    fun buildPayload(
        senderId: String,
        name: String,
        avatarHash: String?,
        identity: DeviceIdentity?,
        isReply: Boolean,
    ): Payload? {
        val publicKey =
            if (identity == null) {
                null
            } else {
                try {
                    identity.publicKeyBase64
                } catch (e: Exception) {
                    Logger.e("Handshake -> Cannot read our public key; skipping handshake", e, tag = "Handshake")
                    null
                }
            }
        if (identity != null && publicKey == null) {
            Logger.e("Handshake -> Cannot read our public key; skipping handshake", tag = "Handshake")
            return null
        }
        val signingKey =
            if (identity == null) {
                null
            } else {
                try {
                    identity.signingPublicKeyBase64
                } catch (e: Exception) {
                    Logger.e("Handshake -> Cannot read our signing key; peers cannot verify our messages", e, tag = "Handshake")
                    null
                }
            }
        if (identity != null && signingKey == null) {
            Logger.e("Handshake -> Cannot read our signing key; peers will reject our messages until it is available", tag = "Handshake")
        }
        val handshake =
            Handshake(
                version = if (isReply) VERSION_REPLY else VERSION_FRESH,
                name = name,
                avatarHash = avatarHash,
                publicKeyBase64 = publicKey,
                signingPublicKeyBase64 = signingKey,
            )
        return Payload(
            senderId = senderId,
            type = Payload.PayloadType.HANDSHAKE,
            data = json.encodeToString(Handshake.serializer(), handshake).toByteArray(),
        )
    }

    /**
     * Re-emits the parsed handshake as JSON so the ingestion layer reads the
     * same format [parse] accepts, including the peer's avatar hash when it was
     * advertised. The payload id and sender are preserved.
     */
    fun toDisplayPayload(
        payload: Payload,
        handshake: Handshake,
    ): Payload = payload.copy(data = json.encodeToString(Handshake.serializer(), handshake).toByteArray())
}
