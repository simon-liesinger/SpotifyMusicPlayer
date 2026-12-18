package com.musicdownloader.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.musicdownloader.app.engine.Engine
import java.text.DateFormat
import java.util.Date

@Composable
fun SettingsScreen(engine: Engine) {
    val lib = engine.library
    // best-fitting song per mood doesn't change unless the library does
    val best = remember(lib) { lib.moods.associate { it.index to lib.bestFor(it.index) } }
    val w = engine.weights
    LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(16.dp)) {
        item { Header("How the next song is chosen") }
        item { WeightSlider("Reach emotion", "drift slowly", "get there fast", w.mood) { engine.updateWeights(w.copy(mood = it)) } }
        item { WeightSlider("Favourites", "rarely", "a lot", w.favourites) { engine.updateWeights(w.copy(favourites = it)) } }
        item { WeightSlider("Repeats", "rare", "often", w.repeats) { engine.updateWeights(w.copy(repeats = it)) } }
        item { WeightSlider("Similarity", "don't care", "stick close", w.similarity) { engine.updateWeights(w.copy(similarity = it)) } }
        item { WeightSlider("Transition", "whole song", "how it ends → starts", w.transition) { engine.updateWeights(w.copy(transition = it)) } }
        item { WeightSlider("Randomness", "always the best", "pure random", w.randomness, middle = "by score") { engine.updateWeights(w.copy(randomness = it)) } }
        item { Text("The last 6 songs are never repeated, whatever the Repeats setting.", style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 16.dp)) }

        item { Header("Moods on the dashboard") }
        items(lib.moods.sortedBy { it.angle }, key = { it.name }) { m ->
            val on = m.name in engine.dashboardMoods
            Row(Modifier.fillMaxWidth().clickable { engine.toggleDashboardMood(m.name) }.padding(vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(Color(m.color).copy(alpha = if (on) 0.9f else 0.3f)),
                    contentAlignment = Alignment.Center) { Text(m.emoji, fontSize = 20.sp) }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(m.name, fontWeight = FontWeight.SemiBold)
                    best[m.index]?.let { s ->
                        Text(listOf(s.title, s.artist).filter { it.isNotBlank() }.joinToString(" — "),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                Checkbox(on, { engine.toggleDashboardMood(m.name) })
            }
        }
        item {
            Text("Library: ${lib.songs.size} songs, built ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(lib.version * 1000))}" +
                    if (lib.missing > 0) "\n${lib.missing} songs in the library aren't on the phone yet — run `musiclib push`." else "",
                style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 16.dp))
        }
    }
}

@Composable
private fun Header(t: String) = Text(t, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
    modifier = Modifier.padding(vertical = 8.dp))

@Composable
private fun WeightSlider(title: String, low: String, high: String, value: Float, middle: String? = null, onChange: (Float) -> Unit) {
    var v by remember(value) { mutableFloatStateOf(value) }
    Column(Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
        Text(title)
        Slider(v, { v = it }, onValueChangeFinished = { onChange(v) })
        Row(Modifier.fillMaxWidth()) {
            Text(low, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            middle?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center) }
            Text(high, textAlign = androidx.compose.ui.text.style.TextAlign.End, modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

