package com.p2p.meshify.core.crypto

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.ArrayDeque
import java.util.concurrent.Executor

/**
 * Unit tests for the asynchronous writes of [SharedPreferencesPeerKeyPersistence].
 *
 * A manual [Executor] queues the background commits without running them, so
 * the tests can prove that `save`/`remove` return before anything reaches
 * disk (no blocking `commit()` on the caller thread), that queued writes
 * land in call order once drained, and that a failed background commit is
 * logged without throwing into the caller or killing later writes.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SharedPreferencesPeerKeyPersistenceAsyncTest {
    private class ManualExecutor : Executor {
        private val queue = ArrayDeque<Runnable>()

        val pendingCount: Int
            get() = queue.size

        override fun execute(command: Runnable) {
            queue.addLast(command)
        }

        fun drainAll() {
            while (queue.size > 0) {
                queue.removeFirst().run()
            }
        }
    }

    private lateinit var context: Context
    private lateinit var preferences: SharedPreferences

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        preferences =
            context.getSharedPreferences(SharedPreferencesPeerKeyPersistence.PREFS_NAME, Context.MODE_PRIVATE)
        clearPersistedPeerKeys()
    }

    @After
    fun tearDown() {
        clearPersistedPeerKeys()
    }

    private fun clearPersistedPeerKeys() {
        preferences.edit().clear().commit()
    }

    @Test
    fun saveDoesNotCommitOnCallerThread_writesAfterExecutorDrains() {
        val executor = ManualExecutor()
        val persistence = SharedPreferencesPeerKeyPersistence(context, executor)

        persistence.save("peer-a", PersistedPeerKeys("enc-a", "sign-a"))

        assertEquals(1, executor.pendingCount)
        assertNull(preferences.getString("peer-a", null))

        executor.drainAll()

        assertEquals("enc-a\nsign-a", preferences.getString("peer-a", null))
        assertEquals(
            mapOf("peer-a" to PersistedPeerKeys("enc-a", "sign-a")),
            persistence.loadAll(),
        )
    }

    @Test
    fun queuedWritesKeepCallOrderPerPeer_saveSaveRemoveSaveAndRemove() {
        val executor = ManualExecutor()
        val persistence = SharedPreferencesPeerKeyPersistence(context, executor)

        persistence.save("peer-a", PersistedPeerKeys("enc-1", null))
        persistence.save("peer-a", PersistedPeerKeys("enc-2", null))
        persistence.save("peer-b", PersistedPeerKeys("enc-b", null))
        persistence.remove("peer-a")
        persistence.save("peer-a", PersistedPeerKeys("enc-3", "sign-3"))

        assertEquals(5, executor.pendingCount)
        assertNull(preferences.getString("peer-a", null))
        assertNull(preferences.getString("peer-b", null))

        executor.drainAll()

        assertEquals("enc-3\nsign-3", preferences.getString("peer-a", null))
        assertEquals("enc-b\n", preferences.getString("peer-b", null))

        persistence.remove("peer-a")
        assertEquals("enc-3\nsign-3", preferences.getString("peer-a", null))

        executor.drainAll()

        assertNull(preferences.getString("peer-a", null))
        assertEquals("enc-b\n", preferences.getString("peer-b", null))
    }

    @Test
    fun removeFalseAndThrowingCommits_doNotThrowAndLaterWritesStillLand() {
        val falseEditor = mockk<SharedPreferences.Editor>()
        every { falseEditor.remove(any()) } returns falseEditor
        every { falseEditor.commit() } returns false
        val throwingEditor = mockk<SharedPreferences.Editor>()
        every { throwingEditor.remove(any()) } returns throwingEditor
        every { throwingEditor.commit() } throws IllegalStateException("disk unavailable")
        val succeedingEditor = mockk<SharedPreferences.Editor>()
        every { succeedingEditor.putString(any(), any()) } returns succeedingEditor
        every { succeedingEditor.commit() } returns true

        val mockPreferences = mockk<SharedPreferences>()
        every { mockPreferences.edit() } returns falseEditor andThen throwingEditor andThen succeedingEditor

        val applicationContext = mockk<Context>()
        every {
            applicationContext.getSharedPreferences(
                SharedPreferencesPeerKeyPersistence.PREFS_NAME,
                Context.MODE_PRIVATE,
            )
        } returns mockPreferences

        val mockContext = mockk<Context>()
        every { mockContext.applicationContext } returns applicationContext

        val executor = ManualExecutor()
        val persistence = SharedPreferencesPeerKeyPersistence(mockContext, executor)

        persistence.remove("peer-a")
        persistence.remove("peer-b")
        executor.drainAll()
        verify(exactly = 1) { falseEditor.commit() }
        verify(exactly = 1) { throwingEditor.commit() }

        persistence.save("peer-c", PersistedPeerKeys("enc-c", null))
        executor.drainAll()
        verify(exactly = 1) { succeedingEditor.putString("peer-c", "enc-c\n") }
        verify(exactly = 1) { succeedingEditor.commit() }
    }

    @Test
    fun failedBackgroundCommit_doesNotThrowAndLaterWritesStillRun() {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } returns editor
        every { editor.commit() } returns false andThen true

        val mockPreferences = mockk<SharedPreferences>()
        every { mockPreferences.edit() } returns editor

        val applicationContext = mockk<Context>()
        every {
            applicationContext.getSharedPreferences(
                SharedPreferencesPeerKeyPersistence.PREFS_NAME,
                Context.MODE_PRIVATE,
            )
        } returns mockPreferences

        val mockContext = mockk<Context>()
        every { mockContext.applicationContext } returns applicationContext

        val executor = ManualExecutor()
        val persistence = SharedPreferencesPeerKeyPersistence(mockContext, executor)

        persistence.save("peer-a", PersistedPeerKeys("enc-a", null))
        verify(exactly = 0) { editor.commit() }

        // The failed commit is handled inside the background task: draining
        // must not throw back into this caller.
        executor.drainAll()
        verify(exactly = 1) { editor.commit() }

        persistence.save("peer-a", PersistedPeerKeys("enc-b", null))
        executor.drainAll()
        verify(exactly = 2) { editor.commit() }
        verify(exactly = 0) { editor.apply() }
    }
}
