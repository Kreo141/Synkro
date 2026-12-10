package com.synkro.server

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import com.synkro.server.ui.CompanionViewModel
import com.synkro.server.ui.SynkroCompanionApp
import dagger.hilt.android.AndroidEntryPoint

/**
 * Android Companion Setup & Control UI entry point (Task S-06).
 */
@AndroidEntryPoint
class MainActivity : ComponentActivity() {
    private val viewModel: CompanionViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                SynkroCompanionApp(viewModel = viewModel)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshAll()
    }
}
