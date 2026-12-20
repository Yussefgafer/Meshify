package com.p2p.meshify.core.data.local

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class LegacyDatabaseGuardTest {
    private lateinit var context: Context
    private val databaseName = "legacy-test.db"

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        cleanUpFiles()
    }

    @After
    fun tearDown() {
        cleanUpFiles()
    }

    private fun databaseFile(suffix: String = ""): File = File(context.getDatabasePath(databaseName).path + suffix)

    private fun writeFile(
        suffix: String,
        content: ByteArray,
    ): File {
        val file = databaseFile(suffix)
        file.parentFile?.mkdirs()
        file.writeBytes(content)
        return file
    }

    private fun cleanUpFiles() {
        for (suffix in listOf("", "-wal", "-shm", "-journal")) {
            databaseFile(suffix).delete()
        }
        context.deleteDatabase(databaseName)
    }

    @Test
    fun plaintextHeader_isDetected() {
        writeFile("", LegacyDatabaseGuard.SQLITE_HEADER + "rest".toByteArray(StandardCharsets.US_ASCII))

        assertTrue(LegacyDatabaseGuard.isPlaintextDatabaseFile(context, databaseName))
    }

    @Test
    fun nonSqliteHeader_isNotDetected() {
        writeFile("", "NOT SQLITE FORMAT!not-a-database".toByteArray(StandardCharsets.US_ASCII))

        assertFalse(LegacyDatabaseGuard.isPlaintextDatabaseFile(context, databaseName))
    }

    @Test
    fun missingFile_isNotDetected() {
        assertFalse(databaseFile().exists())
        assertFalse(LegacyDatabaseGuard.isPlaintextDatabaseFile(context, databaseName))
    }

    @Test
    fun prepareWithoutStoredPassphrase_removesMainFileAndSidecars() {
        writeFile("", LegacyDatabaseGuard.SQLITE_HEADER + "data".toByteArray(StandardCharsets.US_ASCII))
        writeFile("-wal", "wal".toByteArray(StandardCharsets.US_ASCII))
        writeFile("-shm", "shm".toByteArray(StandardCharsets.US_ASCII))
        writeFile("-journal", "journal".toByteArray(StandardCharsets.US_ASCII))

        LegacyDatabaseGuard.prepareDatabaseFileForEncryption(
            context,
            databaseName,
            hasStoredPassphrase = false,
        )

        assertFalse(databaseFile().exists())
        assertFalse(databaseFile("-wal").exists())
        assertFalse(databaseFile("-shm").exists())
        assertFalse(databaseFile("-journal").exists())
    }

    @Test
    fun prepareWithStoredPassphrase_throwsAndLeavesPlaintextFileUntouched() {
        val content = LegacyDatabaseGuard.SQLITE_HEADER + "keepme".toByteArray(StandardCharsets.US_ASCII)
        writeFile("", content)

        assertThrows(DatabaseEncryptionException::class.java) {
            LegacyDatabaseGuard.prepareDatabaseFileForEncryption(
                context,
                databaseName,
                hasStoredPassphrase = true,
            )
        }

        assertTrue(databaseFile().exists())
        assertArrayEquals(content, databaseFile().readBytes())
    }

    @Test
    fun prepareOnNonPlaintextFile_leavesFileUntouched() {
        val content = "ENCRYPTED-OR-OTHER-CONTENT".toByteArray(StandardCharsets.US_ASCII)
        writeFile("", content)

        LegacyDatabaseGuard.prepareDatabaseFileForEncryption(
            context,
            databaseName,
            hasStoredPassphrase = false,
        )

        assertTrue(databaseFile().exists())
        assertArrayEquals(content, databaseFile().readBytes())
        assertEquals(content.size, databaseFile().length().toInt())
    }

    @Test
    fun unreadableFile_failsClosedAndLeavesFileUntouched() {
        val content = LegacyDatabaseGuard.SQLITE_HEADER + "keepme".toByteArray(StandardCharsets.US_ASCII)
        val file = writeFile("", content)

        try {
            file.setReadable(false, false)
            Assume.assumeFalse("root can read an unreadable file", file.canRead())

            val inspectionError =
                assertThrows(DatabaseEncryptionException::class.java) {
                    LegacyDatabaseGuard.isPlaintextDatabaseFile(context, databaseName)
                }
            assertTrue(inspectionError.cause is IOException)

            assertThrows(DatabaseEncryptionException::class.java) {
                LegacyDatabaseGuard.prepareDatabaseFileForEncryption(
                    context,
                    databaseName,
                    hasStoredPassphrase = false,
                )
            }

            assertTrue(file.exists())
            assertEquals(content.size, file.length().toInt())
        } finally {
            file.setReadable(true, false)
        }

        assertArrayEquals(content, file.readBytes())
    }
}
