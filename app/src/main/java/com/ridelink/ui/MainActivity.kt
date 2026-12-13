package com.ridelink.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headset
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.TwoWheeler
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import com.ridelink.RideLinkApp

class MainActivity : ComponentActivity() {
    private val permissions = ActivityResultContracts.RequestMultiplePermissions()
    private val askPermissions = registerForActivityResult(permissions) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        askPermissions.launch(requiredPermissions())
        val session = (application as RideLinkApp).session
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFFFF6D00), secondary = Color(0xFF00E5FF))) {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                Scaffold(bottomBar = {
                    NavigationBar {
                        NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.Default.TwoWheeler, null) }, label = { Text("Ride") })
                        NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Default.Headset, null) }, label = { Text("Helmet test") })
                        NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Default.Settings, null) }, label = { Text("Settings") })
                    }
                }) { pad ->
                    val m = Modifier.padding(pad)
                    when (tab) {
                        0 -> RideScreen(session, m)
                        1 -> CompatibilityTestScreen(session, m)
                        else -> SettingsScreen(session, m)
                    }
                }
            }
        }
    }

    companion object {
        fun requiredPermissions(): Array<String> = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 31) add(Manifest.permission.BLUETOOTH_CONNECT)
            if (Build.VERSION.SDK_INT >= 33) { add(Manifest.permission.NEARBY_WIFI_DEVICES); add(Manifest.permission.POST_NOTIFICATIONS) }
            else add(Manifest.permission.ACCESS_FINE_LOCATION) // Wi-Fi Direct discovery before Android 13
        }.toTypedArray()
    }
}
