package com.ridelink.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.core.RideSession
import com.ridelink.core.WifiDirectRole

@Composable
fun SettingsScreen(session: RideSession, modifier: Modifier) {
    var c by remember { mutableStateOf(session.config) }
    val riding by session.active.collectAsState()
    val profile = remember(c.preferredHelmet) { session.prefs.helmetProfile(c.preferredHelmet) }
    var trim by remember(profile) { mutableFloatStateOf((profile?.latencyTrimMs ?: 0).toFloat()) }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        if (riding) Text("Changes to links and mode apply to the next ride.", color = Warn)

        Section("Rider") {
            OutlinedTextField(c.riderName, { c = c.copy(riderName = it.take(24)) }, label = { Text("Your name") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.groupCode, { c = c.copy(groupCode = it.uppercase().take(16)) }, label = { Text("Group code (same for all riders)") }, modifier = Modifier.fillMaxWidth())
        }

        Section("Helmet audio mode") {
            Row {
                FilterChip(c.mode == AudioRouteMode.INTERCOM, { c = c.copy(mode = AudioRouteMode.INTERCOM) }, { Text("Intercom") }, Modifier.padding(end = 8.dp))
                FilterChip(c.mode == AudioRouteMode.HIFI_PTT, { c = c.copy(mode = AudioRouteMode.HIFI_PTT) }, { Text("HiFi push-to-talk") })
            }
            Text(if (c.mode == AudioRouteMode.INTERCOM)
                "Helmet mic always live (voice-activated). Music plays through the narrowband call channel."
            else "Stereo music over A2DP. Hold to talk: the helmet switches to call audio while you speak (0.5-2 s).",
                style = MaterialTheme.typography.bodySmall)
            Text("VOX sensitivity: ${c.voxMarginDb.toInt()} dB above wind noise")
            Slider(c.voxMarginDb, { c = c.copy(voxMarginDb = it) }, valueRange = 4f..20f)
            Text("Music level while someone talks: ${(c.duckLevel * 100).toInt()}%")
            Slider(c.duckLevel, { c = c.copy(duckLevel = it) }, valueRange = 0f..0.5f)
            Text("Music volume: ${(c.musicVolume * 100).toInt()}%")
            Slider(c.musicVolume, { c = c.copy(musicVolume = it) }, valueRange = 0f..1f)
            if (profile != null) {
                Text("Music sync trim for ${profile.name}: ${trim.toInt()} ms")
                Slider(trim, { trim = it }, valueRange = -300f..300f)
            }
        }

        Section("Nearby riders (no internet)") {
            Toggle("Wi-Fi link (Wi-Fi Direct or shared Wi-Fi/hotspot)", c.useLan) { c = c.copy(useLan = it) }
            Text("Wi-Fi Direct role (not needed if everyone is on the same Wi-Fi or hotspot):", style = MaterialTheme.typography.bodySmall)
            Row {
                WifiDirectRole.entries.forEach { r ->
                    FilterChip(c.wifiDirectRole == r, { c = c.copy(wifiDirectRole = r) },
                        { Text(when (r) { WifiDirectRole.OFF -> "Off"; WifiDirectRole.LEADER -> "Leader"; WifiDirectRole.MEMBER -> "Join" }) },
                        Modifier.padding(end = 8.dp))
                }
            }
        }

        Section("Distant riders (internet)") {
            Toggle("WebRTC via SFU server", c.useInternet) { c = c.copy(useInternet = it) }
            OutlinedTextField(c.sfuUrl, { c = c.copy(sfuUrl = it.trim()) }, label = { Text("SFU URL (wss://...)") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(c.tokenUrl, { c = c.copy(tokenUrl = it.trim()) }, label = { Text("Token URL (https://.../token)") }, modifier = Modifier.fillMaxWidth())
        }

        Button(onClick = {
            session.updateConfig(c)
            profile?.let { session.prefs.saveHelmetProfile(it.copy(latencyTrimMs = trim.toInt())) }
            session.mixer.latencyTrimUs = trim.toLong() * 1000
        }, modifier = Modifier.fillMaxWidth()) { Text("Save") }
    }
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f)); Switch(value, onChange)
    }
}
