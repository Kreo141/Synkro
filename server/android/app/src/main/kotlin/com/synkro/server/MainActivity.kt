package com.synkro.server

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import androidx.core.content.ContextCompat
import com.synkro.server.ui.CompanionViewModel
import com.synkro.server.ui.SynkroCompanionApp
import dagger.hilt.android.AndroidEntryPoint

/**
 * Android Companion Setup & Control UI entry point (Task S-06 + M1 Polish).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: CompanionViewModel by viewModels()

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.onNotificationPermissionResult(granted)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            requestPostNotificationsPermissionIfNeeded(forceFeedbackIfGranted = false)
        }
        setContent {
            MaterialTheme {
                SynkroCompanionApp(
                    viewModel = viewModel,
                    onRequestPostNotifications = {
                        requestPostNotificationsPermissionIfNeeded(forceFeedbackIfGranted = true)
                    },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAll()
    }

    private fun requestPostNotificationsPermissionIfNeeded(forceFeedbackIfGranted: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            if (forceFeedbackIfGranted) {
                viewModel.onNotificationPermissionResult(granted = true)
            }
            return
        }
        val alreadyGranted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) {
            if (forceFeedbackIfGranted) {
                viewModel.onNotificationPermissionResult(granted = true)
            }
            return
        }
        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
}
