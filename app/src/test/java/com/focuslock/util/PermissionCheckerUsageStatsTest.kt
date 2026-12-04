package com.focuslock.util

import android.Manifest
import android.app.AppOpsManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Process
import androidx.test.core.app.ApplicationProvider
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
class PermissionCheckerUsageStatsTest {

    private fun mockUsageContext(mode: Int, selfPermission: Int): Pair<Context, AppOpsManager> {
        val context = mockk<Context>(relaxed = true)
        val appOps = mockk<AppOpsManager>(relaxed = true)
        every { context.packageName } returns "com.focuslock"
        every { context.getSystemService(Context.APP_OPS_SERVICE) } returns appOps
        every { context.checkPermission(Manifest.permission.PACKAGE_USAGE_STATS, Process.myPid(), Process.myUid()) } returns selfPermission
        @Suppress("DEPRECATION")
        every { appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), "com.focuslock") } returns mode
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            every { appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), "com.focuslock") } returns mode
        }
        return context to appOps
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `API 29+ MODE_ALLOWED returns true via unsafeCheckOpNoThrow`() {
        val (context, appOps) = mockUsageContext(
            mode = AppOpsManager.MODE_ALLOWED,
            selfPermission = PackageManager.PERMISSION_DENIED
        )

        assertTrue(PermissionChecker.isUsageAccessGranted(context))
        verify(exactly = 1) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), "com.focuslock")
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.P])
    fun `API 28 MODE_ALLOWED returns true via checkOpNoThrow`() {
        val (context, appOps) = mockUsageContext(
            mode = AppOpsManager.MODE_ALLOWED,
            selfPermission = PackageManager.PERMISSION_DENIED
        )

        assertTrue(PermissionChecker.isUsageAccessGranted(context))
        @Suppress("DEPRECATION")
        verify(exactly = 1) {
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), "com.focuslock")
        }
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `fresh install MODE_DEFAULT without self permission returns false`() {
        val (context, _) = mockUsageContext(
            mode = AppOpsManager.MODE_DEFAULT,
            selfPermission = PackageManager.PERMISSION_DENIED
        )

        assertFalse(PermissionChecker.isUsageAccessGranted(context))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `MODE_DEFAULT with PACKAGE_USAGE_STATS granted returns true`() {
        val (context, _) = mockUsageContext(
            mode = AppOpsManager.MODE_DEFAULT,
            selfPermission = PackageManager.PERMISSION_GRANTED
        )

        assertTrue(PermissionChecker.isUsageAccessGranted(context))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `MODE_IGNORED returns false even if self permission granted`() {
        val (context, _) = mockUsageContext(
            mode = AppOpsManager.MODE_IGNORED,
            selfPermission = PackageManager.PERMISSION_GRANTED
        )

        assertFalse(PermissionChecker.isUsageAccessGranted(context))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.O])
    fun `isPrivateDnsActive returns false below API 28`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(PermissionChecker.isPrivateDnsActive(context))
    }

    @Test
    @Config(sdk = [Build.VERSION_CODES.TIRAMISU])
    fun `isPrivateDnsActive ignores VPN network and detects non-VPN internet network`() {
        val context = mockk<Context>(relaxed = true)
        val cm = mockk<ConnectivityManager>(relaxed = true)
        val vpnNet = mockk<Network>()
        val wifiNet = mockk<Network>()
        val vpnCaps = mockk<NetworkCapabilities>()
        val wifiCaps = mockk<NetworkCapabilities>()
        val vpnLinks = mockk<LinkProperties>()
        val wifiLinks = mockk<LinkProperties>()

        every { context.getSystemService(Context.CONNECTIVITY_SERVICE) } returns cm
        every { context.getSystemService(ConnectivityManager::class.java) } returns cm
        @Suppress("DEPRECATION")
        every { cm.allNetworks } returns arrayOf(vpnNet, wifiNet)

        every { cm.getNetworkCapabilities(vpnNet) } returns vpnCaps
        every { vpnCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { vpnCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) } returns false
        every { cm.getLinkProperties(vpnNet) } returns vpnLinks
        every { vpnLinks.isPrivateDnsActive } returns true

        every { cm.getNetworkCapabilities(wifiNet) } returns wifiCaps
        every { wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns true
        every { wifiCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN) } returns true
        every { cm.getLinkProperties(wifiNet) } returns wifiLinks
        every { wifiLinks.isPrivateDnsActive } returns false

        assertFalse(PermissionChecker.isPrivateDnsActive(context))

        every { wifiLinks.isPrivateDnsActive } returns true
        assertTrue(PermissionChecker.isPrivateDnsActive(context))
    }
}
