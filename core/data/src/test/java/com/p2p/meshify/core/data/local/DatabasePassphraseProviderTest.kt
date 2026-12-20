package com.p2p.meshify.core.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE, sdk = [33])
class DatabasePassphraseProviderTest {
    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences

    private class FakeKeyWrapper : DatabaseKeyWrapper {
        var wrapCalls = 0
        var unwrapCalls = 0
        var failOnWrap = false
        var failOnUnwrap = false

        override fun wrap(passphrase: ByteArray): String {
            wrapCalls++
            if (failOnWrap) {
                throw IllegalStateException("wrap failed")
            }
            return WRAPPED_PREFIX + Base64.encodeToString(passphrase, Base64.NO_WRAP)
        }

        override fun unwrap(wrapped: String): ByteArray {
            unwrapCalls++
            if (failOnUnwrap) {
                throw IllegalStateException("unwrap failed")
            }
            require(wrapped.startsWith(WRAPPED_PREFIX)) { "bad wrapped value" }
            return Base64.decode(wrapped.removePrefix(WRAPPED_PREFIX), Base64.NO_WRAP)
        }

        private companion object {
            const val WRAPPED_PREFIX = "wrapped:"
        }
    }

    private class ThreadSafeFakeKeyWrapper : DatabaseKeyWrapper {
        val wrapCalls = AtomicInteger(0)
        val unwrapCalls = AtomicInteger(0)

        override fun wrap(passphrase: ByteArray): String {
            wrapCalls.incrementAndGet()
            return WRAPPED_PREFIX + Base64.encodeToString(passphrase, Base64.NO_WRAP)
        }

        override fun unwrap(wrapped: String): ByteArray {
            unwrapCalls.incrementAndGet()
            require(wrapped.startsWith(WRAPPED_PREFIX)) { "bad wrapped value" }
            return Base64.decode(wrapped.removePrefix(WRAPPED_PREFIX), Base64.NO_WRAP)
        }

        private companion object {
            const val WRAPPED_PREFIX = "wrapped:"
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        prefs = context.getSharedPreferences(DatabasePassphraseProvider.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs.edit().clear().commit()
    }

    @Test
    fun firstCall_generatesPassphraseWrapsOnceAndStoresWrappedValue() {
        val fake = FakeKeyWrapper()
        val provider = DatabasePassphraseProvider(context, fake)

        assertFalse(provider.hasStoredPassphrase())

        val passphrase = provider.getOrCreatePassphrase()

        assertEquals(DatabasePassphraseProvider.PASSPHRASE_BYTES, passphrase.size)
        assertEquals(1, fake.wrapCalls)
        assertTrue(provider.hasStoredPassphrase())

        val stored = prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null)
        assertNotNull(stored)
        assertTrue(stored!!.startsWith("wrapped:"))
        assertFalse(stored == Base64.encodeToString(passphrase, Base64.NO_WRAP))
    }

    @Test
    fun secondProviderInstance_returnsIdenticalPassphraseWithoutWrappingAgain() {
        val firstFake = FakeKeyWrapper()
        val firstProvider = DatabasePassphraseProvider(context, firstFake)
        val firstPassphrase = firstProvider.getOrCreatePassphrase()

        val secondFake = FakeKeyWrapper()
        val secondProvider = DatabasePassphraseProvider(context, secondFake)
        val secondPassphrase = secondProvider.getOrCreatePassphrase()

        assertArrayEquals(firstPassphrase, secondPassphrase)
        assertEquals(0, secondFake.wrapCalls)
        assertEquals(1, secondFake.unwrapCalls)
    }

    @Test
    fun clearingPrefsThenCreatingAgain_yieldsDifferentPassphrase() {
        val fake = FakeKeyWrapper()
        val provider = DatabasePassphraseProvider(context, fake)
        val firstPassphrase = provider.getOrCreatePassphrase()

        prefs.edit().clear().commit()
        val secondPassphrase = provider.getOrCreatePassphrase()

        assertEquals(2, fake.wrapCalls)
        assertFalse(firstPassphrase.contentEquals(secondPassphrase))
    }

    @Test
    fun corruptedStoredValue_throwsAndLeavesStoredValueUnchanged() {
        val fake = FakeKeyWrapper()
        val provider = DatabasePassphraseProvider(context, fake)
        prefs
            .edit()
            .putString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, "corrupted-value")
            .commit()

        assertThrows(DatabaseEncryptionException::class.java) {
            provider.getOrCreatePassphrase()
        }

        assertEquals(
            "corrupted-value",
            prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null),
        )
    }

    @Test
    fun unwrapFailure_throwsAndLeavesStoredValueUnchanged() {
        val fake = FakeKeyWrapper()
        val provider = DatabasePassphraseProvider(context, fake)
        val passphrase = provider.getOrCreatePassphrase()
        assertEquals(DatabasePassphraseProvider.PASSPHRASE_BYTES, passphrase.size)
        val storedBefore = prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null)

        fake.failOnUnwrap = true
        val failingProvider = DatabasePassphraseProvider(context, fake)

        assertThrows(DatabaseEncryptionException::class.java) {
            failingProvider.getOrCreatePassphrase()
        }

        assertEquals(
            storedBefore,
            prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null),
        )
    }

    @Test
    fun wrapFailure_throwsAndWritesNothing() {
        val fake = FakeKeyWrapper().apply { failOnWrap = true }
        val provider = DatabasePassphraseProvider(context, fake)

        assertThrows(DatabaseEncryptionException::class.java) {
            provider.getOrCreatePassphrase()
        }

        assertEquals(1, fake.wrapCalls)
        assertFalse(provider.hasStoredPassphrase())
        assertNull(prefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null))
    }

    @Test
    fun commitFailure_throwsDatabaseEncryptionException() {
        val mockContext = mockk<Context>()
        val mockPrefs = mockk<SharedPreferences>()
        val mockEditor = mockk<SharedPreferences.Editor>()

        every {
            mockContext.getSharedPreferences(
                DatabasePassphraseProvider.PREFS_NAME,
                Context.MODE_PRIVATE,
            )
        } returns mockPrefs
        every {
            mockPrefs.getString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, null)
        } returns null
        every { mockPrefs.edit() } returns mockEditor
        every {
            mockEditor.putString(DatabasePassphraseProvider.PREF_WRAPPED_PASSPHRASE, any())
        } returns mockEditor
        every { mockEditor.commit() } returns false

        val provider = DatabasePassphraseProvider(mockContext, FakeKeyWrapper())

        assertThrows(DatabaseEncryptionException::class.java) {
            provider.getOrCreatePassphrase()
        }
    }

    @Test
    fun concurrentGetOrCreatePassphrase_wrapsOnceAndReturnsSamePassphraseToAllThreads() {
        val fake = ThreadSafeFakeKeyWrapper()
        val provider = DatabasePassphraseProvider(context, fake)
        val threadCount = 8
        val startLatch = CountDownLatch(1)
        val executor = Executors.newFixedThreadPool(threadCount)
        try {
            val futures =
                List(threadCount) {
                    executor.submit<ByteArray> {
                        check(startLatch.await(30, TimeUnit.SECONDS)) {
                            "Timed out waiting for the start latch"
                        }
                        provider.getOrCreatePassphrase()
                    }
                }
            startLatch.countDown()
            val passphrases =
                futures.map { it.get(30, TimeUnit.SECONDS) }

            assertEquals(threadCount, passphrases.size)
            val first = passphrases.first()
            for (passphrase in passphrases) {
                assertArrayEquals(first, passphrase)
            }
            assertEquals(1, fake.wrapCalls.get())
        } finally {
            executor.shutdownNow()
            assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS))
        }
    }
}
