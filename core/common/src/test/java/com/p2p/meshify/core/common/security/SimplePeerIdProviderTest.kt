package com.p2p.meshify.core.common.security

import android.content.Context
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/**
 * Unit tests for [SimplePeerIdProvider].
 *
 * Verifies the persistent-identity contract under Robolectric (the project
 * compiles test bytecode to class-file v65 via jvmToolchain(21), which
 * Robolectric 4.16.1 instruments fine):
 * - `getPeerId()` is stable across repeated calls (same instance + across
 *   instances sharing the same application `SharedPreferences`).
 * - the id is generated once and persisted across restarts.
 * - `resetPeerId()` clears the stored id so the next `getPeerId()` regenerates
 *   a different one.
 * - new ids and resets are written with a synchronous `commit()`, never the
 *   async `apply()`, so the identity cannot change across process death.
 */
@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class SimplePeerIdProviderTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @Test
    fun `getPeerId is stable across repeated calls on the same instance`() {
        val provider = SimplePeerIdProvider(context)
        val first = provider.getPeerId()
        val second = provider.getPeerId()
        assertEquals(first, second)
    }

    @Test
    fun `peer id is persisted across provider instances sharing context`() {
        val id1 = SimplePeerIdProvider(context).getPeerId()
        // A fresh provider reading the same SharedPreferences must return the
        // already-persisted id (simulates an app restart).
        val id2 = SimplePeerIdProvider(context).getPeerId()
        assertEquals(id1, id2)
    }

    @Test
    fun `peer id has uuid shape`() {
        val id = SimplePeerIdProvider(context).getPeerId()
        assertEquals(36, id.length)
        assertTrue("expected UUID shape, got: $id", id.count { it == '-' } == 4)
        // Parsing must not throw for a valid UUID string.
        assertEquals(id, UUID.fromString(id).toString())
    }

    @Test
    fun `resetPeerId regenerates a different id on next call`() {
        val provider = SimplePeerIdProvider(context)
        val original = provider.getPeerId()

        provider.resetPeerId()
        val regenerated = provider.getPeerId()

        assertNotEquals(original, regenerated)
        assertTrue("regenerated id must still be a UUID", regenerated.count { it == '-' } == 4)
    }

    @Test
    fun `getPeerId for a new id commits synchronously instead of applying`() {
        val (provider, editor) = providerWithMockEditor()

        provider.getPeerId()

        verify(exactly = 1) { editor.commit() }
        verify(exactly = 0) { editor.apply() }
    }

    @Test
    fun `resetPeerId commits synchronously instead of applying`() {
        val (provider, editor) = providerWithMockEditor()

        provider.resetPeerId()

        verify(exactly = 1) { editor.commit() }
        verify(exactly = 0) { editor.apply() }
    }

    @Test
    fun `getPeerId still returns the generated id when commit fails`() {
        val (provider, editor) = providerWithMockEditor(commitResult = false)

        val id = provider.getPeerId()

        verify(exactly = 1) { editor.commit() }
        assertEquals(36, id.length)
        assertTrue("expected UUID shape, got: $id", id.count { it == '-' } == 4)
    }

    @Test
    fun `resetPeerId does not throw when commit fails`() {
        val (provider, editor) = providerWithMockEditor(commitResult = false)

        provider.resetPeerId()

        verify(exactly = 1) { editor.commit() }
    }

    private fun providerWithMockEditor(commitResult: Boolean = true): Pair<SimplePeerIdProvider, SharedPreferences.Editor> {
        val editor = mockk<SharedPreferences.Editor>()
        every { editor.putString(any(), any()) } returns editor
        every { editor.remove(any()) } returns editor
        every { editor.commit() } returns commitResult

        val preferences = mockk<SharedPreferences>()
        every { preferences.edit() } returns editor
        every { preferences.getString(any(), any()) } answers { null }

        val mockContext = mockk<Context>()
        every { mockContext.getSharedPreferences(any(), any()) } returns preferences

        return SimplePeerIdProvider(mockContext) to editor
    }

    @Test
    fun `resetPeerId then persistence keeps the new id stable`() {
        val provider = SimplePeerIdProvider(context)
        provider.resetPeerId()
        val newId = provider.getPeerId()

        // A separate instance must observe the newly persisted id.
        assertEquals(newId, SimplePeerIdProvider(context).getPeerId())
    }
}
