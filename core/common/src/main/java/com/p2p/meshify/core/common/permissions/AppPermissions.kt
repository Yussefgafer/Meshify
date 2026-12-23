package com.p2p.meshify.core.common.permissions

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import com.p2p.meshify.core.common.R

/** Icon slot for a permission row; the UI layer maps each value to a vector. */
enum class AppPermissionIcon {
    Wifi,
    Bluetooth,
    Notifications,
    Location
}

/** One requestable permission group shown in onboarding and Settings. */
data class AppPermission(
    val id: String,
    val icon: AppPermissionIcon,
    @StringRes val labelRes: Int,
    @StringRes val descriptionRes: Int,
    val isRequired: Boolean,
    val androidPermissions: List<String>
)

/** Single source of truth for which runtime permissions the app asks for. */
object AppPermissions {

    const val ID_NEARBY_WIFI = "nearby_wifi"
    const val ID_LOCATION = "location"
    const val ID_BLUETOOTH = "bluetooth"
    const val ID_NOTIFICATIONS = "notifications"

    fun all(sdkInt: Int = Build.VERSION.SDK_INT): List<AppPermission> {
        val permissions = mutableListOf<AppPermission>()

        // API 31 and 32 have no required permission: the manifest limits
        // ACCESS_FINE_LOCATION with maxSdkVersion 30, and NEARBY_WIFI_DEVICES
        // only exists from API 33.
        when {
            sdkInt >= Build.VERSION_CODES.TIRAMISU -> permissions.add(
                AppPermission(
                    id = ID_NEARBY_WIFI,
                    icon = AppPermissionIcon.Wifi,
                    labelRes = R.string.permission_nearby_title,
                    descriptionRes = R.string.permission_nearby_desc,
                    isRequired = true,
                    androidPermissions = listOf(Manifest.permission.NEARBY_WIFI_DEVICES)
                )
            )
            sdkInt < Build.VERSION_CODES.S -> permissions.add(
                AppPermission(
                    id = ID_LOCATION,
                    icon = AppPermissionIcon.Location,
                    labelRes = R.string.permission_location_title,
                    descriptionRes = R.string.permission_location_desc,
                    isRequired = true,
                    androidPermissions = listOf(Manifest.permission.ACCESS_FINE_LOCATION)
                )
            )
        }

        if (sdkInt >= Build.VERSION_CODES.S) {
            permissions.add(
                AppPermission(
                    id = ID_BLUETOOTH,
                    icon = AppPermissionIcon.Bluetooth,
                    labelRes = R.string.permission_bluetooth_title,
                    descriptionRes = R.string.permission_bluetooth_desc,
                    isRequired = false,
                    androidPermissions = listOf(
                        Manifest.permission.BLUETOOTH_SCAN,
                        Manifest.permission.BLUETOOTH_CONNECT,
                        Manifest.permission.BLUETOOTH_ADVERTISE
                    )
                )
            )
        }

        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(
                AppPermission(
                    id = ID_NOTIFICATIONS,
                    icon = AppPermissionIcon.Notifications,
                    labelRes = R.string.permission_notifications_title,
                    descriptionRes = R.string.permission_notifications_desc,
                    isRequired = false,
                    androidPermissions = listOf(Manifest.permission.POST_NOTIFICATIONS)
                )
            )
        }

        return permissions
    }

    /** True only when every Android permission backing [permission] is granted. */
    fun isGranted(context: Context, permission: AppPermission): Boolean =
        permission.androidPermissions.all { androidPermission ->
            ContextCompat.checkSelfPermission(context, androidPermission) ==
                PackageManager.PERMISSION_GRANTED
        }
}
