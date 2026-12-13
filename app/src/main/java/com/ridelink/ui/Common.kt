package com.ridelink.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

val Good = Color(0xFF2E7D32)
val Warn = Color(0xFFF9A825)
val Bad = Color(0xFFC62828)

@Composable
fun Section(title: String, content: @Composable () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

/** dBFS meter, -60..0 dB. */
@Composable
fun LevelMeter(db: Double, modifier: Modifier = Modifier) {
    val frac = ((db + 60) / 60).coerceIn(0.0, 1.0).toFloat()
    Box(modifier.fillMaxWidth().height(10.dp).clip(RoundedCornerShape(5.dp)).background(Color.DarkGray)) {
        Box(Modifier.fillMaxWidth(frac).height(10.dp).background(if (db > -6) Bad else if (db > -40) Good else Warn))
    }
}
