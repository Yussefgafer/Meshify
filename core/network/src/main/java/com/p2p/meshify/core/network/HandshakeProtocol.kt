package com.p2p.meshify.core.network

import com.p2p.meshify.core.crypto.MessageCipher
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
 * already in `peerMap` — but the inbound collector registers the sender before
 * dispatching, so the reply was never sent and the initiating peer stayed
 * without a public key (messages then failed with PublicKeyUnavailable and were
 * rolled back). BLE had no handshake-with-key path at all and marked every
 * peer as encryption-unsupported. Both transports now speak the same protocol:
 *
 *  - a fresh handshake is ALWAYS answered exactly once;
 *  - the answer carries our public key and is tagged as a reply via `version`;
 *  - a handshake without a key marks the peer as legacy (no encryption);
 *  - malformed input changes NO key state — it must never wipe a working key.
 *
 * The reply marker lives in the existing `version` Int, not in a new JSON field:
 * v1.1.5 peers decode `Handshake` with a strict `Json`, so an extra `isReply`
 * key would throw, be treated as a keyless handshake, and delete the peer's
 * stored key.
 */
object HandshakeProtocol {
    const val VERSION_FRESH: Int = 4
    const val VERSION_REPLY: Int = 5
    const val UNKNOWN_NAME: String = "Unknown"

    private const val LEGACY_PREFIX = "HELO_"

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
     * Parses the current JSON handshake or the legacy `HELO_<name>` plaintext
     * form. Corrupt/unrecognised input is reported as [ParsedHandshake.Malformed]
     * instead of being misread as a legacy peer (which would delete its key).
     */
    fun parse(raw: String): ParsedHandshake =
        try {
            when {
                raw.trimStart().startsWith("{") -> {
                    ParsedHandshake.Valid(json.decodeFromString<Handshake>(raw))
                }

                raw.startsWith(LEGACY_PREFIX) -> {
                    ParsedHandshake.Valid(Handshake(name = raw.removePrefix(LEGACY_PREFIX)))
                }

                else -> {
                    ParsedHandshake.Malformed
                }
            }
        } catch (e: Exception) {
            Logger.e("Handshake -> Malformed handshake, leaving peer key state untouched", e, tag = "Handshake")
            ParsedHandshake.Malformed
        }

    /**
     * Applies an incoming handshake to the shared key store, keyed by the
     * transport peer id (the same id the cipher is later asked to encrypt for).
     * A failed key decode leaves the previous state intact — no downgrade.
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
            store.store(senderId, key)
            if (!store.hasKnownKey(senderId)) {
                Logger.w("Handshake -> Peer $senderId advertised an unusable public key; keeping prior state", tag = "Handshake")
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
     * read (e.g. the Android Keystore master key was invalidated): sending a
     * keyless handshake would make the receiver mark us as a plaintext-only
     * peer and delete the key it already has for us. The caller skips the send.
     */
    fun buildPayload(
        senderId: String,
        name: String,
        avatarHash: String?,
        cipher: MessageCipher?,
        isReply: Boolean,
    ): Payload? {
        val publicKey = if (cipher == null) null else runCatching { cipher.getPublicKeyBase64() }.getOrNull()
        if (cipher != null && publicKey == null) {
            Logger.w("Handshake -> Cannot read our public key; skipping handshake", tag = "Handshake")
            return null
        }
        val handshake =
            Handshake(
                version = if (isReply) VERSION_REPLY else VERSION_FRESH,
                name = name,
                avatarHash = avatarHash,
                publicKeyBase64 = publicKey,
            )
        return Payload(
            senderId = senderId,
            type = Payload.PayloadType.HANDSHAKE,
            data = json.encodeToString(Handshake.serializer(), handshake).toByteArray(),
        )
    }

    /**
     * Name-only form re-emitted to the ingestion layer, preserving the legacy
     * `HELO_<name>` contract the repository's handshake handler expects for UI.
     */
    fun toDisplayPayload(
        payload: Payload,
        handshake: Handshake,
    ): Payload = payload.copy(data = "$LEGACY_PREFIX${handshake.name}".toByteArray())
}
