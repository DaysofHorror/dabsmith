package com.bedroomcode.dabsmith.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.bedroomcode.dabsmith.core.Level

val Ink = Color(0xFF0E1116)
val Panel = Color(0xFF181D25)
val Accent = Color(0xFF4FC3F7)

fun levelColor(l: Level): Color = when (l) {
    Level.STRONG -> Color(0xFF2ECC71)
    Level.GOOD -> Color(0xFFA6E05A)
    Level.PATCHY -> Color(0xFFF5A623)
    Level.NONE -> Color(0xFFE5534B)
}

fun levelArgb(l: Level, alpha: Int): Int {
    val c = when (l) {
        Level.STRONG -> 0x2ECC71
        Level.GOOD -> 0xA6E05A
        Level.PATCHY -> 0xF5A623
        Level.NONE -> 0xE5534B
    }
    return (alpha shl 24) or c
}

@Composable
fun DabTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = Accent, background = Ink, surface = Ink,
            surfaceVariant = Panel, surfaceContainer = Panel,
            onPrimary = Color.Black,
        ),
        content = content,
    )
}

/** Four-bar signal meter. */
@Composable
fun SignalBars(level: Level, modifier: Modifier = Modifier, height: Int = 22) {
    val filled = when (level) { Level.STRONG -> 4; Level.GOOD -> 3; Level.PATCHY -> 2; Level.NONE -> 0 }
    val col = levelColor(level)
    Row(modifier.height(height.dp), verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 1..4) {
            Box(
                Modifier.width((height / 3.5).dp).fillMaxHeight(i / 4f).clip(RoundedCornerShape(2.dp))
                    .background(if (i <= filled) col else Color(0xFF3A414D))
            )
        }
    }
}
