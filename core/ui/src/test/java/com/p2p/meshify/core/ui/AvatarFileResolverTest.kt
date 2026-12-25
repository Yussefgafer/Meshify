package com.p2p.meshify.core.ui

import android.content.Context
import com.p2p.meshify.core.ui.components.resolvePeerAvatarFile
import com.p2p.meshify.core.util.FileUtils
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.nio.file.Files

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
        val hash = "a".repeat(64)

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

    @Test
    fun `unsafe hashes never resolve even when the targeted file exists outside avatars`() {
        val dir =
            File.createTempFile("meshify_avatar_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        val outside = File(dir, "secret.txt").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val avatarsDir = File(dir, "avatars").apply { mkdirs() }
        val shortName = "a".repeat(63)
        val nonHexName = "g".repeat(64)
        val shortFile = File(avatarsDir, shortName).apply { writeBytes(byteArrayOf(1)) }
        val nonHexFile = File(avatarsDir, nonHexName).apply { writeBytes(byteArrayOf(1)) }

        try {
            assertNull(resolvePeerAvatarFile(context, "../secret.txt"))
            assertNull(resolvePeerAvatarFile(context, "..\\secret.txt"))
            assertNull(resolvePeerAvatarFile(context, shortName))
            assertNull(resolvePeerAvatarFile(context, nonHexName))
            assertNull(resolvePeerAvatarFile(context, ""))
        } finally {
            shortFile.delete()
            nonHexFile.delete()
            avatarsDir.delete()
            outside.delete()
            dir.delete()
        }
    }

    @Test
    fun `FileUtils getFilePath rejects unsafe avatar names and symlinks`() {
        val dir =
            File.createTempFile("meshify_avatar_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        val outside = File(dir, "secret.txt").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val avatarsDir = File(dir, "avatars").apply { mkdirs() }
        val validHash = "b".repeat(64)
        val shortName = "a".repeat(63)
        val nonHexName = "g".repeat(64)
        val validFile = File(avatarsDir, validHash).apply { writeBytes(byteArrayOf(1)) }
        val shortFile = File(avatarsDir, shortName).apply { writeBytes(byteArrayOf(1)) }
        val nonHexFile = File(avatarsDir, nonHexName).apply { writeBytes(byteArrayOf(1)) }
        val link = File(avatarsDir, "c".repeat(64))

        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            assertEquals(validFile.absolutePath, FileUtils.getFilePath(context, validHash, "avatars"))
            assertNull(FileUtils.getFilePath(context, "../secret.txt", "avatars"))
            assertNull(FileUtils.getFilePath(context, shortName, "avatars"))
            assertNull(FileUtils.getFilePath(context, nonHexName, "avatars"))
            assertNull(FileUtils.getFilePath(context, link.name, "avatars"))
        } finally {
            link.delete()
            validFile.delete()
            shortFile.delete()
            nonHexFile.delete()
            avatarsDir.delete()
            outside.delete()
            dir.delete()
        }
    }

    @Test
    fun `symlink inside avatars pointing outside never resolves`() {
        val dir =
            File.createTempFile("meshify_avatar_", "_${System.nanoTime()}").apply {
                delete()
                mkdirs()
            }
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns dir
        val hash = "b".repeat(64)
        val outside = File(dir, "secret.txt").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        val avatarsDir = File(dir, "avatars").apply { mkdirs() }
        val link = File(avatarsDir, hash)

        try {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
            assertNull(resolvePeerAvatarFile(context, hash))
        } finally {
            link.delete()
            avatarsDir.delete()
            outside.delete()
            dir.delete()
        }
    }

    private fun avatarFileOrNull(
        dir: File,
        hash: String,
    ): File? = File(File(dir, "avatars"), hash).takeIf { it.exists() }
}
