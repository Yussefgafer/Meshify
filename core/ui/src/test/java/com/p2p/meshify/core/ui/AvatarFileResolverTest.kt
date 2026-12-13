package com.p2p.meshify.core.ui

import android.content.Context
import com.p2p.meshify.core.ui.components.resolvePeerAvatarFile
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

/**
 * A peer's hash can arrive before its avatar file. Resolution must happen on
 * each lookup, otherwise the same hash keeps pointing at a missing file.
 */
class AvatarFileResolverTest {
    @Test
    fun `same hash resolves again after the avatar file is written`() {
        val dir =
            File.createTempFile("meshify_avatar_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        val hash = "hash-1"

        try {
            assertNull(resolvePeerAvatarFile(context, hash))

            val avatarFile = File(File(dir, "avatars"), hash)
            avatarFile.parentFile?.mkdirs()
            avatarFile.writeBytes(byteArrayOf(1, 2, 3))

            assertEquals(avatarFile.absolutePath, resolvePeerAvatarFile(context, hash)?.absolutePath)
        } finally {
            avatarFileOrNull(dir, hash)?.delete()
            dir.delete()
        }
    }

    @Test
    fun `null hash never resolves to a file`() {
        val dir =
            File.createTempFile("meshify_avatar_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        try {
            assertNull(resolvePeerAvatarFile(context, null))
        } finally {
            dir.delete()
        }
    }

    private fun avatarFileOrNull(
        dir: File,
        hash: String,
    ): File? = File(File(dir, "avatars"), hash).takeIf { it.exists() }
}
