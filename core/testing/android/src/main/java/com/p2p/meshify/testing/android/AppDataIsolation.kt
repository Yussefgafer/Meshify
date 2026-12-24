package com.p2p.meshify.testing.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import org.junit.rules.TestRule
import org.junit.runner.Description
import org.junit.runners.model.Statement
import java.io.File

/**
 * Gives selected databases and preferences a fresh state for each test and restores them afterward.
 * Notification channels are restored as well, while posted notifications are always cancelled.
 *
 * Callers must close every open database connection before [snapshot], [reset], or [restore]:
 * on Linux an unlinked file stays writable through an open handle, so an open connection would
 * keep writing to the deleted inode and bypass isolation.
 */
class AppDataIsolation(
    private val context: Context,
    private val databaseNames: Set<String> = emptySet(),
    private val preferenceNames: Set<String> = emptySet(),
) : TestRule {
    override fun apply(
        base: Statement,
        description: Description,
    ): Statement =
        object : Statement() {
            override fun evaluate() {
                val snapshot = snapshot()
                var testFailure: Throwable? = null
                try {
                    reset()
                    base.evaluate()
                } catch (throwable: Throwable) {
                    testFailure = throwable
                    throw throwable
                } finally {
                    try {
                        snapshot.restore()
                    } catch (throwable: Throwable) {
                        val failure = testFailure
                        if (failure == null) throw throwable else failure.addSuppressed(throwable)
                    }
                }
            }
        }

    /** Captures the current state without changing it. */
    fun snapshot(): AppDataSnapshot {
        val files = databaseNames.flatMap { databaseFiles(it) }.map { file ->
            FileSnapshot(file, if (file.isFile) file.readBytes() else null)
        }
        val preferences = preferenceNames.associateWith { name ->
            context.getSharedPreferences(name, Context.MODE_PRIVATE).all.toMap()
        }
        val channels = notificationManager().notificationChannels.toList()
        return AppDataSnapshot(databaseNames.toSet(), files, preferences, channels)
    }

    /** Deletes the selected databases and clears the selected preferences and notifications. */
    fun reset() {
        databaseNames.forEach { deleteDatabaseFiles(it) }
        preferenceNames.forEach { name ->
            val cleared = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit()
            if (!cleared) throw AssertionError("Could not clear preferences $name")
        }
        clearNotifications()
        clearNotificationChannels()
    }

    fun clearNotifications() {
        notificationManager().cancelAll()
    }

    fun clearNotificationChannels() {
        val manager = notificationManager()
        manager.notificationChannels.forEach { manager.deleteNotificationChannel(it.id) }
    }

    /** Restores complete database files and sidecars, preference values, and notification channels. */
    inner class AppDataSnapshot internal constructor(
        private val databaseNames: Set<String>,
        private val databaseFiles: List<FileSnapshot>,
        private val preferences: Map<String, Map<String, Any?>>,
        private val channels: List<NotificationChannel>,
    ) {
        fun restore() {
            databaseNames.forEach { deleteDatabaseFiles(it) }
            databaseFiles.forEach { snapshot ->
                val contents = snapshot.contents ?: return@forEach
                snapshot.file.parentFile?.mkdirs()
                snapshot.file.writeBytes(contents)
            }
            preferences.forEach { (name, values) -> restorePreferences(name, values) }

            clearNotificationChannels()
            if (channels.isNotEmpty()) {
                notificationManager().createNotificationChannels(channels)
            }
            clearNotifications()
        }
    }

    private fun restorePreferences(
        name: String,
        values: Map<String, Any?>,
    ) {
        val editor = context.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear()
        values.forEach { (key, value) ->
            when (value) {
                is String -> editor.putString(key, value)
                is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toMutableSet())
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                null -> editor.remove(key)
                else -> throw AssertionError("Unsupported preference type for $key: ${value::class.java.name}")
            }
        }
        if (!editor.commit()) throw AssertionError("Could not restore preferences $name")
    }

    private fun deleteDatabaseFiles(name: String) {
        context.deleteDatabase(name)
        databaseFiles(name).forEach { file ->
            if (file.exists() && !file.delete()) {
                throw AssertionError("Could not delete ${file.path}; close open databases first")
            }
        }
        if (context.getDatabasePath(name).exists()) {
            throw AssertionError("Could not delete database $name; close open databases first")
        }
    }

    private fun databaseFiles(name: String): List<File> {
        val database = context.getDatabasePath(name)
        return listOf(
            database,
            File("${database.path}-wal"),
            File("${database.path}-shm"),
            File("${database.path}-journal"),
        )
    }

    private fun notificationManager(): NotificationManager =
        context.getSystemService(NotificationManager::class.java)
            ?: throw AssertionError("NotificationManager is unavailable")
}

internal data class FileSnapshot(
    val file: File,
    val contents: ByteArray?,
)
