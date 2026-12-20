package com.p2p.meshify.core.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.charset.StandardCharsets
import java.security.KeyStore

@RunWith(AndroidJUnit4::class)
class SqlCipherDatabaseInstrumentedTest {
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
            .getSharedPreferences(DatabasePassphraseProvider.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
        deleteKeystoreAlias()
        context.deleteDatabase(TEST_DB_NAME)
        databaseFile().delete()
        File(databaseFile().path + "-wal").delete()
        File(databaseFile().path + "-shm").delete()
        File(databaseFile().path + "-journal").delete()
    }

    private fun deleteKeystoreAlias() {
        try {
            val keyStore = KeyStore.getInstance(AndroidKeystoreKeyWrapper.KEYSTORE_PROVIDER)
            keyStore.load(null)
            if (keyStore.containsAlias(AndroidKeystoreKeyWrapper.KEY_ALIAS)) {
                keyStore.deleteEntry(AndroidKeystoreKeyWrapper.KEY_ALIAS)
            }
        } catch (e: Exception) {
            // Nothing stored yet; a later open that needs the key will surface the real failure.
        }
    }

    private fun databaseFile(): File = context.getDatabasePath(TEST_DB_NAME)

    private fun buildDatabase(): MeshifyDatabase =
        Room
            .databaseBuilder(context, MeshifyDatabase::class.java, TEST_DB_NAME)
            .addMigrations(*MeshifyDatabase.MIGRATIONS)
            .openHelperFactory(SqlCipherOpenHelperFactory(context))
            .allowMainThreadQueries()
            .build()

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

    private fun assertNotPlaintextHeader(file: File) {
        val bytes = file.readBytes()
        assertTrue(bytes.size >= SQLITE_HEADER.size)
        val header = bytes.copyOfRange(0, SQLITE_HEADER.size)
        assertFalse(header.contentEquals(SQLITE_HEADER))
    }

    private fun chainContainsDatabaseEncryptionException(throwable: Throwable?): Boolean {
        var current: Throwable? = throwable
        while (current != null) {
            if (current is DatabaseEncryptionException) {
                return true
            }
            current = current.cause
        }
        return false
    }

    @Test
    fun encryptedDatabase_hidesContentAndReopensWithSamePassphrase() {
        val marker = "SQLCIPHER_MARKER_7f3a9e_secret"
        val chat =
            ChatEntity(
                peerId = "encrypted-peer",
                peerName = "Encrypted Peer",
                lastMessage = marker,
                lastTimestamp = 123L,
            )
        val message =
            MessageEntity(
                id = "msg-encrypted-1",
                chatId = "encrypted-peer",
                senderId = "encrypted-peer",
                text = marker,
                timestamp = 124L,
                isFromMe = false,
            )

        val db = buildDatabase()
        try {
            runBlocking {
                db.chatDao().insertChat(chat)
                db.messageDao().insertMessage(message)
            }
            db.openHelper.readableDatabase
                .query("PRAGMA journal_mode")
                .use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertTrue(
                        "wal".equals(cursor.getString(0), ignoreCase = true),
                    )
                }
            val markerBytes = marker.toByteArray(StandardCharsets.UTF_8)
            val openFiles =
                listOf(
                    databaseFile(),
                    File(databaseFile().path + "-wal"),
                    File(databaseFile().path + "-shm"),
                ).filter { it.isFile }
            for (openFile in openFiles) {
                assertFalse(
                    "Marker must be absent from open database file ${openFile.name}",
                    containsBytes(openFile.readBytes(), markerBytes),
                )
            }
        } finally {
            db.close()
        }

        val file = databaseFile()
        assertTrue(file.isFile)
        assertNotPlaintextHeader(file)
        assertFalse(
            containsBytes(file.readBytes(), marker.toByteArray(StandardCharsets.UTF_8)),
        )

        var raw: SQLiteDatabase? = null
        try {
            raw = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY)
            raw.rawQuery("SELECT count(*) FROM sqlite_master", null).use { cursor ->
                cursor.moveToFirst()
            }
            fail("Framework SQLite must not read the encrypted database file")
        } catch (e: SQLiteException) {
            // Expected: the file is SQLCipher ciphertext, not a plaintext SQLite database.
        } finally {
            raw?.close()
        }

        val reopened = buildDatabase()
        try {
            runBlocking {
                val fetchedChat = reopened.chatDao().getChatById("encrypted-peer")
                assertNotNull(fetchedChat)
                assertEquals(chat, fetchedChat)
                val fetchedMessage = reopened.messageDao().getMessageById("msg-encrypted-1")
                assertNotNull(fetchedMessage)
                assertEquals(message, fetchedMessage)
            }
        } finally {
            reopened.close()
        }
    }

    @Test
    fun corruptedStoredPassphrase_failsClosedAndLeavesFileUnchanged() {
        val chat =
            ChatEntity(
                peerId = "encrypted-peer",
                peerName = "Encrypted Peer",
                lastMessage = "hello",
                lastTimestamp = 123L,
            )
        val db = buildDatabase()
        try {
            runBlocking { db.chatDao().insertChat(chat) }
        } finally {
            db.close()
        }

        val file = databaseFile()
        assertTrue(file.isFile)
        assertNotPlaintextHeader(file)
        val bytesBefore = file.readBytes()

        val committed =
            context
                .getSharedPreferences(DatabasePassphraseProvider.PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(
                    DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE,
                    "not-valid-wrapped-value",
                ).commit()
        assertTrue(committed)

        val reopened = buildDatabase()
        var thrown: Throwable? = null
        try {
            runBlocking { reopened.chatDao().getChatById("encrypted-peer") }
        } catch (e: Throwable) {
            thrown = e
        } finally {
            try {
                reopened.close()
            } catch (e: Exception) {
                // The database never opened; there is nothing to close.
            }
        }

        assertNotNull("Opening with a corrupted stored passphrase must fail", thrown)
        assertTrue(
            "Expected DatabaseEncryptionException in cause chain, got: $thrown",
            chainContainsDatabaseEncryptionException(thrown),
        )
        assertArrayEquals(bytesBefore, file.readBytes())
    }

    @Test
    fun differentValidStoredPassphrase_failsWithoutChangingDatabaseFile() {
        val chat =
            ChatEntity(
                peerId = "encrypted-peer",
                peerName = "Encrypted Peer",
                lastMessage = "secret",
                lastTimestamp = 123L,
            )
        val db = buildDatabase()
        try {
            runBlocking { db.chatDao().insertChat(chat) }
        } finally {
            db.close()
        }

        val file = databaseFile()
        assertTrue(file.isFile)
        assertNotPlaintextHeader(file)
        val bytesBefore = file.readBytes()

        val prefs =
            context.getSharedPreferences(DatabasePassphraseProvider.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.edit().clear().commit())
        val replacementPassphrase = DatabasePassphraseProvider(context).getOrCreatePassphrase()
        assertEquals(DatabasePassphraseProvider.PASSPHRASE_BYTES, replacementPassphrase.size)
        assertNotNull(
            prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null),
        )

        val reopened = buildDatabase()
        var thrown: Throwable? = null
        try {
            runBlocking { reopened.chatDao().getChatById("encrypted-peer") }
        } catch (e: Throwable) {
            thrown = e
        } finally {
            try {
                reopened.close()
            } catch (e: Exception) {
                // A failed open may leave nothing for Room to close.
            }
        }

        assertNotNull("Opening with a different valid passphrase must fail", thrown)
        assertArrayEquals(bytesBefore, file.readBytes())
    }

    @Test
    fun deletedKeystoreAlias_failsClosedAndLeavesFileUnchanged() {
        val marker = "SQLCIPHER_MARKER_7f3a9e_secret"
        val chat =
            ChatEntity(
                peerId = "encrypted-peer",
                peerName = "Encrypted Peer",
                lastMessage = marker,
                lastTimestamp = 123L,
            )
        val message =
            MessageEntity(
                id = "msg-encrypted-1",
                chatId = "encrypted-peer",
                senderId = "encrypted-peer",
                text = marker,
                timestamp = 124L,
                isFromMe = false,
            )
        val db = buildDatabase()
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
        assertNotPlaintextHeader(file)
        val bytesBefore = file.readBytes()

        deleteKeystoreAlias()

        val reopened = buildDatabase()
        var thrown: Throwable? = null
        try {
            runBlocking { reopened.chatDao().getChatById("encrypted-peer") }
        } catch (e: Throwable) {
            thrown = e
        } finally {
            try {
                reopened.close()
            } catch (e: Exception) {
                // The database never opened; there is nothing to close.
            }
        }

        assertNotNull("Opening without the Keystore key must fail", thrown)
        assertTrue(
            "Expected DatabaseEncryptionException in cause chain, got: $thrown",
            chainContainsDatabaseEncryptionException(thrown),
        )
        assertArrayEquals(bytesBefore, file.readBytes())
    }

    @Test
    fun legacyPlaintextDatabase_isReplacedOnFirstEncryptedOpen() {
        val file = databaseFile()
        file.parentFile?.mkdirs()
        context.deleteDatabase(TEST_DB_NAME)

        val raw =
            SQLiteDatabase.openDatabase(
                file.path,
                null,
                SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY,
            )
        try {
            raw.execSQL("CREATE TABLE legacy_marker(x TEXT)")
            raw.execSQL("INSERT INTO legacy_marker VALUES('legacy')")
        } finally {
            raw.close()
        }

        val headerBytes = file.readBytes().copyOfRange(0, SQLITE_HEADER.size)
        assertTrue(headerBytes.contentEquals(SQLITE_HEADER))

        val chat =
            ChatEntity(
                peerId = "encrypted-peer",
                peerName = "Encrypted Peer",
                lastMessage = "fresh",
                lastTimestamp = 456L,
            )
        val db = buildDatabase()
        try {
            runBlocking {
                db.chatDao().insertChat(chat)
                val fetched = db.chatDao().getChatById("encrypted-peer")
                assertNotNull(fetched)
                assertEquals(chat, fetched)
            }
            db.openHelper.readableDatabase
                .query(
                    "SELECT name FROM sqlite_master WHERE name='legacy_marker'",
                ).use { cursor ->
                    assertEquals(0, cursor.count)
                }
        } finally {
            db.close()
        }

        assertTrue(file.isFile)
        assertNotPlaintextHeader(file)
    }

    private companion object {
        const val TEST_DB_NAME = "meshify-encrypted-instrumented-test.db"
        val SQLITE_HEADER: ByteArray = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)
    }
}
