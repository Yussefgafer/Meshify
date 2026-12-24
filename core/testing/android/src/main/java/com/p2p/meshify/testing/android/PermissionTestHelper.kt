package com.p2p.meshify.testing.android

import android.app.Instrumentation
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.FileInputStream
import java.util.regex.Pattern

/**
 * Runtime-permission and system permission-dialog controls for device tests.
 *
 * [targetPackage] defaults to the instrumented app's own package. Revoking a runtime permission
 * of that package kills its process and crashes the instrumentation runner, so [revoke] refuses
 * it; target another package (for example the test APK package, which has no running process)
 * to smoke-test revoke safely.
 */
class PermissionTestHelper(
    private val context: Context,
    private val instrumentation: Instrumentation = InstrumentationRegistry.getInstrumentation(),
    private val targetPackage: String = context.packageName,
) {
    private val uiAutomation get() = instrumentation.uiAutomation
    private val device get() = UiDevice.getInstance(instrumentation)

    fun isGranted(permission: String): Boolean =
        context.packageManager.checkPermission(permission, targetPackage) == PackageManager.PERMISSION_GRANTED

    fun grant(permission: String) {
        resetDontAskAgain(permission)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            uiAutomation.grantRuntimePermission(targetPackage, permission)
        } else {
            requireShellArgument(permission)
            requireShellArgument(targetPackage)
            executeShell("pm grant $targetPackage $permission")
        }
        DeviceCapabilities.requirePermission(context, permission, granted = true, packageName = targetPackage)
    }

    fun revoke(permission: String) {
        val instrumentedPackage = instrumentation.targetContext.packageName
        if (targetPackage == instrumentedPackage) {
            throw AssertionError(
                "Refusing to revoke $permission from $targetPackage: revoking a runtime permission " +
                    "of the instrumented app's own package kills its process and crashes the " +
                    "instrumentation runner. Revoke it host-side before the test run " +
                    "(adb shell pm revoke $targetPackage $permission) or use Android Test Orchestrator.",
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            uiAutomation.revokeRuntimePermission(targetPackage, permission)
        } else {
            requireShellArgument(permission)
            requireShellArgument(targetPackage)
            executeShell("pm revoke $targetPackage $permission")
        }
        resetDontAskAgain(permission)
        DeviceCapabilities.requirePermission(context, permission, granted = false, packageName = targetPackage)
    }

    /** Clears both flags that can suppress a future system permission dialog. */
    fun resetDontAskAgain(permission: String) {
        requireShellArgument(permission)
        requireShellArgument(targetPackage)
        executeShell(
            "pm clear-permission-flags $targetPackage $permission user-set user-fixed",
        )
    }

    fun isPermissionDialogVisible(): Boolean =
        findPermissionButton(allow = true) != null || findPermissionButton(allow = false) != null

    fun clickPermissionDialogAllow() {
        clickPermissionDialogButton(allow = true)
    }

    fun clickPermissionDialogDeny() {
        clickPermissionDialogButton(allow = false)
    }

    private fun clickPermissionDialogButton(allow: Boolean) {
        val buttonName = if (allow) "allow" else "deny"
        val selector = By.res(Pattern.compile(".*:id/permission_${buttonName}_button"))
        val button = device.wait(Until.findObject(selector), PERMISSION_DIALOG_TIMEOUT_MS)
        if (button == null || button.applicationPackage !in PERMISSION_CONTROLLER_PACKAGES) {
            throw AssertionError("System permission dialog $buttonName button was not found")
        }
        button.click()
        device.waitForIdle()
    }

    private fun findPermissionButton(allow: Boolean) =
        device.findObjects(
            By.res(Pattern.compile(".*:id/permission_${if (allow) "allow" else "deny"}_button")),
        ).firstOrNull { it.applicationPackage in PERMISSION_CONTROLLER_PACKAGES }

    private fun executeShell(command: String) {
        val descriptor = uiAutomation.executeShellCommand("$command 2>&1")
            ?: throw AssertionError("UiAutomation returned no shell output stream")
        val output = descriptor.use { it.readText() }.trim()
        if (output.isNotEmpty()) {
            throw AssertionError("Shell command did not complete cleanly: $command\n$output")
        }
    }

    private fun ParcelFileDescriptor.readText(): String {
        // The caller closes the owning descriptor after this read.
        val input = FileInputStream(fileDescriptor)
        return String(input.readBytes(), Charsets.UTF_8)
    }

    private fun requireShellArgument(value: String) {
        require(SHELL_ARGUMENT.matches(value)) { "Invalid shell argument: $value" }
    }

    private companion object {
        const val PERMISSION_DIALOG_TIMEOUT_MS: Long = 5_000L
        val PERMISSION_CONTROLLER_PACKAGES = setOf(
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
        )
        val SHELL_ARGUMENT = Regex("[A-Za-z0-9_.]+")
    }
}
