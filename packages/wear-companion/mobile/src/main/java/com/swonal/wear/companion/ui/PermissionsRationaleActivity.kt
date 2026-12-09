package com.swonal.wear.companion.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Required by Google Health Connect to display how Swonal uses health permissions.
 */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = "Swonal Health Connect Privacy",
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Text(
                            text = "Swonal Health Companion writes your completed Pixel Watch strength training " +
                                "sessions, heart rate samples, and active calories into Google Health Connect on " +
                                "your device.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Text(
                            text = "All workout and heart-rate data stays strictly local between your Pixel Watch, " +
                                "your Android phone, and your local Swonal Kiosk / Server. Swonal does not upload " +
                                "health data to third-party cloud servers.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Button(onClick = { finish() }) {
                            Text("Close")
                        }
                    }
                }
            }
        }
    }
}
