package com.p2p.meshify.core.common.permissions

import android.Manifest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppPermissionsTest {

    @Test
    fun `SDK 30 has required location only`() {
        val permissions = AppPermissions.all(sdkInt = 30)

        assertEquals(1, permissions.size)
        assertEquals(AppPermissions.ID_LOCATION, permissions.single().id)
        assertTrue(permissions.single().isRequired)
        assertEquals(AppPermissionIcon.Location, permissions.single().icon)
        assertEquals(
            listOf(Manifest.permission.ACCESS_FINE_LOCATION),
            permissions.single().androidPermissions
        )
    }

    @Test
    fun `SDK 31 has optional bluetooth and no required permission`() {
        val permissions = AppPermissions.all(sdkInt = 31)

        assertEquals(1, permissions.size)
        assertEquals(AppPermissions.ID_BLUETOOTH, permissions.single().id)
        assertFalse(permissions.single().isRequired)
        assertEquals(AppPermissionIcon.Bluetooth, permissions.single().icon)
        assertEquals(
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_CONNECT,
                Manifest.permission.BLUETOOTH_ADVERTISE
            ),
            permissions.single().androidPermissions
        )
    }

    @Test
    fun `SDK 32 has no required permission`() {
        val permissions = AppPermissions.all(sdkInt = 32)

        assertTrue(permissions.none { it.isRequired })
        assertTrue(permissions.none { it.id == AppPermissions.ID_NEARBY_WIFI })
        assertTrue(permissions.none { it.id == AppPermissions.ID_LOCATION })
    }

    @Test
    fun `SDK 33 has required nearby wifi plus optional bluetooth and notifications`() {
        val permissions = AppPermissions.all(sdkInt = 33)

        assertEquals(
            listOf(
                AppPermissions.ID_NEARBY_WIFI,
                AppPermissions.ID_BLUETOOTH,
                AppPermissions.ID_NOTIFICATIONS
            ),
            permissions.map { it.id }
        )
        assertTrue(permissions.first().isRequired)
        assertEquals(AppPermissionIcon.Wifi, permissions.first().icon)
        assertEquals(
            listOf(Manifest.permission.NEARBY_WIFI_DEVICES),
            permissions.first().androidPermissions
        )
        assertTrue(permissions.drop(1).none { it.isRequired })
        assertEquals(
            listOf(Manifest.permission.POST_NOTIFICATIONS),
            permissions.last().androidPermissions
        )
    }

    @Test
    fun `SDK 34 matches SDK 33 catalog`() {
        assertEquals(
            AppPermissions.all(sdkInt = 33).map { it.id },
            AppPermissions.all(sdkInt = 34).map { it.id }
        )
    }
}
