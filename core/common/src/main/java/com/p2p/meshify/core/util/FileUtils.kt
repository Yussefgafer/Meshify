package com.p2p.meshify.core.util

import android.content.Context
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/** Avatar names are SHA-256 hex digests; peers can supply them in handshakes. */
private val AVATAR_HASH_REGEX = Regex("^[0-9a-fA-F]{64}$")

object FileUtils {
    /**
     * Reads bytes from a URI.
     */
    fun getBytesFromUri(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use {
                it.readBytes()
            }
        } catch (e: Exception) {
            Log.e("FileUtils", "Failed to read bytes from URI", e)
            null
        }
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
            Log.e("FileUtils", "Save Failed to $category/$fileName", e)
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
