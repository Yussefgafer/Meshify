package com.p2p.meshify.core.crypto

import android.content.Context
import android.content.SharedPreferences
import com.p2p.meshify.core.util.Logger
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * [PeerKeyPersistence] backed by SharedPreferences: one entry per peer id,
 * stored as "<encryptionBase64>\n<signingBase64>" with a missing half encoded
 * as an empty string. Base64 never contains a newline, so the halves split at
 * the first newline. Malformed values are skipped with an error log and never
 * throw, so a corrupt entry cannot break startup or block other peers.
 *
 * Writes are enqueued on a single-threaded executor instead of committing on
 * the caller thread, so a caller on the main thread (the key-accept path)
 * never blocks on disk. The single thread drains the queue in call order,
 * which preserves write order per peer (and across peers). The in-memory pin
 * in [PeerPublicKeyStore] stays authoritative for this process: if a
 * background commit fails, the failure is logged and the pin survives in
 * memory, falling back to first-sight pinning for that peer after a restart.
 * [loadAll] therefore reflects committed writes only; a write still queued
 * on the executor is not visible to it yet.
 */
class SharedPreferencesPeerKeyPersistence(
    context: Context,
    private val writeExecutor: Executor = SHARED_WRITE_EXECUTOR,
) : PeerKeyPersistence {
    companion object {
        // The exclusions for this file name in
        // app/src/main/res/xml/backup_rules.xml and
        // app/src/main/res/xml/data_extraction_rules.xml must be updated
        // whenever this value changes.
        internal const val PREFS_NAME = "meshify_peer_public_keys"

        private val SHARED_WRITE_EXECUTOR: Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "meshify-peer-key-persistence").apply { isDaemon = true }
            }
    }

    private val preferences: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun loadAll(): Map<String, PersistedPeerKeys> {
        val result = mutableMapOf<String, PersistedPeerKeys>()
        for ((peerId, rawValue) in preferences.all) {
            val value = rawValue as? String
            if (value == null) {
                Logger.e(
                    "SharedPreferencesPeerKeyPersistence -> Skipping non-string persisted peer key entry for $peerId",
                    tag = "Crypto",
                )
                continue
            }
            val separatorIndex = value.indexOf('\n')
            if (separatorIndex < 0) {
                Logger.e(
                    "SharedPreferencesPeerKeyPersistence -> Skipping malformed persisted peer key entry for $peerId",
                    tag = "Crypto",
                )
                continue
            }
            val encryptionBase64 = value.substring(0, separatorIndex).ifEmpty { null }
            val signingBase64 = value.substring(separatorIndex + 1).ifEmpty { null }
            if (encryptionBase64 == null && signingBase64 == null) {
                Logger.e(
                    "SharedPreferencesPeerKeyPersistence -> Skipping empty persisted peer key entry for $peerId",
                    tag = "Crypto",
                )
                continue
            }
            result[peerId] = PersistedPeerKeys(encryptionBase64, signingBase64)
        }
        return result
    }

    override fun save(
        peerId: String,
        keys: PersistedPeerKeys,
    ) {
        val value = "${keys.encryptionPublicKeyBase64.orEmpty()}\n${keys.signingPublicKeyBase64.orEmpty()}"
        writeExecutor.execute {
            try {
                val committed = preferences.edit().putString(peerId, value).commit()
                if (!committed) {
                    Logger.e(
                        "SharedPreferencesPeerKeyPersistence -> Failed to persist peer keys for $peerId",
                        tag = "Crypto",
                    )
                }
            } catch (e: Exception) {
                Logger.e(
                    "SharedPreferencesPeerKeyPersistence -> Failed to persist peer keys for $peerId",
                    e,
                    tag = "Crypto",
                )
            }
        }
    }

    override fun remove(peerId: String) {
        writeExecutor.execute {
            try {
                val committed = preferences.edit().remove(peerId).commit()
                if (!committed) {
                    Logger.e(
                        "SharedPreferencesPeerKeyPersistence -> Failed to remove persisted peer keys for $peerId",
                        tag = "Crypto",
                    )
                }
            } catch (e: Exception) {
                Logger.e(
                    "SharedPreferencesPeerKeyPersistence -> Failed to remove persisted peer keys for $peerId",
                    e,
                    tag = "Crypto",
                )
            }
        }
    }
}
