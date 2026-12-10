package com.synkro.server

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.synkro.server.core.server.contract.ContractConstants
import dagger.hilt.android.AndroidEntryPoint

/**
 * Minimal Compose placeholder for Task S-01 scaffold.
 * Companion setup UI (QR pairing, permissions, kill switch, audit log) is implemented in Task S-06.
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                SynkroPlaceholderScreen()
            }
        }
    }
}

@Composable
private fun SynkroPlaceholderScreen() {
    Surface(modifier = Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = "Synkro Android Server",
                style = MaterialTheme.typography.headlineMedium,
            )
            Text(
                text = "Contract v${ContractConstants.CONTRACT_VERSION} · Port :${ContractConstants.DEFAULT_HTTPS_PORT}",
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
