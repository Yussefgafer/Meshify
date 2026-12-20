package com.p2p.meshify.di

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore

/**
 * Exercises the production database wiring in [AppModule.provideDatabase].
 *
 * This instrumentation test uses the app's real database name (`meshify.db`),
 * so it wipes the app database, the `meshify_db_security` preferences, and the
 * database passphrase key on the test device before and after the test.
 */
@RunWith(AndroidJUnit4::class)
class EncryptedDatabaseWiringTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanAll()
    }

    @After
    fun tearDown() {
        cleanAll()
    }

    private fun cleanAll() {
        context
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        deleteKeystoreAlias()
        context.deleteDatabase(DATABASE_NAME)
        databaseFile().delete()
        File(databaseFile().path + "-wal").delete()
        File(databaseFile().path + "-shm").delete()
        File(databaseFile().path + "-journal").delete()
    }

    private fun deleteKeystoreAlias() {
        try {
            val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER)
            keyStore.load(null)
            if (keyStore.containsAlias(KEY_ALIAS)) {
                keyStore.deleteEntry(KEY_ALIAS)
            }
        } catch (e: Exception) {
            // Nothing stored yet; a later open that needs the key will surface the real failure.
        }
    }

    private fun databaseFile(): File = context.getDatabasePath(DATABASE_NAME)

    private fun containsBytes(
        haystack: ByteArray,
        needle: ByteArray,
    ): Boolean {
        if (needle.isEmpty() || haystack.size < needle.size) {
            return false
        }
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    continue@outer
                }
            }
            return true
        }
        return false
    }

    @Test
    fun provideDatabase_usesEncryptedStorageAndReopensWithStoredPassphrase() {
        val marker = "APP_WIRING_MARKER_9c4e_secret"
        val chat =
            ChatEntity(
                peerId = "wiring-peer",
                peerName = "Wiring Peer",
                lastMessage = marker,
                lastTimestamp = 123L,
            )
        val message =
            MessageEntity(
                id = "msg-wiring-1",
                chatId = "wiring-peer",
                senderId = "wiring-peer",
                text = marker,
                timestamp = 124L,
                isFromMe = false,
            )

        val db = AppModule.provideDatabase(context)
        try {
            runBlocking {
                db.chatDao().insertChat(chat)
                db.messageDao().insertMessage(message)
            }
        } finally {
            db.close()
        }

        val file = databaseFile()
        assertTrue(file.isFile)
        val fileBytes = file.readBytes()
        assertTrue(fileBytes.size >= SQLITE_HEADER.size)
        assertFalse(
            fileBytes.copyOfRange(0, SQLITE_HEADER.size).contentEquals(SQLITE_HEADER),
        )
        assertFalse(
            containsBytes(fileBytes, marker.toByteArray(StandardCharsets.UTF_8)),
        )
        val prefs =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        assertNotNull(
            prefs.getString(PREF_WRAPPED_PASSPHRASE, null),
        )

        val reopened = AppModule.provideDatabase(context)
        try {
            runBlocking {
                val fetchedChat = reopened.chatDao().getChatById("wiring-peer")
                assertNotNull(fetchedChat)
                assertEquals(chat, fetchedChat)
                val fetchedMessage = reopened.messageDao().getMessageById("msg-wiring-1")
                assertNotNull(fetchedMessage)
                assertEquals(message, fetchedMessage)
            }
        } finally {
            reopened.close()
        }
    }

    private companion object {
        const val DATABASE_NAME = "meshify.db"

        // Mirrors DatabasePassphraseProvider.PREFS_NAME in :core:data, which is
        // internal to that module and not visible from :app tests.
        const val PREFS_NAME = "meshify_db_security"

        // Mirrors DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE in :core:data.
        const val PREF_WRAPPED_PASSPHRASE = "wrapped_passphrase"

        // Mirrors AndroidKeystoreKeyWrapper.KEY_ALIAS in :core:data.
        const val KEY_ALIAS = "meshify_db_passphrase_key"
        const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        val SQLITE_HEADER: ByteArray = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
    }
}
