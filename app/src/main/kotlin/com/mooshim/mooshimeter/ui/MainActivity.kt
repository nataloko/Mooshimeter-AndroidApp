package com.mooshim.mooshimeter.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.mooshim.mooshimeter.ui.theme.MooshimeterTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            MooshimeterTheme {
                Scaffold(modifier = Modifier.fillMaxSize()) { insets ->
                    Placeholder(Modifier.padding(insets))
                }
            }
        }
    }
}

@Composable
private fun Placeholder(modifier: Modifier = Modifier) {
    Column(modifier = modifier.padding(16.dp)) {
        Text("Mooshimeter", style = MaterialTheme.typography.headlineMedium)
        Text(
            "Skeleton only — the scan screen arrives at M2.",
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}
