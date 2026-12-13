package com.ridelink.ui

import android.app.Activity
import android.media.projection.MediaProjectionManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.audio.bluetooth.RouteState
import com.ridelink.audio.bluetooth.deviceTypeLabel
import com.ridelink.core.RideSession
import com.ridelink.service.RideLinkService
import com.ridelink.transport.LinkKind
import com.ridelink.transport.sfu.SfuLink

@Composable
fun RideScreen(session: RideSession, modifier: Modifier) {
    val ctx = LocalContext.current
    val active by session.active.collectAsState()
    val route by session.router.state.collectAsState()
    val peers by session.peers.collectAsState()
    val tx by session.transmitting.collectAsState()
    val level by session.micLevel.collectAsState()
    val muted by session.micMuted.collectAsState()
    val ptt by session.ptt.collectAsState()
    val music by session.music.collectAsState()
    val sfu by session.sfuState.collectAsState()
    val p2p by session.wifiDirectState.collectAsState()
    val cfg = session.config

    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) session.shareFiles(uris)
    }
    val capture = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) RideLinkService.shareCapture(ctx, r.resultCode, r.data!!)
    }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("RIDE LINK", fontSize = 26.sp, fontWeight = FontWeight.Black, color = MaterialTheme.colorScheme.primary)
        Text("Group ${cfg.groupCode} · ${cfg.riderName} · ${if (cfg.mode == AudioRouteMode.INTERCOM) "Intercom mode" else "HiFi push-to-talk"}",
            style = MaterialTheme.typography.bodySmall)

        Section("Helmet") {
            val (color, text) = when (val r = route) {
                is RouteState.VoiceActive -> Good to "${r.helmet.name}\n${deviceTypeLabel(r.output.type)} · mic ${r.input?.let { deviceTypeLabel(it.type) } ?: "?"}"
                is RouteState.MediaOnly -> Good to "${r.helmet.name}\nMusic (A2DP) · mic opens on push-to-talk"
                is RouteState.Connecting -> Warn to "Connecting ${r.helmet?.name ?: "helmet"} (try ${r.attempt + 1})..."
                is RouteState.Lost -> Bad to "Helmet ${r.lastHelmet?.name ?: ""} disconnected - reconnecting automatically"
                RouteState.NoHelmet -> Bad to "No Bluetooth helmet. Pair your intercom in Android Bluetooth settings."
                RouteState.Released -> Color.Gray to "Not riding"
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(14.dp).clip(CircleShape).background(color)); Spacer(Modifier.width(10.dp)); Text(text)
            }
        }

        Section("Links") {
            Text("Nearby (Wi-Fi): ${if (!cfg.useLan) "off" else "${peers.count { it.via == LinkKind.LAN }} rider(s)"}" +
                if (cfg.wifiDirectRole.name != "OFF") " · Wi-Fi Direct ${p2p.phase.name.lowercase()} ${p2p.detail}" else "")
            Text("Internet (SFU): ${if (!cfg.useInternet || cfg.sfuUrl.isBlank()) "off" else sfu.phase.name.lowercase() + if (sfu.phase != SfuLink.Phase.CONNECTED && sfu.detail.isNotBlank()) " (${sfu.detail})" else ""}" +
                " · ${peers.count { it.via == LinkKind.SFU }} rider(s)")
        }

        Spacer(Modifier.height(6.dp))
        Button(
            onClick = { if (active) RideLinkService.stop(ctx) else RideLinkService.start(ctx) },
            colors = ButtonDefaults.buttonColors(containerColor = if (active) Bad else MaterialTheme.colorScheme.primary),
            modifier = Modifier.fillMaxWidth().height(64.dp),
        ) { Text(if (active) "END RIDE" else "START RIDE", fontSize = 20.sp, fontWeight = FontWeight.Bold) }

        if (active) {
            Section("Talk") {
                LevelMeter(level, Modifier.padding(vertical = 8.dp))
                if (cfg.mode == AudioRouteMode.INTERCOM) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(onClick = { session.setMicMuted(!muted) }) { Text(if (muted) "Unmute mic" else "Mute mic") }
                        Spacer(Modifier.width(12.dp))
                        Text(if (muted) "Muted" else if (tx) "TRANSMITTING" else "Voice-activated (VOX)", color = if (tx) Good else Color.Unspecified)
                    }
                } else {
                    Box(
                        Modifier.fillMaxWidth().height(110.dp).clip(MaterialTheme.shapes.large)
                            .background(if (ptt) Good else MaterialTheme.colorScheme.surfaceVariant)
                            .pointerInput(Unit) { detectTapGestures(onPress = { session.setPushToTalk(true); tryAwaitRelease(); session.setPushToTalk(false) }) },
                        contentAlignment = Alignment.Center,
                    ) { Text(if (ptt) "TALKING" else "HOLD TO TALK\n(or helmet play/pause button)", fontWeight = FontWeight.Bold) }
                }
            }

            Section("Riders (${peers.size})") {
                if (peers.isEmpty()) Text("Waiting for riders in group ${cfg.groupCode}...")
                peers.forEach { p ->
                    Row(Modifier.padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(10.dp).clip(CircleShape).background(if (p.speaking) Good else Color.DarkGray))
                        Spacer(Modifier.width(8.dp))
                        Text(p.name + if (p.isMusicHost) "  ♪" else "", Modifier.weight(1f))
                        AssistChip(onClick = {}, label = { Text(if (p.via == LinkKind.LAN) "Wi-Fi" else "Internet") })
                    }
                }
            }

            Section("Shared music") {
                Text(when {
                    music.hosting -> "You are the music host: ${music.title}${if (music.paused) " (paused)" else ""}"
                    music.playing -> "Playing from ${music.hostName ?: "host"}: ${music.title}  · sync RTT ${music.syncRttMs} ms"
                    else -> "No shared music. Voice always has priority over music."
                }, Modifier.padding(vertical = 6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!music.hosting) {
                        OutlinedButton(onClick = { pickFiles.launch(arrayOf("audio/*")) }) { Text("Share files") }
                        OutlinedButton(onClick = {
                            val mpm = ctx.getSystemService(MediaProjectionManager::class.java)
                            capture.launch(mpm.createScreenCaptureIntent())
                        }) { Text("Share phone audio") }
                    } else {
                        OutlinedButton(onClick = { session.pauseSharing(!music.paused) }) { Text(if (music.paused) "Resume" else "Pause") }
                        OutlinedButton(onClick = { session.stopSharing() }) { Text("Stop") }
                    }
                }
            }
        }
    }
}
