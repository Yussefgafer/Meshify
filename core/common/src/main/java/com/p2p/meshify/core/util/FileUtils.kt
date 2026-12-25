package com.p2p.meshify.core.util

import android.content.Context
import android.net.Uri
import com.p2p.meshify.core.config.AppConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.security.MessageDigest

/** Avatar names are SHA-256 hex digests; peers can supply them in handshakes. */
private val AVATAR_HASH_REGEX = Regex("^[0-9a-fA-F]{64}$")

object FileUtils {
    /**
     * Reads bytes from a URI, up to [AppConfig.MAX_PAYLOAD_SIZE_BYTES].
     * Returns null when the stream cannot be opened, exceeds the bound, or
     * fails to read, so an oversized picked file fails the caller instead of
     * crashing the process with an OutOfMemoryError.
     */
    fun getBytesFromUri(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use {
                readBytesWithLimit(it, AppConfig.MAX_PAYLOAD_SIZE_BYTES)
            }
        } catch (e: OutOfMemoryError) {
            Logger.e("Failed to read bytes from URI: out of memory", e, tag = "FileUtils")
            null
        } catch (e: Exception) {
            Logger.e("Failed to read bytes from URI", e, tag = "FileUtils")
            null
        }
    }

    /**
     * Reads [input] fully, returning null as soon as more than [maxBytes]
     * bytes have been read. Allocation stays bounded by [maxBytes] plus one
     * buffer, so an oversized stream is rejected instead of being loaded
     * into memory in full.
     */
    internal fun readBytesWithLimit(input: InputStream, maxBytes: Int): ByteArray? {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(AppConfig.DEFAULT_BUFFER_SIZE)
        var totalBytes = 0
        while (true) {
            val readCount = input.read(buffer)
            if (readCount == -1) break
            totalBytes += readCount
            if (totalBytes > maxBytes) {
                Logger.e("Input exceeds the $maxBytes byte limit", tag = "FileUtils")
                return null
            }
            output.write(buffer, 0, readCount)
        }
        return output.toByteArray()
    }

    /**
     * Calculates the SHA-256 hash of a ByteArray.
     * Used for content-addressable storage (avatars, media).
     */
    fun calculateHash(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hashBytes = digest.digest(bytes)
        return hashBytes.joinToString("") { "%02x".format(it) }
    }

    /**
     * Saves ByteArray to a local file in app files directory under a specific category folder.
     * Uses internal storage for privacy and security.
     */
    fun saveBytesToInternalStorage(
        context: Context,
        fileName: String,
        data: ByteArray,
        category: String = "media"
    ): String? {
        return try {
            val dir = File(context.filesDir, category)
            if (!dir.exists()) dir.mkdirs()

            val file = File(dir, fileName)
            FileOutputStream(file).use {
                it.write(data)
            }
            file.absolutePath
        } catch (e: Exception) {
            Logger.e("Failed to save bytes to internal storage", e, tag = "FileUtils")
            null
        }
    }

    /**
     * Checks if a file exists inside the specified category folder. Avatar
     * names must be 64-character hex digests, and every candidate's canonical
     * path must stay inside the category directory so peer-supplied hashes
     * cannot probe files elsewhere in app-private storage.
     */
    fun getFilePath(context: Context, fileName: String, category: String = "media"): String? {
        return try {
            val categoryDir = File(context.filesDir, category)
            val categoryPath = categoryDir.canonicalPath + File.separator
            val candidate = File(categoryDir, fileName)
            if (!candidate.canonicalPath.startsWith(categoryPath)) return null
            if (category == "avatars" && !AVATAR_HASH_REGEX.matches(fileName)) return null
            if (candidate.exists()) candidate.absolutePath else null
        } catch (e: Exception) {
            Logger.e("Failed to resolve file path in $category", e, tag = "FileUtils")
            null
        }
    }
}
