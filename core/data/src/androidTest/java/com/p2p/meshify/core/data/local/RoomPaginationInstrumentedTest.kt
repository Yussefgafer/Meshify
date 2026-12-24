package com.p2p.meshify.core.data.local

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.local.entity.MessageEntity
import com.p2p.meshify.core.util.Logger
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Measures pagination and list-load latency against a large dataset (10k
 * messages) on device disk. Timings are logged, not asserted against tight
 * thresholds: the goal is to record real numbers for capacity planning, not
 * to gate on a specific millisecond budget.
 *
 * The paged walk follows the chat UI path: the first page comes from
 * [MessageDao.observeLatestMessages] (the Flow the list observes) and each
 * older page from [MessageDao.getMessagesBefore], walked strictly backwards
 * from the oldest timestamp of the previous page. Starting from the newest
 * page avoids missing the newest message that a strict
 * `timestamp < :beforeTimestamp` walk from a finite value would skip. The
 * merged ids must cover every message exactly once in newest-first order.
 */
@RunWith(AndroidJUnit4::class)
class RoomPaginationInstrumentedTest {
    private lateinit var context: Context
    private lateinit var db: MeshifyDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        Logger.init(context as Application)
        cleanAll()
        db =
            Room
                .databaseBuilder(context, MeshifyDatabase::class.java, TEST_DB_NAME)
                .addMigrations(*MeshifyDatabase.MIGRATIONS)
                .allowMainThreadQueries()
                .build()
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
        cleanAll()
    }

    private fun cleanAll() {
        context.deleteDatabase(TEST_DB_NAME)
        val file = context.getDatabasePath(TEST_DB_NAME)
        file.delete()
        File(file.path + "-wal").delete()
        File(file.path + "-shm").delete()
        File(file.path + "-journal").delete()
    }

    @Test
    fun paginationWithTenThousandMessagesRecordsTimings() {
        val messageCount = 10_000
        val chatId = "pagination-peer"

        runBlocking {
            db.chatDao().insertChat(
                ChatEntity(
                    peerId = chatId,
                    peerName = "Pagination Peer",
                    lastMessage = "last",
                    lastTimestamp = messageCount.toLong(),
                ),
            )
            val messages =
                (1..messageCount).map { i ->
                    MessageEntity(
                        id = "page-msg-$i",
                        chatId = chatId,
                        senderId = if (i % 2 == 0) chatId else "me",
                        text = "message number $i",
                        timestamp = i.toLong(),
                        isFromMe = i % 2 != 0,
                    )
                }
            // Insert in chunks to keep individual transactions bounded.
            messages.chunked(500).forEach { chunk ->
                db.messageDao().insertMessages(chunk)
            }
        }

        val pageSize = 50

        // Warm-up: first query pays schema/cache costs.
        runBlocking {
            db.messageDao().observeLatestMessages(chatId, pageSize).first()
        }

        val mergedIds = mutableListOf<String>()
        val pageTimings = mutableListOf<Long>()
        var beforeTimestamp: Long? = null
        var page = 0
        val maxPages = messageCount / pageSize + 1
        while (page < maxPages) {
            val start = System.nanoTime()
            val result =
                runBlocking {
                    if (beforeTimestamp == null) {
                        db.messageDao().observeLatestMessages(chatId, pageSize).first()
                    } else {
                        db.messageDao().getMessagesBefore(chatId, beforeTimestamp, pageSize)
                    }
                }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            if (result.isEmpty()) break
            pageTimings.add(elapsedMs)
            result.forEach { mergedIds.add(it.id) }
            beforeTimestamp = result.last().timestamp
            Logger.i(
                "PaginationTest -> page=$page returned=${result.size} elapsed=${elapsedMs}ms",
                tag = "PaginationTest",
            )
            page++
        }

        // The walk must cover every message exactly once in newest-first order,
        // with no duplicates and no boundary loss at the strict `<` comparison.
        assertEquals(messageCount, mergedIds.size)
        assertEquals(messageCount, mergedIds.toSet().size)
        assertEquals((messageCount downTo 1).map { "page-msg-$it" }, mergedIds)

        // Measure a full-list load (all messages for the chat) as a baseline.
        val fullLoadStart = System.nanoTime()
        val allMessages =
            runBlocking {
                db.messageDao().getMessagesByChatId(chatId)
            }
        val fullLoadMs = (System.nanoTime() - fullLoadStart) / 1_000_000
        Logger.i(
            "PaginationTest -> full load returned=${allMessages.size} elapsed=${fullLoadMs}ms",
            tag = "PaginationTest",
        )
        assertEquals(messageCount, allMessages.size)

        val avgPageMs = pageTimings.average()
        val maxPageMs = pageTimings.maxOrNull() ?: 0L
        Logger.i(
            "PaginationTest -> SUMMARY pages=${pageTimings.size} avg=${"%.1f".format(avgPageMs)}ms " +
                "max=${maxPageMs}ms fullLoad=${fullLoadMs}ms total=$messageCount",
            tag = "PaginationTest",
        )
    }

    private companion object {
        const val TEST_DB_NAME = "meshify-pagination-instrumented-test.db"
    }
}
