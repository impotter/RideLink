package com.ridelink.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ridelink.audio.bluetooth.AudioRouteMode
import com.ridelink.compat.CompatibilityTester
import com.ridelink.compat.StepStatus
import com.ridelink.core.RideSession
import kotlinx.coroutines.launch

@Composable
fun CompatibilityTestScreen(session: RideSession, modifier: Modifier) {
    val ctx = LocalContext.current
    val tester = remember { CompatibilityTester(ctx.applicationContext, session.router, session.prefs) }
    val scope = rememberCoroutineScope()
    val steps by tester.steps.collectAsState()
    val prompt by tester.prompt.collectAsState()
    val level by tester.micLevelDb.collectAsState()
    val result by tester.result.collectAsState()
    val helmets by session.router.helmets.collectAsState()
    val riding by session.active.collectAsState()
    var running by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf(session.config.preferredHelmet) }

    Column(modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(12.dp)) {
        Text("Bluetooth compatibility test", style = MaterialTheme.typography.titleLarge)
        Text("Run this before touring with each rider's helmet intercom (Maxto, Zacro or any Bluetooth headset). " +
            "Pair the intercom in Android Bluetooth settings first. RIDE LINK uses it through Android's audio routing " +
            "and never changes the intercom's own intercom-to-intercom pairing.", style = MaterialTheme.typography.bodySmall)

        if (riding) { Text("End the ride to run the test.", color = Warn, modifier = Modifier.padding(8.dp)); return@Column }

        Section("Helmet") {
            if (helmets.isEmpty()) Text("Tap Run to scan connected Bluetooth audio devices.")
            helmets.forEach { h ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = chosen == h.address, onClick = { chosen = h.address })
                    Text("${h.name}  (${if (h.canTalk) "voice" else "no voice"}${if (h.canPlayHifi) " + music" else ""})")
                }
            }
        }

        Row {
            Button(enabled = !running, onClick = {
                running = true
                scope.launch { try { tester.run(chosen) } finally { running = false; chosen = session.router.preferredAddress } }
            }) { Text(if (running) "Testing..." else "Run test") }
            Spacer(Modifier.width(8.dp))
            OutlinedButton(enabled = !running && result != null, onClick = {
                running = true
                scope.launch { try { tester.runReconnectTest() } finally { running = false } }
            }) { Text("Test reconnect") }
        }

        if (running) LevelMeter(level, Modifier.padding(vertical = 8.dp))

        steps.forEach { s ->
            Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                val (sym, col) = when (s.status) {
                    StepStatus.PASS -> "✔" to Good; StepStatus.WARN -> "!" to Warn; StepStatus.FAIL -> "✖" to Bad
                    StepStatus.RUNNING -> "…" to MaterialTheme.colorScheme.primary; StepStatus.SKIPPED -> "–" to Color.Gray
                    StepStatus.PENDING -> "○" to Color.Gray
                }
                Text(sym, color = col, fontWeight = FontWeight.Bold, modifier = Modifier.width(24.dp))
                Column {
                    Text(s.id.title, fontWeight = FontWeight.SemiBold)
                    if (s.detail.isNotBlank()) Text(s.detail, style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        result?.let { r ->
            Section("Result: ${r.name}") {
                Text("Mic ${if (r.micOk) "OK" else "problem"} · Voice speaker ${if (r.speakerOk) "OK" else "problem"} · " +
                    "Music ${when (r.mediaOk) { true -> "OK"; false -> "problem"; null -> "n/a" }}")
                Text("Recommended mode: ${if (r.recommendedMode == AudioRouteMode.INTERCOM) "Intercom (always-on helmet mic, voice-activated)" else "HiFi push-to-talk"}")
                Text("Saved as this phone's helmet. Selected for your next ride.", style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    prompt?.let { p ->
        AlertDialog(onDismissRequest = {}, title = { Text("Helmet check") }, text = { Text(p.text) },
            confirmButton = { TextButton({ tester.answer(true) }) { Text(p.yes) } },
            dismissButton = { TextButton({ tester.answer(false) }) { Text(p.no) } })
    }
}
