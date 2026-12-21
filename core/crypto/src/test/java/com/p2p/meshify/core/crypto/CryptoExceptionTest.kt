package com.p2p.meshify.core.crypto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoExceptionTest {

    @Test
    fun cryptoException_isException_andCarriesMessageAndCause() {
        val cause = IllegalStateException("cause")
        val ex = CryptoException("outer", cause)
        assertTrue(ex is Exception)
        assertEquals("outer", ex.message)
        assertSame(cause, ex.cause)
    }

    @Test
    fun cryptoException_withoutCause_hasNullCause() {
        val ex = CryptoException("msg")
        assertEquals("msg", ex.message)
        assertNull(ex.cause)
    }

    @Test
    fun cryptoDecryptionException_isCryptoException() {
        val cause = RuntimeException("decrypt fail")
        val ex = CryptoDecryptionException("decrypt msg", cause)
        assertTrue(ex is CryptoException)
        assertTrue(ex is Exception)
        assertEquals("decrypt msg", ex.message)
        assertSame(cause, ex.cause)
    }

    @Test
    fun cryptoDecryptionException_withoutCause_hasNullCause() {
        val ex = CryptoDecryptionException("decrypt only")
        assertEquals("decrypt only", ex.message)
        assertNull(ex.cause)
    }

    @Test
    fun hierarchy_allCryptoExceptionsCanBeCaughtAsCryptoException() {
        val variants: List<CryptoException> = listOf(
            CryptoException("a"),
            CryptoDecryptionException("b")
        )
        variants.forEach { ex ->
            var caught = false
            try {
                throw ex
            } catch (e: CryptoException) {
                caught = true
                assertSame(ex, e)
            }
            assertTrue("should be catchable as CryptoException: $ex", caught)
        }
    }

    @Test
    fun cryptoException_causeChainingPreservedThroughHierarchy() {
        val root = IllegalArgumentException("root")
        val decryptEx = CryptoDecryptionException("wrap", root)
        val crypto: CryptoException = decryptEx
        assertSame(root, crypto.cause)
        assertTrue(crypto is CryptoDecryptionException)
    }
}
