package com.focuslock.ui.overlay

import android.app.admin.DevicePolicyManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.net.VpnService
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.focuslock.MainActivity
import com.focuslock.R
import com.focuslock.data.session.SessionRuntimeController
import com.focuslock.di.BlockingServiceEntryPoint
import com.focuslock.domain.session.SessionEnforcementStateStore
import com.focuslock.domain.watchdog.ForegroundPolicyEvaluator
import com.focuslock.service.admin.FocusDeviceAdminReceiver
import com.focuslock.service.overlay.PermissionEnforcementService
import com.focuslock.ui.theme.FocusLockTheme
import com.focuslock.util.PermissionChecker
import dagger.hilt.android.EntryPointAccessors

class PermissionRepairActivity : ComponentActivity() {

    private val stateStore: SessionEnforcementStateStore? by lazy {
        runCatching {
            EntryPointAccessors.fromApplication(applicationContext, BlockingServiceEntryPoint::class.java)
                .sessionEnforcementStateStore()
        }.getOrNull()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContent {
            FocusLockTheme {
                RepairScreen(
                    onEnableOverlay = {
                        grantRepairGrace()
                        launchSettingsSafely(
                            Intent(
                                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                        )
                    },
                    onEnableUsageAccess = {
                        grantRepairGrace()
                        PermissionChecker.openUsageAccessSettings(this@PermissionRepairActivity)
                    },
                    onEnableDeviceAdmin = {
                        grantRepairGrace()
                        val intent = Intent(DevicePolicyManager.ACTION_ADD_DEVICE_ADMIN).apply {
                            putExtra(
                                DevicePolicyManager.EXTRA_DEVICE_ADMIN,
                                ComponentName(this@PermissionRepairActivity, FocusDeviceAdminReceiver::class.java)
                            )
                            putExtra(
                                DevicePolicyManager.EXTRA_ADD_EXPLANATION,
                                getString(R.string.device_admin_description)
                            )
                        }
                        launchSettingsSafely(intent)
                    },
                    onEnableVpn = {
                        val prepareIntent = VpnService.prepare(this@PermissionRepairActivity)
                        if (prepareIntent != null) {
                            grantRepairGrace()
                            launchSettingsSafely(prepareIntent)
                        } else if (areAllCriticalPermissionsGranted()) {
                            finishRepairCleanly()
                        }
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        stateStore?.setRepairUiForeground(true)
        stateStore?.clearRepairGrace()

        if (areAllCriticalPermissionsGranted()) {
            finishRepairCleanly()
        } else {
            // Hide attached enforcement or blocking overlays so repair controls remain usable; polling stays active.
            PermissionEnforcementService.hideOverlayIfAttached()
            stopService(Intent(this, com.focuslock.service.overlay.BlockingOverlayService::class.java))
        }
    }

    override fun onPause() {
        super.onPause()
        stateStore?.setRepairUiForeground(false)
    }

    private fun grantRepairGrace() {
        stateStore?.grantRepairGrace(ForegroundPolicyEvaluator.REPAIR_GRACE_CEILING_MS)
    }

    private fun launchSettingsSafely(intent: Intent) {
        try {
            startActivity(intent)
        } catch (_: ActivityNotFoundException) {
            // Device lacks a handler for this system settings action.
        }
    }

    private fun areAllCriticalPermissionsGranted(): Boolean {
        return PermissionChecker.areAllCriticalPermissionsGranted(this)
    }

    private fun finishRepairCleanly() {
        stateStore?.setRepairUiForeground(false)
        stateStore?.clearRepairGrace()
        if (stateStore?.isSessionActive() == true) {
            SessionRuntimeController.retryActiveServicesIfNeeded(this)
        }
        // MainActivity routes to the active session or category selection on its own.
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
        )
        finish()
    }

    companion object {
        fun createIntent(context: Context): Intent {
            return Intent(context, PermissionRepairActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
        }
    }
}

@Composable
fun RepairScreen(
    onEnableOverlay: () -> Unit,
    onEnableUsageAccess: () -> Unit,
    onEnableDeviceAdmin: () -> Unit,
    onEnableVpn: () -> Unit
) {
    // ponytail: Swallows back navigation to prevent lockdown escape (Android 13+ compatible).
    BackHandler {
        // Do nothing. The user must fix permissions.
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "SECURITY BREACH DETECTED",
                style = MaterialTheme.typography.headlineMedium,
                color = MaterialTheme.colorScheme.primary,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(24.dp))

            Text(
                text = "Critical permissions were revoked. This device is locked until permissions are restored.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                textAlign = TextAlign.Center
            )

            Spacer(modifier = Modifier.height(48.dp))

            Button(
                onClick = onEnableOverlay,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("1. Restore Overlay Permission")
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = onEnableUsageAccess,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.secondary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("2. Restore Usage Access")
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = onEnableDeviceAdmin,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("3. Restore Device Admin")
            }

            Spacer(modifier = Modifier.height(16.dp))

            Button(
                onClick = onEnableVpn,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("4. Restore VPN")
            }
        }
    }
}
