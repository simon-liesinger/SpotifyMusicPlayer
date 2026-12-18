package com.musicdownloader.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.musicdownloader.app.data.Mood
import com.musicdownloader.app.engine.Engine
import kotlinx.coroutines.delay
import kotlin.math.cos
import kotlin.math.sin

@Composable
fun DashboardScreen(engine: Engine) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        NowPlaying(engine)
        Spacer(Modifier.height(12.dp))
        MoodWheel(engine)
        Spacer(Modifier.height(8.dp))
        UpNext(engine)
    }
}

@Composable
private fun NowPlaying(engine: Engine) {
    val song = engine.current
    var pos by remember { mutableFloatStateOf(0f) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(song, dragging) {
        while (!dragging) {
            val d = engine.player.duration
            pos = if (d > 0) engine.player.currentPosition.toFloat() / d else 0f
            delay(500)
        }
    }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(song?.title ?: "No songs", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
            maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        Text(song?.artist.orEmpty(), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        song?.let { s ->
            // the song's two strongest moods among those on the dashboard
            val lib = engine.library
            val top = lib.moods.filter { it.name in engine.dashboardMoods }.sortedByDescending { s.mood[it.index] }.take(2)
            Text(top.joinToString("  ") { "${it.emoji} ${it.name}" } + if (s.id in engine.favourites) "  ♥" else "",
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(value = pos, onValueChange = { dragging = true; pos = it },
            onValueChangeFinished = { engine.player.seekTo((pos * engine.player.duration).toLong()); dragging = false })
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(20.dp)) {
            IconButton({ engine.previous() }) { Icon(Icons.Default.SkipPrevious, "Previous", Modifier.size(32.dp)) }
            FilledIconButton({ engine.togglePlay() }, Modifier.size(60.dp)) {
                Icon(if (engine.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/pause", Modifier.size(34.dp))
            }
            IconButton({ engine.next() }) { Icon(Icons.Default.SkipNext, "Next", Modifier.size(32.dp)) }
        }
    }
}

/**
 * Enabled moods round a circle, in the order of their embedding angle (similar moods adjacent),
 * evenly spaced. Tap = head towards; double tap = jump there now; centre = no bias.
 */
@Composable
private fun MoodWheel(engine: Engine) {
    val moods = engine.library.moods.filter { it.name in engine.dashboardMoods }.sortedBy { it.angle }
    BoxWithConstraints(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
        val size = maxWidth
        val bubble = (size * 0.19f).coerceAtMost(72.dp)
        val radius = size / 2 - bubble / 2 - 4.dp
        moods.forEachIndexed { i, m ->
            val a = Math.toRadians(-90.0 + 360.0 * i / moods.size)
            MoodBubble(m, selected = engine.moodTarget == m.index && engine.softTargets.isEmpty(), size = bubble,
                modifier = Modifier.offset(radius * cos(a).toFloat(), radius * sin(a).toFloat()),
                onTap = { engine.setMood(m.index) }, onDoubleTap = { engine.jumpTo(m.index) })
        }
        Centre(engine, size * 0.36f)
    }
}

@Composable
private fun MoodBubble(m: Mood, selected: Boolean, size: androidx.compose.ui.unit.Dp, modifier: Modifier,
                       onTap: () -> Unit, onDoubleTap: () -> Unit) {
    val c = Color(m.color)
    Column(modifier.width(size + 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(size).scale(if (selected) 1.12f else 1f).clip(CircleShape)
            .background(c.copy(alpha = if (selected) 0.95f else 0.45f))
            .then(if (selected) Modifier.border(3.dp, Color.White, CircleShape) else Modifier)
            .pointerInput(m.index) { detectTapGestures(onTap = { onTap() }, onDoubleTap = { onDoubleTap() }) },
            contentAlignment = Alignment.Center) {
            Text(m.emoji, fontSize = (size.value * 0.45f).sp)
        }
        Text(m.name, fontSize = 10.sp, maxLines = 1, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun Centre(engine: Engine, size: androidx.compose.ui.unit.Dp) {
    val soft = engine.softTargets.firstOrNull()
    val mood = engine.moodTarget?.let { engine.library.moods[it] }
    Box(Modifier.size(size).clip(CircleShape)
        .background(mood?.let { Color(it.color).copy(alpha = 0.25f) } ?: MaterialTheme.colorScheme.surfaceVariant)
        .pointerInput(Unit) { detectTapGestures(onTap = { engine.clearBias() }) },
        contentAlignment = Alignment.Center) {
        when {
            soft != null -> Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(10.dp)) {
                Text("heading to", fontSize = 10.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(soft.title, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
            }
            mood != null -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(mood.emoji, fontSize = 34.sp)
                Text(mood.name, fontSize = 11.sp)
            }
            else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("〰️", fontSize = 30.sp)
                Text("wander", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun UpNext(engine: Engine) {
    if (engine.queue.isEmpty() && engine.softTargets.isEmpty()) {
        Text("tap a mood to drift there · double-tap to jump · centre to wander",
            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        return
    }
    Column(Modifier.fillMaxWidth()) {
        engine.queue.toList().forEachIndexed { i, s ->
            QueueRow(if (i == 0) "Next" else "Then", s.title) { engine.unqueue(s) }
        }
        engine.softTargets.toList().forEachIndexed { i, s ->
            QueueRow(if (i == 0) "Heading to" else "Then towards", s.title) { engine.unsoftQueue(s) }
        }
    }
}

@Composable
private fun QueueRow(label: String, title: String, onRemove: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, modifier = Modifier.width(96.dp))
        Text(title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        IconButton(onRemove, Modifier.size(32.dp)) { Icon(Icons.Default.Close, "Remove", Modifier.size(18.dp)) }
    }
}
