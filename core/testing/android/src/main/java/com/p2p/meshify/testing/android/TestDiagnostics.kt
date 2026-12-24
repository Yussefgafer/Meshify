package com.p2p.meshify.testing.android

import android.app.Instrumentation
import android.content.Context
import android.graphics.Bitmap
import androidx.test.platform.app.InstrumentationRegistry
import com.p2p.meshify.core.util.Logger
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File
import java.io.FileInputStream

/** Locations for failure artifacts pulled from the device. */
object TestArtifacts {
    private const val DIRECTORY_NAME = "test-artifacts"

    @JvmStatic
    fun directory(context: Context): File {
        val root = context.getExternalFilesDir(null) ?: context.filesDir
        return File(root, DIRECTORY_NAME).apply {
            if (!isDirectory && !mkdirs() && !isDirectory) {
                throw AssertionError("Could not create test artifact directory $path")
            }
        }
    }
}

/** Captures logcat and a screenshot when a test fails. */
class FailureDiagnosticsRule(
    private val context: Context,
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation(),
) : TestWatcher() {
    override fun failed(
        e: Throwable,
        description: Description,
    ) {
        val directory = try {
            TestArtifacts.directory(context)
        } catch (throwable: Throwable) {
            Logger.e("Could not create failure artifact directory", throwable, tag = TAG)
            return
        }
        val baseName = sanitize("${description.className}-${description.displayName}")

        try {
            writeLogcat(File(directory, "$baseName-logcat.txt"))
        } catch (throwable: Throwable) {
            Logger.e("Could not capture logcat for ${description.displayName}", throwable, tag = TAG)
        }
        try {
            writeScreenshot(File(directory, "$baseName-screenshot.png"))
        } catch (throwable: Throwable) {
            Logger.e("Could not capture screenshot for ${description.displayName}", throwable, tag = TAG)
        }
    }

    private fun writeLogcat(file: File) {
        val descriptor = instrumentation.uiAutomation.executeShellCommand("logcat -d -v threadtime")
            ?: throw AssertionError("UiAutomation returned no logcat stream")
        val text = descriptor.use { pfd ->
            // The descriptor.use block owns and closes the underlying descriptor.
            val input = FileInputStream(pfd.fileDescriptor)
            String(input.readBytes(), Charsets.UTF_8)
        }
        file.writeText(text, Charsets.UTF_8)
    }

    private fun writeScreenshot(file: File) {
        val bitmap = instrumentation.uiAutomation.takeScreenshot()
            ?: throw AssertionError("UiAutomation returned no screenshot")
        try {
            file.outputStream().use { output ->
                if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) {
                    throw AssertionError("Could not encode screenshot ${file.path}")
                }
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun sanitize(value: String): String = value.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private companion object {
        const val TAG = "DeviceTestDiagnostics"
    }
}
