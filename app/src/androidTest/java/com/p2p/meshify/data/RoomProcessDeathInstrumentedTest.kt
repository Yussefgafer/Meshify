package com.p2p.meshify.data

import android.content.Context
import android.content.SharedPreferences
import android.os.Process
import android.os.SystemClock
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.preferencesDataStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.p2p.meshify.core.data.local.MeshifyDatabase
import com.p2p.meshify.core.data.local.SqlCipherOpenHelperFactory
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageAttachmentEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.data.local.entity.MessageStatus
import com.p2p.meshify.core.data.local.entity.PendingMessageEntity
import com.p2p.meshify.core.data.repository.SettingsRepository
import com.p2p.meshify.domain.model.MessageType
import com.p2p.meshify.domain.repository.ThemeMode
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

private const val TEST_SETTINGS_DATASTORE_NAME = "room_process_death_test_settings"

private val Context.testSettingsDataStore by preferencesDataStore(name = TEST_SETTINGS_DATASTORE_NAME)

/**
 * Host-driven Room process-death checks. A writer commits rows to an isolated
 * SQLCipher-encrypted test database and a test DataStore settings file, records
 * its PID, and remains alive until the host force-stops the app; a reader then
 * runs in a fresh process and verifies that every row and setting survived.
 *
 * The test database uses the production [SqlCipherOpenHelperFactory], so the
 * encrypted open path and the Keystore-wrapped passphrase are exercised on both
 * sides of the kill. It uses an isolated database name and never touches the
 * production `meshify.db`. The passphrase provider reuses (or creates) the
 * production `meshify_db_security` passphrase entry; this test never deletes it
 * or the Keystore alias, so no production security state is removed.
 *
 * Settings are written and read through the production [SettingsRepository]
 * backed by an isolated test DataStore, matching the production
 * `preferencesDataStore("settings")` storage mechanism without touching
 * production settings.
 *
 * All phases require the instrumentation arguments
 * {@code allow_destructive_room_tests=true}, {@code suite}, and {@code mode}.
 * Without the opt-in, every test is skipped via [Assume]. A suite or mode
 * mismatch after opt-in throws [AssertionError] instead of skipping, so a
 * mis-driven host phase cannot pass silently.
 *
 * Recovery: the reader phase deletes the test database files, clears the test
 * DataStore, and clears the test preferences in a {@code finally} block. If the
 * host driver is interrupted between writer and reader, rerun the reader phase
 * for the same suite to clean up. The host driver
 * {@code scripts/run-room-process-death.sh} enforces the writer-PID-gone
 * assertion, always runs the reader, and removes the test-only files.
 *
 * Known production gap (reported separately, NOT tested here as consistent): a
 * kill strictly during {@code sendPayload} leaves the message row in SENDING
 * with no pending-queue row, and no startup sweep recovers it because retry
 * rides pending rows only. The {@code pending_queue} suite instead covers the
 * production-reachable state where a failed TEXT send leaves a FAILED message
 * plus a matching QUEUED pending row carrying the encrypted payload.
 */
@RunWith(AndroidJUnit4::class)
class RoomProcessDeathInstrumentedTest {
    private lateinit var context: Context
    private lateinit var testPreferences: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        testPreferences = context.getSharedPreferences(TEST_PREFERENCES, Context.MODE_PRIVATE)
    }

    @Test
    fun persistenceWriter() {
        requirePhase(SUITE_PERSISTENCE, MODE_WRITER)
        writePersistenceState()
    }

    @Test
    fun persistenceReader() {
        requirePhase(SUITE_PERSISTENCE, MODE_READER)
        readPersistenceState()
    }

    @Test
    fun pendingQueueWriter() {
        requirePhase(SUITE_PENDING_QUEUE, MODE_WRITER)
        writePendingQueueState()
    }

    @Test
    fun pendingQueueReader() {
        requirePhase(SUITE_PENDING_QUEUE, MODE_READER)
        readPendingQueueState()
    }

    private fun openDatabase(): MeshifyDatabase =
        Room
            .databaseBuilder(context, MeshifyDatabase::class.java, TEST_DB_NAME)
            .addMigrations(*MeshifyDatabase.MIGRATIONS)
            .openHelperFactory(SqlCipherOpenHelperFactory(context))
            .allowMainThreadQueries()
            .build()

    private fun settingsRepository(): SettingsRepository =
        SettingsRepository(context, context.testSettingsDataStore)

    private fun writePersistenceState() {
        cleanTestState()
        val db = openDatabase()
        runBlocking {
            db.chatDao().insertChat(
                ChatEntity(
                    peerId = PERSISTENCE_PEER_ID,
                    peerName = "Process Death Peer",
                    lastMessage = "persisted last message",
                    lastTimestamp = 1000L,
                    unreadCount = 3,
                ),
            )
            db.messageDao().insertMessage(
                MessageEntity(
                    id = PERSISTENCE_MESSAGE_ID,
                    chatId = PERSISTENCE_PEER_ID,
                    senderId = PERSISTENCE_PEER_ID,
                    text = "persisted message text",
                    timestamp = 1001L,
                    isFromMe = false,
                    status = MessageStatus.DELIVERED,
                ),
            )
            db.messageDao().insertMessageAttachment(
                MessageAttachmentEntity(
                    id = PERSISTENCE_ATTACHMENT_ID,
                    type = MessageType.IMAGE,
                    messageId = PERSISTENCE_MESSAGE_ID,
                    filePath = "/data/test/persisted_image.jpg",
                    fileName = "persisted_image.jpg",
                    fileSizeBytes = 4096L,
                    sortOrder = 0,
                ),
            )
            db.pendingMessageDao().insert(
                PendingMessageEntity(
                    id = PERSISTENCE_PENDING_ID,
                    recipientId = PERSISTENCE_PEER_ID,
                    recipientName = "Process Death Peer",
                    content = "persisted pending content",
                    status = MessageStatus.QUEUED,
                ),
            )
        }
        // Write settings through the production repository backed by the test
        // DataStore, then read back so a swallowed DataStore write fails in the
        // writer instead of passing silently.
        val settings = settingsRepository()
        runBlocking {
            settings.updateDisplayName(PERSISTENCE_DISPLAY_NAME)
            settings.setThemeMode(ThemeMode.DARK)
            assertEquals(PERSISTENCE_DISPLAY_NAME, settings.displayName.first())
            assertEquals(ThemeMode.DARK, settings.themeMode.first())
        }
        // Leave the database open; the process will be force-stopped.
        commit(
            testPreferences.edit().putLong(PERSISTENCE_WRITER_PID, Process.myPid().toLong()),
            "Could not commit persistence writer state",
        )
        awaitHostForceStop(readyFile(PERSISTENCE_READY_FILE))
    }

    private fun readPersistenceState() {
        val db = openDatabase()
        try {
            assertWriterProcessDied(PERSISTENCE_WRITER_PID)
            runBlocking {
                val chat = db.chatDao().getChatById(PERSISTENCE_PEER_ID)
                assertNotNull("Chat row must survive process kill", chat)
                assertEquals("Process Death Peer", chat!!.peerName)
                assertEquals(3, chat.unreadCount)

                val message = db.messageDao().getMessageById(PERSISTENCE_MESSAGE_ID)
                assertNotNull("Message row must survive process kill", message)
                assertEquals("persisted message text", message!!.text)
                assertEquals(MessageStatus.DELIVERED, message.status)

                val attachments = db.messageDao().getAttachmentsForMessage(PERSISTENCE_MESSAGE_ID)
                assertEquals(1, attachments.size)
                assertEquals("persisted_image.jpg", attachments[0].fileName)
                assertEquals(4096L, attachments[0].fileSizeBytes)

                val pending = db.pendingMessageDao().getById(PERSISTENCE_PENDING_ID)
                assertNotNull("Pending row must survive process kill", pending)
                assertEquals(MessageStatus.QUEUED, pending!!.status)

                // Settings must survive through the production repository and
                // the test DataStore; a relaunch failure of the DataStore file
                // fails here instead of passing silently.
                val settings = settingsRepository()
                assertEquals(PERSISTENCE_DISPLAY_NAME, settings.displayName.first())
                assertEquals(ThemeMode.DARK, settings.themeMode.first())
            }
        } finally {
            db.close()
            cleanTestState()
            clearTestKeys(PERSISTENCE_WRITER_PID)
            readyFile(PERSISTENCE_READY_FILE).delete()
        }
    }

    private fun writePendingQueueState() {
        cleanTestState()
        val db = openDatabase()
        runBlocking {
            // Exact production-reachable state after a failed TEXT send
            // (ChatRepositoryImpl sendTextPayload "All transports failed"
            // path): the message row is FAILED and a matching pending row
            // carries the encrypted payload, ready for retry. A kill strictly
            // during sendPayload (SENDING with no pending row and no startup
            // sweep) is a separate production gap and is not simulated here.
            db.chatDao().insertChat(
                ChatEntity(
                    peerId = PENDING_QUEUE_PEER_ID,
                    peerName = "Pending Queue Peer",
                    lastMessage = "pending queue last",
                    lastTimestamp = 2000L,
                ),
            )
            db.messageDao().insertMessage(
                MessageEntity(
                    id = PENDING_QUEUE_MESSAGE_ID,
                    chatId = PENDING_QUEUE_PEER_ID,
                    senderId = "me",
                    text = PENDING_QUEUE_TEXT,
                    timestamp = 2001L,
                    isFromMe = true,
                    status = MessageStatus.FAILED,
                ),
            )
            db.pendingMessageDao().insert(
                PendingMessageEntity(
                    id = PENDING_QUEUE_MESSAGE_ID,
                    recipientId = PENDING_QUEUE_PEER_ID,
                    recipientName = "Pending Queue Peer",
                    content = PENDING_QUEUE_TEXT,
                    type = MessageType.TEXT,
                    status = MessageStatus.QUEUED,
                    encryptedPayload = PENDING_QUEUE_ENCRYPTED_PAYLOAD,
                ),
            )
        }
        commit(
            testPreferences.edit().putLong(PENDING_QUEUE_WRITER_PID, Process.myPid().toLong()),
            "Could not commit pending-queue writer state",
        )
        awaitHostForceStop(readyFile(PENDING_QUEUE_READY_FILE))
    }

    private fun readPendingQueueState() {
        val db = openDatabase()
        try {
            assertWriterProcessDied(PENDING_QUEUE_WRITER_PID)
            runBlocking {
                val message = db.messageDao().getMessageById(PENDING_QUEUE_MESSAGE_ID)
                assertNotNull("Failed message row must survive process kill", message)
                assertEquals(MessageStatus.FAILED, message!!.status)
                assertEquals(PENDING_QUEUE_TEXT, message.text)

                val pending = db.pendingMessageDao().getById(PENDING_QUEUE_MESSAGE_ID)
                assertNotNull("Pending queue entry must survive process kill", pending)
                assertEquals(MessageStatus.QUEUED, pending!!.status)
                assertEquals(PENDING_QUEUE_PEER_ID, pending.recipientId)
                assertEquals(PENDING_QUEUE_TEXT, pending.content)
                assertEquals(MessageType.TEXT, pending.type)
                assertArrayEquals(
                    "Encrypted payload must survive byte-for-byte so the retry sends the same ciphertext",
                    PENDING_QUEUE_ENCRYPTED_PAYLOAD,
                    pending.encryptedPayload,
                )

                // The pending row must remain deliverable: every field the
                // retry path needs is present after the fresh-process relaunch.
                assertTrue(
                    "Pending row must carry a non-empty encrypted payload",
                    pending.encryptedPayload != null && pending.encryptedPayload!!.isNotEmpty(),
                )
                assertEquals(1, db.messageDao().getMessagesByChatId(PENDING_QUEUE_PEER_ID).size)
                assertEquals(1, db.pendingMessageDao().getByRecipient(PENDING_QUEUE_PEER_ID).size)
            }
        } finally {
            db.close()
            cleanTestState()
            clearTestKeys(PENDING_QUEUE_WRITER_PID)
            readyFile(PENDING_QUEUE_READY_FILE).delete()
        }
    }

    private fun requirePhase(
        expectedSuite: String,
        expectedMode: String,
    ) {
        val arguments = InstrumentationRegistry.getArguments()
        Assume.assumeTrue(
            "Process-death tests require -e $OPT_IN_ARGUMENT=true; " +
                "refusing to force-stop the app without explicit opt-in",
            arguments.getString(OPT_IN_ARGUMENT) == "true",
        )
        val suite = arguments.getString(SUITE_ARGUMENT)
        val mode = arguments.getString(MODE_ARGUMENT)
        if (suite != expectedSuite || mode != expectedMode) {
            throw AssertionError(
                "Expected -e $SUITE_ARGUMENT=$expectedSuite -e $MODE_ARGUMENT=$expectedMode; " +
                    "got $SUITE_ARGUMENT=$suite $MODE_ARGUMENT=$mode",
            )
        }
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

    private fun cleanTestState() {
        context.deleteDatabase(TEST_DB_NAME)
        val file = context.getDatabasePath(TEST_DB_NAME)
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
        File(file.path + "-journal").delete()
        // Clear the test DataStore contents through its API; the host driver
        // removes the file itself as a backstop. Never touch the production
        // `meshify_db_security` preferences or the Keystore passphrase alias.
        runBlocking {
            try {
                context.testSettingsDataStore.edit { it.clear() }
            } catch (e: Exception) {
                // The test DataStore file does not exist yet; nothing to clear.
            }
        }
        testPreferences.edit().clear().commit()
    }

    private fun clearTestKeys(vararg keys: String) {
        val editor = testPreferences.edit()
        keys.forEach(editor::remove)
        commit(editor, "Could not clear process-death test state")
    }

    private fun commit(
        editor: SharedPreferences.Editor,
        message: String,
    ) {
        if (!editor.commit()) throw AssertionError(message)
    }

    private companion object {
        const val TEST_PREFERENCES = "meshify_room_process_death_test"
        const val TEST_DB_NAME = "meshify-room-process-death-test.db"
        const val OPT_IN_ARGUMENT = "allow_destructive_room_tests"
        const val SUITE_ARGUMENT = "suite"
        const val MODE_ARGUMENT = "mode"
        const val SUITE_PERSISTENCE = "persistence"
        const val SUITE_PENDING_QUEUE = "pending_queue"
        const val MODE_WRITER = "writer"
        const val MODE_READER = "reader"

        const val PERSISTENCE_PEER_ID = "process-death-persist-peer"
        const val PERSISTENCE_MESSAGE_ID = "process-death-persist-msg"
        const val PERSISTENCE_ATTACHMENT_ID = "process-death-persist-att"
        const val PERSISTENCE_PENDING_ID = "process-death-persist-pending"
        const val PERSISTENCE_WRITER_PID = "persistence_writer_pid"
        const val PERSISTENCE_DISPLAY_NAME = "Room Death Test User"
        const val PERSISTENCE_READY_FILE = "meshify_room_persistence_process_death_ready"

        const val PENDING_QUEUE_PEER_ID = "process-death-pending-queue-peer"
        const val PENDING_QUEUE_MESSAGE_ID = "process-death-pending-queue-msg"
        const val PENDING_QUEUE_WRITER_PID = "pending_queue_writer_pid"
        const val PENDING_QUEUE_READY_FILE = "meshify_room_pending_queue_process_death_ready"
        const val PENDING_QUEUE_TEXT = "pending queue message text"
        val PENDING_QUEUE_ENCRYPTED_PAYLOAD: ByteArray =
            byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x00)

        const val FORCE_STOP_TIMEOUT_MS = 120_000L
    }
}
