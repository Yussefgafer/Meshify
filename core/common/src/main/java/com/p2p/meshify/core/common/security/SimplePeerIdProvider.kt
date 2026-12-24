package com.p2p.meshify.core.common.security

import android.content.Context
import com.p2p.meshify.core.util.Logger
import java.util.UUID

/**
 * Simple peer ID provider using a random UUID stored in SharedPreferences.
 *
 * Replaces the previous Keystore-based [PeerIdentityManager] with a lightweight,
 * crash-free implementation. The peer ID is generated once on first launch and
 * persisted across app restarts.
 *
 * This is a plaintext-only identity system — no cryptographic operations,
 * no signatures, no certificates. The peer ID is an opaque identifier
 * used solely for P2P LAN discovery and message routing.
 */
class SimplePeerIdProvider(context: Context) {

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Returns the persistent peer ID, generating a new UUID if this is the first launch.
     */
    fun getPeerId(): String {
        val existing = prefs.getString(KEY_PEER_ID, null)
        if (existing != null) return existing

        val newId = UUID.randomUUID().toString()
        // Synchronous commit: the async apply() could lose the write if the
        // process dies first, and the next launch would then announce a
        // different identity while pinned peer keys still refer to this one.
        // A failed commit still leaves the value in memory for this process.
        val committed = prefs.edit().putString(KEY_PEER_ID, newId).commit()
        if (!committed) {
            Logger.e("SimplePeerIdProvider -> Failed to persist the peer ID", tag = "Security")
        }
        return newId
    }

    /**
     * Resets the peer ID. A new UUID will be generated on the next [getPeerId] call.
     * Use this only for testing or factory-reset scenarios.
     */
    fun resetPeerId() {
        val committed = prefs.edit().remove(KEY_PEER_ID).commit()
        if (!committed) {
            Logger.e("SimplePeerIdProvider -> Failed to persist the peer ID reset", tag = "Security")
        }
    }

    companion object {
        // The exclusions for this file name in
        // app/src/main/res/xml/backup_rules.xml and
        // app/src/main/res/xml/data_extraction_rules.xml must be updated
        // whenever this value changes.
        private const val PREFS_NAME = "com.p2p.meshify.peer_id"
        private const val KEY_PEER_ID = "peer_id"
    }
}
