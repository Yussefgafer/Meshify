package com.p2p.meshify.core.data.local

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import com.p2p.meshify.core.util.Logger
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.io.IOException
import java.nio.charset.StandardCharsets

class SqlCipherOpenHelperFactory(
    context: Context,
) : SupportSQLiteOpenHelper.Factory {
    private val appContext: Context = context.applicationContext
    private val passphraseProvider = DatabasePassphraseProvider(appContext)

    override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper =
        DeferredSqlCipherOpenHelper(configuration, passphraseProvider)
}

internal object LegacyDatabaseGuard {
    internal val SQLITE_HEADER: ByteArray = "SQLite format 3\u0000".toByteArray(StandardCharsets.US_ASCII)

    fun isPlaintextDatabaseFile(
        context: Context,
        databaseName: String,
    ): Boolean {
        val file = context.getDatabasePath(databaseName)
        if (!file.isFile) {
            return false
        }
        return try {
            file.inputStream().use { input ->
                val header = ByteArray(SQLITE_HEADER.size)
                val read = input.read(header)
                read == SQLITE_HEADER.size && header.contentEquals(SQLITE_HEADER)
            }
        } catch (e: IOException) {
            throw DatabaseEncryptionException("Could not inspect database file", e)
        }
    }

    fun removePlaintextDatabaseFile(
        context: Context,
        databaseName: String,
    ) {
        if (!context.deleteDatabase(databaseName)) {
            throw DatabaseEncryptionException("Legacy plaintext database could not be removed")
        }
        Logger.w(
            "Removed legacy plaintext database before first encrypted open",
            tag = "DatabaseEncryption",
        )
    }

    fun prepareDatabaseFileForEncryption(
        context: Context,
        databaseName: String,
        hasStoredPassphrase: Boolean,
    ) {
        if (!isPlaintextDatabaseFile(context, databaseName)) {
            return
        }
        if (hasStoredPassphrase) {
            throw DatabaseEncryptionException(
                "Plaintext database found while an encrypted database key is already stored",
            )
        }
        removePlaintextDatabaseFile(context, databaseName)
    }
}

private class DeferredSqlCipherOpenHelper(
    private val configuration: SupportSQLiteOpenHelper.Configuration,
    private val passphraseProvider: DatabasePassphraseProvider,
) : SupportSQLiteOpenHelper {
    private val openLock = Any()

    private var delegate: SupportSQLiteOpenHelper? = null

    private var pendingWriteAheadLogging: Boolean? = null

    override val databaseName: String?
        get() = configuration.name

    override fun setWriteAheadLoggingEnabled(enabled: Boolean) {
        synchronized(openLock) {
            pendingWriteAheadLogging = enabled
            delegate?.setWriteAheadLoggingEnabled(enabled)
        }
    }

    override val writableDatabase: SupportSQLiteDatabase
        get() = synchronized(openLock) { openDelegateLocked().writableDatabase }

    override val readableDatabase: SupportSQLiteDatabase
        get() = synchronized(openLock) { openDelegateLocked().readableDatabase }

    override fun close() {
        synchronized(openLock) {
            try {
                delegate?.close()
            } finally {
                delegate = null
            }
        }
    }

    private fun openDelegateLocked(): SupportSQLiteOpenHelper {
        delegate?.let { return it }
        System.loadLibrary("sqlcipher")
        val name = configuration.name
        val created =
            if (name == null) {
                SupportOpenHelperFactory(ByteArray(0)).create(configuration)
            } else {
                val hasStoredPassphrase = passphraseProvider.hasStoredPassphrase()
                LegacyDatabaseGuard.prepareDatabaseFileForEncryption(
                    configuration.context,
                    name,
                    hasStoredPassphrase,
                )
                val passphrase = passphraseProvider.getOrCreatePassphrase()
                SupportOpenHelperFactory(passphrase).create(configuration)
            }
        pendingWriteAheadLogging?.let { created.setWriteAheadLoggingEnabled(it) }
        delegate = created
        return created
    }
}
