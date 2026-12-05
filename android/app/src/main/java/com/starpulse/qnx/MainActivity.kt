package com.starpulse.qnx

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.starpulse.qnx.ui.StarPulseScreen
import com.starpulse.qnx.ui.theme.StarPulseTheme

class MainActivity : ComponentActivity() {

    private val viewModel: StarPulseViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            StarPulseTheme {
                StarPulseScreen(viewModel)
            }
        }
    }

    override fun onStop() {
        // Put buffered drive readings on disk before Android may kill the process.
        viewModel.onAppBackgrounded()
        super.onStop()
    }
}
