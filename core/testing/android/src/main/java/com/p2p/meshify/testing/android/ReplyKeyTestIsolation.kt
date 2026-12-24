package com.p2p.meshify.testing.android

import android.content.Context
import java.security.KeyStore

/**
 * Prepares the production reply-key preferences for tests that must not rotate
 * or delete the Keystore entry. The timestamp is pinned before any
 * [NotificationHelper] call can take the rotation branch.
 *
 * If the original timestamp is present, it is restored. Otherwise a fresh
 * timestamp is retained so a later call cannot immediately rotate and delete
 * the key.
 */
class ReplyKeyTestIsolation(
    private val context: Context,
) {
    private val preferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var prepared = false
    private var aliasExisted = false
    private var hadTimestamp = false
    private var originalTimestamp = 0L

    fun prepare() {
        if (prepared) return
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        aliasExisted = keyStore.containsAlias(REPLY_SECRET_KEY_ALIAS)
        hadTimestamp = preferences.contains(KEY_TIMESTAMP_KEY)
        originalTimestamp = preferences.getLong(KEY_TIMESTAMP_KEY, 0L)
        val committed =
            preferences.edit().putLong(KEY_TIMESTAMP_KEY, System.currentTimeMillis()).commit()
        if (!committed) throw AssertionError("Could not pin the reply-key timestamp")
        prepared = true
    }

    fun tearDown() {
        if (!prepared) return
        if (aliasExisted && hadTimestamp) {
            val committed = preferences.edit().putLong(KEY_TIMESTAMP_KEY, originalTimestamp).commit()
            if (!committed) throw AssertionError("Could not restore the reply-key timestamp")
        } else {
            val committed =
                preferences.edit().putLong(KEY_TIMESTAMP_KEY, System.currentTimeMillis()).commit()
            if (!committed) throw AssertionError("Could not retain a fresh reply-key timestamp")
        }
        prepared = false
    }

    private companion object {
        const val PREFS_NAME = "notification_helper"
        const val KEY_TIMESTAMP_KEY = "meshify_key_timestamp"
        const val REPLY_SECRET_KEY_ALIAS = "meshify_reply_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    }
}
