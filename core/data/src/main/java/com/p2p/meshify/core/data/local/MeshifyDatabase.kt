package com.p2p.meshify.core.data.local

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.p2p.meshify.core.data.local.dao.*
import com.p2p.meshify.core.data.local.entity.*

/**
 * Main database for Meshify.
 * Stores all chats and messages for offline-first capability.
 *
 * Version History:
 * - v1: Initial schema (chats, messages, attachments, pending)
 * - v2: Added indexes for performance
 * - v3: Added the groupId column + index for grouped message queries
 * - v4: Version bump only — v3 and v4 schemas are IDENTICAL (same identity
 *   hash), so the migration is a deliberate no-op
 * - v5: Added trusted_peers table for TOFU security
 * - v6: Added unreadCount column to chats table for unread badges
 * - v7: Dropped trusted_peers table (TOFU security model removed)
 * - v8: Added encryptedPayload column to pending_messages for encrypted retry
 * - v9: Added failureState column to messages to mark failed-decryption messages
 * - v10: Added lastMessageFailed column to chats to mark a failed-decryption preview
 * - v11: Added fileName/fileSizeBytes to messages and message_attachments,
 *   sortOrder to message_attachments, and album retry metadata to pending_messages
 * - v12: Added expectedAttachmentCount to messages and pending_messages so a
 *   partial album delivery is distinguishable from a complete one
 */
@Database(
    entities = [
        ChatEntity::class,
        MessageEntity::class,
        MessageAttachmentEntity::class,
        PendingMessageEntity::class,
    ],
    version = 12,
    exportSchema = true,
)
abstract class MeshifyDatabase : RoomDatabase() {
    abstract fun chatDao(): ChatDao

    abstract fun messageDao(): MessageDao

    abstract fun pendingMessageDao(): PendingMessageDao

    companion object {
        /**
         * v1 -> v2 "added indexes for performance". The pre-v2 schema was never
         * exported, so create every index the current schema needs that is
         * still missing; IF NOT EXISTS keeps already-present ones untouched.
         */
        val MIGRATION_1_2 =
            object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_chats_lastTimestamp ON chats (lastTimestamp)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_chatId ON messages (chatId)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_chatId_timestamp ON messages (chatId, timestamp)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_senderId ON messages (senderId)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_status ON messages (status)")
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_message_attachments_messageId ON message_attachments (messageId)")
                }
            }

        /**
         * v2 -> v3 adds the groupId column used by grouped (album) messages.
         * The column existence check keeps the migration safe against both
         * plausible v2 shapes (column shipped earlier or with this version).
         */
        val MIGRATION_2_3 =
            object : Migration(2, 3) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    val hasGroupId =
                        db.query("PRAGMA table_info(messages)").use { cursor ->
                            (0 until cursor.count).any { i ->
                                cursor.moveToPosition(i) && cursor.getString(1) == "groupId"
                            }
                        }
                    if (!hasGroupId) {
                        db.execSQL("ALTER TABLE messages ADD COLUMN groupId TEXT")
                    }
                    db.execSQL("CREATE INDEX IF NOT EXISTS index_messages_groupId ON messages (groupId)")
                }
            }

        /** v3 -> v4: identical schemas (verified: same identity hash), no-op. */
        val MIGRATION_3_4 =
            object : Migration(3, 4) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    // Deliberate no-op — v3 and v4 are structurally identical.
                }
            }

        /** v4 -> v5: adds the trusted_peers table. */
        val MIGRATION_4_5 =
            object : Migration(4, 5) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE TABLE IF NOT EXISTS `trusted_peers` " +
                            "(`peerId` TEXT NOT NULL, `displayName` TEXT NOT NULL, `publicKeyHex` TEXT NOT NULL, " +
                            "`firstSeenAt` INTEGER NOT NULL, `lastSeenAt` INTEGER NOT NULL, `trustLevel` TEXT NOT NULL, " +
                            "`oobVerified` INTEGER NOT NULL, PRIMARY KEY(`peerId`))",
                    )
                }
            }

        /** v5 -> v6: adds the unread counter to chats. */
        val MIGRATION_5_6 =
            object : Migration(5, 6) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE chats ADD COLUMN unreadCount INTEGER NOT NULL DEFAULT 0")
                }
            }

        /** v6 -> v7: drops the trusted_peers table (TOFU model removed). */
        val MIGRATION_6_7 =
            object : Migration(6, 7) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("DROP TABLE IF EXISTS trusted_peers")
                }
            }

        /** v7 -> v8: adds encryptedPayload to pending_messages for encrypted retry. */
        val MIGRATION_7_8 =
            object : Migration(7, 8) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN encryptedPayload BLOB DEFAULT NULL")
                }
            }

        /** v8 -> v9: adds failureState to messages to mark failed-decryption messages. */
        val MIGRATION_8_9 =
            object : Migration(8, 9) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE messages ADD COLUMN failureState TEXT DEFAULT NULL")
                }
            }

        /** v9 -> v10: adds lastMessageFailed to chats to mark a failed-decryption preview. */
        val MIGRATION_9_10 =
            object : Migration(9, 10) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE chats ADD COLUMN lastMessageFailed INTEGER NOT NULL DEFAULT 0")
                }
            }

        /** v10 -> v11: original file names, sizes, album order and retry metadata. */
        val MIGRATION_10_11 =
            object : Migration(10, 11) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE messages ADD COLUMN fileName TEXT DEFAULT NULL")
                    db.execSQL("ALTER TABLE messages ADD COLUMN fileSizeBytes INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE message_attachments ADD COLUMN fileName TEXT DEFAULT NULL")
                    db.execSQL("ALTER TABLE message_attachments ADD COLUMN fileSizeBytes INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE message_attachments ADD COLUMN sortOrder INTEGER NOT NULL DEFAULT 0")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN groupId TEXT DEFAULT NULL")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN fileName TEXT DEFAULT NULL")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN caption TEXT DEFAULT NULL")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN attachmentIndex INTEGER DEFAULT NULL")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN mediaPath TEXT DEFAULT NULL")
                }
            }

        /** v11 -> v12: expected album size on parent messages and grouped pending rows. */
        val MIGRATION_11_12 =
            object : Migration(11, 12) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL("ALTER TABLE messages ADD COLUMN expectedAttachmentCount INTEGER DEFAULT NULL")
                    db.execSQL("ALTER TABLE pending_messages ADD COLUMN expectedAttachmentCount INTEGER DEFAULT NULL")
                }
            }


        /**
         * The complete chain, in order. AppModule registers these with Room so
         * every old version upgrades in place instead of crashing.
         */
        val MIGRATIONS: Array<Migration> =
            arrayOf(
                MIGRATION_1_2,
                MIGRATION_2_3,
                MIGRATION_3_4,
                MIGRATION_4_5,
                MIGRATION_5_6,
                MIGRATION_6_7,
                MIGRATION_7_8,
                MIGRATION_8_9,
                MIGRATION_9_10,
                MIGRATION_10_11,
                MIGRATION_11_12,
            )
    }
}
