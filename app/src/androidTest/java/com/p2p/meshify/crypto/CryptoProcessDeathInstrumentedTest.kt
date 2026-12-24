package com.p2p.meshify.crypto

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import android.os.SystemClock
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.crypto.tink.HybridDecrypt
import com.google.crypto.tink.HybridEncrypt
import com.google.crypto.tink.PublicKeySign
import com.google.crypto.tink.PublicKeyVerify
import com.p2p.meshify.core.crypto.AndroidKeystoreKeysetProvider
import com.p2p.meshify.core.crypto.DeviceIdentity
import com.p2p.meshify.core.crypto.PeerKeyStoreResult
import com.p2p.meshify.core.crypto.PeerPublicKeyStore
import com.p2p.meshify.core.crypto.SharedPreferencesPeerKeyPersistence
import com.p2p.meshify.core.crypto.TinkRegistration
import com.p2p.meshify.core.util.NotificationHelper
import org.json.JSONObject
import org.junit.Assume
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.security.KeyStore
import java.util.Base64

/**
 * Host-driven process-death checks. A writer commits its state and remains
 * alive until the host force-stops the app; a reader then runs in a new
 * instrumentation process and verifies that its PID differs. Identity and
 * ordinary reply phases do not delete Keystore entries. Rotation phases reset
 * only the reply alias and its preferences, then leave a fresh usable key.
 *
 * All six phases require the instrumentation arguments
 * {@code allow_destructive_identity_tests=true}, {@code suite}, and {@code mode}.
 * Without them, every test is skipped via [Assume] and no production state is touched.
 *
 * Recovery: the reader phase restores identity and reply-key state in a {@code finally}
 * block, but if the host driver is interrupted between writer and reader, rerun the
 * reader phase for the same suite to restore state. The host driver
 * {@code scripts/run-crypto-process-death.sh} enforces the writer-PID-gone assertion
 * and always runs the reader.
 */
@RunWith(AndroidJUnit4::class)
class CryptoProcessDeathInstrumentedTest {
    private lateinit var context: Context
    private lateinit var testPreferences: SharedPreferences

    @Before
    fun setUp() {
        TinkRegistration.register()
        context = ApplicationProvider.getApplicationContext()
        testPreferences = context.getSharedPreferences(TEST_PREFERENCES, Context.MODE_PRIVATE)
    }

    @Test
    fun identityWriter() {
        requirePhase(SUITE_IDENTITY, MODE_WRITER)
        writeIdentity()
    }

    @Test
    fun identityReader() {
        requirePhase(SUITE_IDENTITY, MODE_READER)
        readIdentity()
    }

    @Test
    fun replyWriter() {
        requirePhase(SUITE_REPLY, MODE_WRITER)
        writeReplySignature()
    }

    @Test
    fun replyReader() {
        requirePhase(SUITE_REPLY, MODE_READER)
        readReplySignature()
    }

    @Test
    fun rotationWriter() {
        requirePhase(SUITE_ROTATION, MODE_WRITER)
        writeRotatedReplySignature()
    }

    @Test
    fun rotationReader() {
        requirePhase(SUITE_ROTATION, MODE_READER)
        readRotatedReplySignature()
    }

    private fun writeIdentity() {
        if (testPreferences.contains(IDENTITY_ENCRYPTION_BACKUP)) {
            restoreIdentity()
        }
        snapshotStringPreferences(ENCRYPTION_PREFERENCES, IDENTITY_ENCRYPTION_BACKUP)
        snapshotStringPreferences(SIGNING_PREFERENCES, IDENTITY_SIGNING_BACKUP)

        val peerPreferences = context.getSharedPreferences(PEER_PREFERENCES, Context.MODE_PRIVATE)
        val oldPeerValue = peerPreferences.getString(PEER_ID, null)
        val peerBackup = testPreferences.edit().putBoolean(IDENTITY_PEER_HAD_VALUE, oldPeerValue != null)
        if (oldPeerValue != null) peerBackup.putString(IDENTITY_PEER_VALUE, oldPeerValue)
        commit(peerBackup, "Could not back up the peer-key test entry")

        clearPreferences(ENCRYPTION_PREFERENCES)
        clearPreferences(SIGNING_PREFERENCES)
        commit(peerPreferences.edit().remove(PEER_ID), "Could not clear the peer-key test entry")

        val identity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))
        val encryptionPublicKey = identity.publicKeyBase64
        val signingPublicKey = identity.signingPublicKeyBase64
        val plaintext = PLAINTEXT.toByteArray(Charsets.UTF_8)
        val ciphertext =
            identity
                .encryptionPrivateKeyset()
                .publicKeysetHandle
                .getPrimitive(HybridEncrypt::class.java)
                .encrypt(plaintext, ByteArray(0))
        val signature =
            identity
                .signingPrivateKeyset()
                .getPrimitive(PublicKeySign::class.java)
                .sign(plaintext)
        val peerStore =
            PeerPublicKeyStore(persistence = SharedPreferencesPeerKeyPersistence(context))
        assertEquals(PeerKeyStoreResult.Stored, peerStore.store(PEER_ID, encryptionPublicKey))
        assertEquals(PeerKeyStoreResult.Stored, peerStore.storeSigningKey(PEER_ID, signingPublicKey))

        commit(
            testPreferences.edit()
                .putLong(IDENTITY_WRITER_PID, Process.myPid().toLong())
                .putString(IDENTITY_ENCRYPTION_PUBLIC_KEY, encryptionPublicKey)
                .putString(IDENTITY_SIGNING_PUBLIC_KEY, signingPublicKey)
                .putString(IDENTITY_CIPHERTEXT, Base64.getEncoder().encodeToString(ciphertext))
                .putString(IDENTITY_SIGNATURE, Base64.getEncoder().encodeToString(signature)),
            "Could not commit the identity writer state",
        )
        awaitHostForceStop(readyFile(IDENTITY_READY_FILE))
    }

    private fun readIdentity() {
        try {
            assertWriterProcessDied(IDENTITY_WRITER_PID)
            val encryptionPublicKey = requiredString(IDENTITY_ENCRYPTION_PUBLIC_KEY)
            val signingPublicKey = requiredString(IDENTITY_SIGNING_PUBLIC_KEY)
            val identity = DeviceIdentity(AndroidKeystoreKeysetProvider(context))
            assertEquals(encryptionPublicKey, identity.publicKeyBase64)
            assertEquals(signingPublicKey, identity.signingPublicKeyBase64)

            val plaintext = PLAINTEXT.toByteArray(Charsets.UTF_8)
            val ciphertext = Base64.getDecoder().decode(requiredString(IDENTITY_CIPHERTEXT))
            assertArrayEquals(
                plaintext,
                identity
                    .encryptionPrivateKeyset()
                    .getPrimitive(HybridDecrypt::class.java)
                    .decrypt(ciphertext, ByteArray(0)),
            )
            val signature = Base64.getDecoder().decode(requiredString(IDENTITY_SIGNATURE))
            identity
                .signingPrivateKeyset()
                .publicKeysetHandle
                .getPrimitive(PublicKeyVerify::class.java)
                .verify(signature, plaintext)

            val peerStore =
                PeerPublicKeyStore(persistence = SharedPreferencesPeerKeyPersistence(context))
            assertEquals(PeerKeyStoreResult.AlreadyPinned, peerStore.store(PEER_ID, encryptionPublicKey))
            assertEquals(
                PeerKeyStoreResult.AlreadyPinned,
                peerStore.storeSigningKey(PEER_ID, signingPublicKey),
            )
        } finally {
            restoreIdentity()
        }
    }

    private fun writeReplySignature() {
        if (testPreferences.contains(REPLY_TIMESTAMP_BACKUP)) {
            restoreReplySignature()
        }
        val replyPreferences = context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
        val hadTimestamp = replyPreferences.contains(REPLY_TIMESTAMP_KEY)
        val oldTimestamp = replyPreferences.getLong(REPLY_TIMESTAMP_KEY, 0L)
        val aliasExisted = keyStoreContains(REPLY_KEY_ALIAS)
        commit(
            testPreferences.edit()
                .putBoolean(REPLY_TIMESTAMP_BACKUP, true)
                .putBoolean(REPLY_HAD_TIMESTAMP, hadTimestamp)
                .putLong(REPLY_OLD_TIMESTAMP, oldTimestamp)
                .putBoolean(REPLY_ALIAS_EXISTED, aliasExisted),
            "Could not back up the reply-key test state",
        )

        // Pin the timestamp before calling production code so this test cannot
        // enter the rotation branch or delete the existing reply key.
        commit(
            replyPreferences.edit().putLong(REPLY_TIMESTAMP_KEY, System.currentTimeMillis()),
            "Could not pin the reply-key timestamp",
        )
        val timestamp = System.currentTimeMillis()
        val signature = NotificationHelper(context).generateReplySignature(REPLY_CHAT_ID, timestamp)
        commit(
            testPreferences.edit()
                .putLong(REPLY_WRITER_PID, Process.myPid().toLong())
                .putString(REPLY_SIGNATURE, signature)
                .putLong(REPLY_SIGNATURE_TIMESTAMP, timestamp),
            "Could not commit the reply writer state",
        )
        awaitHostForceStop(readyFile(REPLY_READY_FILE))
    }

    private fun readReplySignature() {
        try {
            assertWriterProcessDied(REPLY_WRITER_PID)
            val replyPreferences = context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
            val keyTimestamp = replyPreferences.getLong(REPLY_TIMESTAMP_KEY, 0L)
            if (System.currentTimeMillis() - keyTimestamp > REPLY_ROTATION_INTERVAL_MS) {
                throw AssertionError("Reply-key rotation would be required; refusing to rotate in this phase")
            }
            val helper = NotificationHelper(context)
            assertTrue(
                helper.verifyReplySignature(
                    REPLY_CHAT_ID,
                    requiredString(REPLY_SIGNATURE),
                    testPreferences.getLong(REPLY_SIGNATURE_TIMESTAMP, 0L),
                ),
            )
        } finally {
            restoreReplySignature()
        }
    }

    private fun writeRotatedReplySignature() {
        resetReplyKey()
        val rotation = rotateReplyKey()
        commit(
            testPreferences.edit()
                .putLong(ROTATION_WRITER_PID, Process.myPid().toLong())
                .putString(ROTATION_OLD_SIGNATURE, rotation.oldSignature)
                .putLong(ROTATION_OLD_TIMESTAMP, rotation.oldTimestamp)
                .putString(ROTATION_SIGNATURE, rotation.newSignature)
                .putLong(ROTATION_SIGNATURE_TIMESTAMP, rotation.newTimestamp),
            "Could not commit the rotated reply writer state",
        )
        awaitHostForceStop(readyFile(ROTATION_READY_FILE))
    }

    private fun readRotatedReplySignature() {
        try {
            assertWriterProcessDied(ROTATION_WRITER_PID)
            val helper = NotificationHelper(context)
            val signature = requiredString(ROTATION_SIGNATURE)
            val timestamp = testPreferences.getLong(ROTATION_SIGNATURE_TIMESTAMP, 0L)
            assertTrue(helper.verifyReplySignature(REPLY_CHAT_ID, signature, timestamp))
            assertFalse(
                helper.verifyReplySignature(
                    REPLY_CHAT_ID,
                    requiredString(ROTATION_OLD_SIGNATURE),
                    testPreferences.getLong(ROTATION_OLD_TIMESTAMP, 0L),
                ),
            )
            assertTrue(keyStoreContains(REPLY_KEY_ALIAS))
            val keyTimestamp = context
                .getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
                .getLong(REPLY_TIMESTAMP_KEY, 0L)
            assertTrue(System.currentTimeMillis() - keyTimestamp <= REPLY_ROTATION_INTERVAL_MS)
        } finally {
            resetReplyKey()
            clearTestKeys(
                ROTATION_WRITER_PID,
                ROTATION_OLD_SIGNATURE,
                ROTATION_OLD_TIMESTAMP,
                ROTATION_SIGNATURE,
                ROTATION_SIGNATURE_TIMESTAMP,
            )
            readyFile(ROTATION_READY_FILE).delete()
        }
    }

    private fun rotateReplyKey(): ReplyRotation {
        val helper = NotificationHelper(context)
        val oldTimestamp = System.currentTimeMillis()
        val oldSignature = helper.generateReplySignature(REPLY_CHAT_ID, oldTimestamp)
        assertTrue(helper.verifyReplySignature(REPLY_CHAT_ID, oldSignature, oldTimestamp))

        val agedTimestamp = System.currentTimeMillis() - REPLY_ROTATION_INTERVAL_MS - 1_000L
        commit(
            context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putLong(REPLY_TIMESTAMP_KEY, agedTimestamp),
            "Could not age the reply-key timestamp",
        )

        val newTimestamp = System.currentTimeMillis()
        val newSignature = helper.generateReplySignature(REPLY_CHAT_ID, newTimestamp)
        assertFalse(helper.verifyReplySignature(REPLY_CHAT_ID, oldSignature, oldTimestamp))
        assertTrue(helper.verifyReplySignature(REPLY_CHAT_ID, newSignature, newTimestamp))
        return ReplyRotation(oldSignature, oldTimestamp, newSignature, newTimestamp)
    }

    private fun resetReplyKey() {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        if (keyStore.containsAlias(REPLY_KEY_ALIAS)) keyStore.deleteEntry(REPLY_KEY_ALIAS)
        commit(
            context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE).edit().clear(),
            "Could not clear reply-key preferences",
        )

        val helper = NotificationHelper(context)
        val timestamp = System.currentTimeMillis()
        val signature = helper.generateReplySignature(REPLY_CHAT_ID, timestamp)
        assertTrue("Fresh reply key is not usable", helper.verifyReplySignature(REPLY_CHAT_ID, signature, timestamp))
        commit(
            context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
                .edit()
                .putLong(REPLY_TIMESTAMP_KEY, timestamp),
            "Could not retain a fresh reply-key timestamp",
        )
    }

    private fun requirePhase(
        expectedSuite: String,
        expectedMode: String,
    ) {
        val arguments = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(
            "Process-death tests require -e $OPT_IN_ARGUMENT=true; " +
                "refusing to mutate production identity or reply-key state without explicit opt-in",
            arguments.getString(OPT_IN_ARGUMENT) == "true",
        )
        val suite = arguments.getString(SUITE_ARGUMENT)
        val mode = arguments.getString(MODE_ARGUMENT)
        Assume.assumeTrue(
            "Expected -e $SUITE_ARGUMENT=$expectedSuite -e $MODE_ARGUMENT=$expectedMode; " +
                "got $SUITE_ARGUMENT=$suite $MODE_ARGUMENT=$mode",
            suite == expectedSuite && mode == expectedMode,
        )
    }

    private fun assertWriterProcessDied(pidKey: String) {
        val writerPid = testPreferences.getLong(pidKey, -1L)
        assertTrue("Writer PID was not recorded", writerPid > 0L)
        assertTrue(
            "Reader must run in a different process from writer $writerPid",
            Process.myPid().toLong() != writerPid,
        )
    }

    private fun awaitHostForceStop(readyFile: File) {
        readyFile.writeText(Process.myPid().toString(), Charsets.UTF_8)
        val deadline = SystemClock.elapsedRealtime() + FORCE_STOP_TIMEOUT_MS
        while (SystemClock.elapsedRealtime() < deadline) {
            Thread.sleep(100L)
        }
        throw AssertionError("Host did not force-stop the writer within ${FORCE_STOP_TIMEOUT_MS} ms")
    }

    private fun readyFile(name: String): File {
        val directory =
            context.getExternalFilesDir(null)
                ?: throw AssertionError("External files directory is unavailable")
        return File(directory, name)
    }

    private fun snapshotStringPreferences(
        preferenceName: String,
        backupKey: String,
    ) {
        val json = JSONObject()
        for ((key, value) in context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE).all) {
            if (value !is String) {
                throw AssertionError("Unsupported preference type for $key: ${value?.let { it::class.java.name }}")
            }
            json.put(key, value)
        }
        commit(testPreferences.edit().putString(backupKey, json.toString()), "Could not back up $preferenceName")
    }

    private fun restoreStringPreferences(
        preferenceName: String,
        backupKey: String,
    ) {
        val encoded = testPreferences.getString(backupKey, null)
            ?: throw AssertionError("Missing preference backup $backupKey")
        val json = JSONObject(encoded)
        val editor = context.getSharedPreferences(preferenceName, Context.MODE_PRIVATE).edit().clear()
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            editor.putString(key, json.getString(key))
        }
        commit(editor, "Could not restore $preferenceName")
    }

    private fun restoreIdentity() {
        restoreStringPreferences(ENCRYPTION_PREFERENCES, IDENTITY_ENCRYPTION_BACKUP)
        restoreStringPreferences(SIGNING_PREFERENCES, IDENTITY_SIGNING_BACKUP)
        val peerPreferences = context.getSharedPreferences(PEER_PREFERENCES, Context.MODE_PRIVATE)
        val peerEditor = peerPreferences.edit()
        if (testPreferences.getBoolean(IDENTITY_PEER_HAD_VALUE, false)) {
            peerEditor.putString(PEER_ID, testPreferences.getString(IDENTITY_PEER_VALUE, null))
        } else {
            peerEditor.remove(PEER_ID)
        }
        commit(peerEditor, "Could not restore the peer-key test entry")
        clearTestKeys(
            IDENTITY_ENCRYPTION_BACKUP,
            IDENTITY_SIGNING_BACKUP,
            IDENTITY_PEER_HAD_VALUE,
            IDENTITY_PEER_VALUE,
            IDENTITY_WRITER_PID,
            IDENTITY_ENCRYPTION_PUBLIC_KEY,
            IDENTITY_SIGNING_PUBLIC_KEY,
            IDENTITY_CIPHERTEXT,
            IDENTITY_SIGNATURE,
        )
        readyFile(IDENTITY_READY_FILE).delete()
    }

    private fun restoreReplySignature() {
        if (!testPreferences.getBoolean(REPLY_TIMESTAMP_BACKUP, false)) {
            throw AssertionError("Missing reply-key test backup")
        }
        val replyPreferences = context.getSharedPreferences(REPLY_PREFERENCES, Context.MODE_PRIVATE)
        if (testPreferences.getBoolean(REPLY_ALIAS_EXISTED, false)) {
            val editor = replyPreferences.edit()
            if (testPreferences.getBoolean(REPLY_HAD_TIMESTAMP, false)) {
                editor.putLong(REPLY_TIMESTAMP_KEY, testPreferences.getLong(REPLY_OLD_TIMESTAMP, 0L))
            } else {
                editor.remove(REPLY_TIMESTAMP_KEY)
            }
            commit(editor, "Could not restore the reply-key timestamp")
        } else {
            // The key may have been created by this test. Keep it and a fresh
            // timestamp; deleting it would violate the non-destructive scope.
            commit(
                replyPreferences.edit().putLong(REPLY_TIMESTAMP_KEY, System.currentTimeMillis()),
                "Could not retain a fresh reply-key timestamp",
            )
        }
        clearTestKeys(
            REPLY_TIMESTAMP_BACKUP,
            REPLY_HAD_TIMESTAMP,
            REPLY_OLD_TIMESTAMP,
            REPLY_ALIAS_EXISTED,
            REPLY_WRITER_PID,
            REPLY_SIGNATURE,
            REPLY_SIGNATURE_TIMESTAMP,
        )
        readyFile(REPLY_READY_FILE).delete()
    }

    private fun clearPreferences(name: String) {
        commit(context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear(), "Could not clear $name")
    }

    private fun clearTestKeys(vararg keys: String) {
        val editor = testPreferences.edit()
        keys.forEach(editor::remove)
        commit(editor, "Could not clear process-death test state")
    }

    private fun requiredString(key: String): String =
        testPreferences.getString(key, null) ?: throw AssertionError("Missing test value $key")

    private fun keyStoreContains(alias: String): Boolean =
        KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }.containsAlias(alias)

    private fun commit(
        editor: SharedPreferences.Editor,
        message: String,
    ) {
        if (!editor.commit()) throw AssertionError(message)
    }

    private data class ReplyRotation(
        val oldSignature: String,
        val oldTimestamp: Long,
        val newSignature: String,
        val newTimestamp: Long,
    )

    private companion object {
        const val TEST_PREFERENCES = "meshify_crypto_process_death_test"
        const val OPT_IN_ARGUMENT = "allow_destructive_identity_tests"
        const val SUITE_ARGUMENT = "suite"
        const val MODE_ARGUMENT = "mode"
        const val SUITE_IDENTITY = "identity"
        const val SUITE_REPLY = "reply"
        const val SUITE_ROTATION = "rotation"
        const val MODE_WRITER = "writer"
        const val MODE_READER = "reader"

        // These names mirror the production storage locations. They are kept
        // literal here because the production constants are module-internal.
        const val ENCRYPTION_PREFERENCES = "device_keyset"
        const val SIGNING_PREFERENCES = "device_signing_keyset"
        const val PEER_PREFERENCES = "meshify_peer_public_keys"
        const val REPLY_PREFERENCES = "notification_helper"
        const val REPLY_TIMESTAMP_KEY = "meshify_key_timestamp"
        const val REPLY_KEY_ALIAS = "meshify_reply_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        const val PEER_ID = "process-death-peer"
        const val REPLY_CHAT_ID = "process-death-reply-peer"
        const val PLAINTEXT = "process-death identity proof"

        const val IDENTITY_ENCRYPTION_BACKUP = "identity_encryption_backup"
        const val IDENTITY_SIGNING_BACKUP = "identity_signing_backup"
        const val IDENTITY_PEER_HAD_VALUE = "identity_peer_had_value"
        const val IDENTITY_PEER_VALUE = "identity_peer_value"
        const val IDENTITY_WRITER_PID = "identity_writer_pid"
        const val IDENTITY_ENCRYPTION_PUBLIC_KEY = "identity_encryption_public_key"
        const val IDENTITY_SIGNING_PUBLIC_KEY = "identity_signing_public_key"
        const val IDENTITY_CIPHERTEXT = "identity_ciphertext"
        const val IDENTITY_SIGNATURE = "identity_signature"
        const val IDENTITY_READY_FILE = "meshify_identity_process_death_ready"

        const val REPLY_TIMESTAMP_BACKUP = "reply_timestamp_backup"
        const val REPLY_HAD_TIMESTAMP = "reply_had_timestamp"
        const val REPLY_OLD_TIMESTAMP = "reply_old_timestamp"
        const val REPLY_ALIAS_EXISTED = "reply_alias_existed"
        const val REPLY_WRITER_PID = "reply_writer_pid"
        const val REPLY_SIGNATURE = "reply_signature"
        const val REPLY_SIGNATURE_TIMESTAMP = "reply_signature_timestamp"
        const val REPLY_READY_FILE = "meshify_reply_process_death_ready"

        const val ROTATION_WRITER_PID = "rotation_writer_pid"
        const val ROTATION_OLD_SIGNATURE = "rotation_old_signature"
        const val ROTATION_OLD_TIMESTAMP = "rotation_old_timestamp"
        const val ROTATION_SIGNATURE = "rotation_signature"
        const val ROTATION_SIGNATURE_TIMESTAMP = "rotation_signature_timestamp"
        const val ROTATION_READY_FILE = "meshify_reply_rotation_process_death_ready"

        const val FORCE_STOP_TIMEOUT_MS = 120_000L
        const val REPLY_ROTATION_INTERVAL_MS = 30L * 24 * 60 * 60 * 1000
    }
}
