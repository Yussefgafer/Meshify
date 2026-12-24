package com.p2p.meshify.testing.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/** Explicit capability checks. Tests fail instead of skipping when a requirement is absent. */
object DeviceCapabilities {
    @JvmStatic
    fun requireApiLevel(minimumApi: Int) {
        val actualApi = Build.VERSION.SDK_INT
        if (actualApi < minimumApi) {
            throw AssertionError("Requires API $minimumApi or higher; device is API $actualApi")
        }
    }

    @JvmStatic
    fun requireSystemFeature(
        context: Context,
        feature: String,
    ) {
        if (!context.packageManager.hasSystemFeature(feature)) {
            throw AssertionError("Required system feature is unavailable: $feature")
        }
    }

    @JvmStatic
    @JvmOverloads
    fun requirePermission(
        context: Context,
        permission: String,
        granted: Boolean = true,
        packageName: String = context.packageName,
    ) {
        val actual = context.packageManager.checkPermission(permission, packageName) == PackageManager.PERMISSION_GRANTED
        if (actual != granted) {
            val expectation = if (granted) "granted" else "revoked"
            throw AssertionError("Expected $permission to be $expectation for $packageName")
        }
    }
}
