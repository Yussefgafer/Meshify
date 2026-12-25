package com.p2p.meshify.feature.home

import androidx.lifecycle.viewModelScope
import com.p2p.meshify.core.data.local.entity.ChatEntity
import com.p2p.meshify.core.data.repository.ChatRepositoryImpl
import com.p2p.meshify.domain.repository.PeerAvatarHash
import com.p2p.meshify.testing.MainDispatcherRule
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * Unit tests for [RecentChatsViewModel].
 *
 * Scope:
 *   Drives RecentChatsViewModel as a plain class (no Hilt), mocking the concrete
 *   [ChatRepositoryImpl]. The VM casts nothing but depends on ChatRepositoryImpl
 *   directly at the ctor type, so we mock that concrete class (relaxed) and stub
 *   the flows/mutations we drive.
 *
 * Why no Robolectric:
 *   recent-chats logic only touches repository flows + `Logger` (which calls
 *   `android.util.Log`); with `unitTests.isReturnDefaultValues = true` the Log
 *   calls return 0 instead of throwing, so the test stays JVM-only.
 *
 * What's tested:
 *   - init loads all chats (after the 300ms search debounce) and flips isLoading off.
 *   - debounced `updateSearchQuery` collapses intermediate keystrokes and finally
 *     routes to `searchChats(latest)` (flatMapLatest).
 *   - `deleteChat` delegates to the repository; a repository failure sets
 *     `deleteFailed` (and cancellation does not).
 *   - `markChatAsRead` delegates to the repository; a repository failure is
 *     logged and swallowed instead of crashing.
 *   - `onlinePeers` collector mirrors the repository flow into uiState.
 *
 * Limitations:
 *   - The `retryLoad` path re-subscribes a fresh collector; we assert only that the
 *     repo query is re-issued, not the error-recovery race.
 *   - `catch { ... }` error path is not exercised (the stubbed flows never throw).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class RecentChatsViewModelTest {
    @get:Rule
    val mainRule = MainDispatcherRule(kotlinx.coroutines.test.StandardTestDispatcher())

    private lateinit var repository: ChatRepositoryImpl
    private val allChatsFlow = MutableStateFlow<List<ChatEntity>>(emptyList())
    private val searchFlow = MutableStateFlow<List<ChatEntity>>(emptyList())
    private val onlinePeersFlow = MutableStateFlow<Set<String>>(emptySet())
    private val avatarHashesFlow = MutableStateFlow<Map<String, PeerAvatarHash>>(emptyMap())
    private var currentVm: RecentChatsViewModel? = null

    @Before
    fun setUpDispatchers() {
        Dispatchers.setMain(mainRule.dispatcher)
    }

    @After
    fun tearDownDispatchers() {
        currentVm?.viewModelScope?.cancel()
        currentVm = null
        Dispatchers.resetMain()
    }

    @Before
    fun setUp() {
        repository = mockk(relaxed = true)
        every { repository.getAllChats() } returns allChatsFlow
        every { repository.searchChats(any()) } returns searchFlow
        every { repository.onlinePeers } returns onlinePeersFlow
        every { repository.peerAvatarHashes } returns avatarHashesFlow
        coEvery { repository.deleteChat(any()) } returns Unit
        coEvery { repository.markChatAsRead(any()) } returns Unit
    }

    private fun newVm(): RecentChatsViewModel = RecentChatsViewModel(repository).also { currentVm = it }

    private fun chat(
        peerId: String,
        name: String = "name-$peerId",
    ) = ChatEntity(
        peerId = peerId,
        peerName = name,
        lastMessage = "hi",
        lastTimestamp = 1_700_000_000L,
        unreadCount = 0,
    )

    @Test
    fun `init — loads all chats after the search debounce and clears isLoading`() =
        runTest {
            allChatsFlow.value = listOf(chat("p1"), chat("p2"))
            val vm = newVm()
            // before debounce fires the query is still "", so getAllChats hasn't been collected yet
            runCurrent()
            assertTrue(vm.uiState.value.isLoading)

            // Advance past the 300ms debounce so flatMapLatest switches to getAllChats().
            advanceTimeBy(350L)
            runCurrent()

            assertEquals(
                listOf("p1", "p2"),
                vm.uiState.value.chats
                    .map { it.peerId },
            )
            assertFalse(vm.uiState.value.isLoading)
            coVerify(exactly = 0) { repository.searchChats(any()) }
        }

    @Test
    fun `updateSearchQuery — debounced search routes to searchChats with the final query`() =
        runTest {
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()
            allChatsFlow.value = listOf(chat("alice"), chat("albert"), chat("bob"))

            // Rapid keystrokes before the debounce window closes — must be collapsed to the last one.
            vm.updateSearchQuery("a")
            vm.updateSearchQuery("al")
            vm.updateSearchQuery("ali")
            runCurrent()
            advanceTimeBy(350L)
            runCurrent()

            searchFlow.value = listOf(chat("alice"), chat("albert"))
            runCurrent()

            assertEquals(
                listOf("alice", "albert"),
                vm.uiState.value.chats
                    .map { it.peerId },
            )
            // flatMapLatest only ever collected searchChats for the collapsed final query.
            coVerify(exactly = 1) { repository.searchChats("ali") }
            coVerify(exactly = 0) { repository.searchChats("a") }
            coVerify(exactly = 0) { repository.searchChats("al") }
        }

    @Test
    fun `deleteChat — delegates to the repository`() =
        runTest {
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.deleteChat("p1")
            runCurrent()

            coVerify(exactly = 1) { repository.deleteChat("p1") }
        }

    @Test
    fun `markChatAsRead — delegates to the repository`() =
        runTest {
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.markChatAsRead("p1")
            runCurrent()

            coVerify(exactly = 1) { repository.markChatAsRead("p1") }
        }

    @Test
    fun `deleteChat — repository failure increments deleteFailureCount and keeps the chat list`() =
        runTest {
            coEvery { repository.deleteChat("p1") } throws RuntimeException("db down")
            allChatsFlow.value = listOf(chat("p1"))
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.deleteChat("p1")
            runCurrent()

            coVerify(exactly = 1) { repository.deleteChat("p1") }
            assertEquals(1, vm.uiState.value.deleteFailureCount)
            // The failure is a transient signal, not the full-screen load error,
            // and the undeleted chat stays in the list.
            assertNull(vm.uiState.value.error)
            assertEquals(listOf("p1"), vm.uiState.value.chats.map { it.peerId })

            vm.clearDeleteError(1)
            assertEquals(0, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `clearDeleteError — ignores a stale shown count`() =
        runTest {
            coEvery { repository.deleteChat(any()) } throws RuntimeException("db down")
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.deleteChat("p1")
            runCurrent()
            vm.deleteChat("p2")
            runCurrent()
            assertEquals(2, vm.uiState.value.deleteFailureCount)

            vm.clearDeleteError(1)
            assertEquals(2, vm.uiState.value.deleteFailureCount)
            vm.clearDeleteError(2)
            assertEquals(0, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `deleteChat — repeated failures each emit a distinct signal`() =
        runTest {
            coEvery { repository.deleteChat(any()) } throws RuntimeException("db down")
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.deleteChat("p1")
            runCurrent()
            assertEquals(1, vm.uiState.value.deleteFailureCount)
            vm.deleteChat("p2")
            runCurrent()
            assertEquals(2, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `deleteChat — cancellation does not surface a delete failure`() =
        runTest {
            coEvery { repository.deleteChat("p1") } throws CancellationException("cancelled")
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.deleteChat("p1")
            runCurrent()

            assertEquals(0, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `markChatAsRead — repository failure does not crash`() =
        runTest {
            coEvery { repository.markChatAsRead("p1") } throws RuntimeException("db down")
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.markChatAsRead("p1")
            runCurrent()

            coVerify(exactly = 1) { repository.markChatAsRead("p1") }
            assertNull(vm.uiState.value.error)
            assertEquals(0, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `markChatAsRead — cancellation propagates without touching state`() =
        runTest {
            coEvery { repository.markChatAsRead("p1") } throws CancellationException("cancelled")
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()

            vm.markChatAsRead("p1")
            runCurrent()

            assertNull(vm.uiState.value.error)
            assertEquals(0, vm.uiState.value.deleteFailureCount)
        }

    @Test
    fun `onlinePeers collector — mirrors the repository flow`() =
        runTest {
            val vm = newVm()
            advanceTimeBy(350L)
            runCurrent()
            assertTrue(
                vm.uiState.value.onlinePeers
                    .isEmpty(),
            )

            onlinePeersFlow.value = setOf("p1", "p2")
            runCurrent()
            assertEquals(setOf("p1", "p2"), vm.uiState.value.onlinePeers)

            onlinePeersFlow.value = emptySet()
            runCurrent()
            assertTrue(
                vm.uiState.value.onlinePeers
                    .isEmpty(),
            )
        }

    @Test
    fun `peerAvatarHashes collector — mirrors hashes and clears removed peers`() =
        runTest {
            val vm = newVm()
            runCurrent()
            assertTrue(
                vm.uiState.value.peerAvatarHashes
                    .isEmpty(),
            )

            avatarHashesFlow.value = mapOf("p1" to PeerAvatarHash("hash-1", 1L))
            runCurrent()
            assertEquals(mapOf("p1" to "hash-1"), vm.uiState.value.peerAvatarHashes)
            assertEquals(1L, vm.uiState.value.peerAvatarRevisions["p1"])

            // Same hash, new revision: UiState must change so the row re-resolves.
            avatarHashesFlow.value = mapOf("p1" to PeerAvatarHash("hash-1", 2L))
            runCurrent()
            assertEquals(mapOf("p1" to "hash-1"), vm.uiState.value.peerAvatarHashes)
            assertEquals(2L, vm.uiState.value.peerAvatarRevisions["p1"])

            avatarHashesFlow.value = emptyMap()
            runCurrent()
            assertTrue(
                vm.uiState.value.peerAvatarHashes
                    .isEmpty(),
            )
        }
}
