package com.musicdownloader.app.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.NearMe
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.musicdownloader.app.data.ALL_ID
import com.musicdownloader.app.data.Playlist
import com.musicdownloader.app.data.Song
import com.musicdownloader.app.engine.Engine
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun PlaylistsScreen(engine: Engine) {
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val p = editing?.let { id -> engine.playlists.find { it.id == id } }
    if (p != null) {
        BackHandler { editing = null }
        PlaylistEditor(engine, p) { editing = null }
        return
    }
    var creating by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Playlists", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
                Text("tap: on/off · hold: default ★ · swipe: edit", style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton({ creating = true }) { Icon(Icons.Default.Add, "New playlist") }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(engine.playlists.toList(), key = { it.id }) { pl ->
                PlaylistRow(engine, pl, engine.revision) { editing = pl.id }
            }
        }
    }
    if (creating) NameDialog("New playlist", "") { name -> creating = false; name?.let { engine.createPlaylist(it) } }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlaylistRow(engine: Engine, p: Playlist, @Suppress("UNUSED_PARAMETER") revision: Int, onEdit: () -> Unit) {
    val on = p.id in engine.enabled
    val offset = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val threshold = with(LocalDensity.current) { 96.dp.toPx() }
    Box(Modifier.fillMaxWidth()) {
        // hint revealed under the row while swiping
        Row(Modifier.matchParentSize().padding(horizontal = 20.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween) {
            Icon(Icons.Default.Edit, null, tint = MaterialTheme.colorScheme.primary)
            Icon(Icons.Default.Edit, null, tint = MaterialTheme.colorScheme.primary)
        }
        Surface(
            shape = RoundedCornerShape(12.dp),
            color = if (on) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.fillMaxWidth()
                .offset { IntOffset(offset.value.roundToInt(), 0) }
                .pointerInput(p.id) {
                    detectHorizontalDragGestures(
                        onDragEnd = {
                            val fire = abs(offset.value) > threshold
                            scope.launch { offset.animateTo(0f) }
                            if (fire) onEdit()
                        },
                        onDragCancel = { scope.launch { offset.animateTo(0f) } },
                    ) { change, dx -> change.consume(); scope.launch { offset.snapTo(offset.value + dx) } }
                }
                .combinedClickable(onClick = { engine.toggleEnabled(p) }, onLongClick = { engine.toggleDefault(p) }),
        ) {
            Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (on) Icons.Default.CheckCircle else Icons.Default.RadioButtonUnchecked, null,
                    tint = if (on) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("${engine.songsOf(p).size} songs", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(if (p.isDefault) Icons.Default.Star else Icons.Default.StarBorder, if (p.isDefault) "Default" else null,
                    tint = if (p.isDefault) Color_Gold else MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private val Color_Gold = androidx.compose.ui.graphics.Color(0xFFFFC107)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PlaylistEditor(engine: Engine, p: Playlist, onBack: () -> Unit) {
    @Suppress("UNUSED_VARIABLE") val rev = engine.revision // recompose when contents change
    val selected = remember(p.id) { mutableStateListOf<Song>() } // in selection order
    var query by rememberSaveable { mutableStateOf("") }
    var renaming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var addingTo by remember { mutableStateOf(false) }
    val isAll = p.id == ALL_ID
    val songs = engine.songsOf(p).filter {
        query.isBlank() || it.title.contains(query, true) || it.artist.contains(query, true)
    }
    if (selected.isNotEmpty()) BackHandler { selected.clear() }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text(p.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f).then(if (isAll) Modifier else Modifier.clickable { renaming = true }),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (!isAll) IconButton({ deleting = true }) { Icon(Icons.Default.Delete, "Delete playlist") }
        }
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            placeholder = { Text("Search") }, leadingIcon = { Icon(Icons.Default.Search, null) }, singleLine = true)
        LazyColumn(Modifier.weight(1f)) {
            items(songs, key = { it.id }) { s ->
                val order = selected.indexOf(s)
                Row(Modifier.fillMaxWidth()
                    .background(if (order >= 0) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                    .combinedClickable(
                        onClick = { if (selected.isNotEmpty()) { if (order >= 0) selected.remove(s) else selected += s } else engine.playNow(s) },
                        onLongClick = { if (order < 0) selected += s },
                    ).padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.width(28.dp)) {
                        when {
                            order >= 0 -> Text("${order + 1}", color = MaterialTheme.colorScheme.onPrimaryContainer, fontWeight = FontWeight.Bold)
                            engine.current?.id == s.id -> Icon(Icons.Default.GraphicEq, "Playing", tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (s.artist.isNotBlank()) Text(s.artist, style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (s.id in engine.favourites) Icon(Icons.Default.Favorite, "Favourite", tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(18.dp))
                }
            }
        }
        if (selected.isNotEmpty()) {
            HorizontalDivider()
            Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically) {
                Action(Icons.Default.Close, "${selected.size}") { selected.clear() }
                Action(Icons.Default.Favorite, "Favourite") { engine.toggleFavourite(selected.toList()); selected.clear() }
                Action(Icons.AutoMirrored.Filled.QueueMusic, "Queue") { engine.enqueue(selected.toList()); selected.clear() }
                Action(Icons.Default.NearMe, "Soft queue") { engine.softQueue(selected.toList()); selected.clear() }
                Action(Icons.AutoMirrored.Filled.PlaylistAdd, "Add to…") { addingTo = true }
                if (!isAll) Action(Icons.Default.Delete, "Remove") { engine.removeFrom(p, selected.toList()); selected.clear() }
            }
        }
    }

    if (renaming) NameDialog("Rename playlist", p.name) { n -> renaming = false; n?.let { engine.renamePlaylist(p, it) } }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false },
        title = { Text("Delete “${p.name}”?") }, text = { Text("The songs stay in All.") },
        confirmButton = { TextButton({ deleting = false; engine.deletePlaylist(p); onBack() }) { Text("Delete") } },
        dismissButton = { TextButton({ deleting = false }) { Text("Cancel") } })
    if (addingTo) {
        var naming by remember { mutableStateOf(false) }
        if (naming) NameDialog("New playlist", "") { n ->
            naming = false; addingTo = false
            n?.let { engine.addTo(engine.createPlaylist(it), selected.toList()); selected.clear() }
        } else AlertDialog(onDismissRequest = { addingTo = false }, title = { Text("Add ${selected.size} to…") },
            text = {
                LazyColumn {
                    items(engine.playlists.filter { it.id != ALL_ID && it.id != p.id }, key = { it.id }) { t ->
                        Text(t.name, Modifier.fillMaxWidth().clickable {
                            engine.addTo(t, selected.toList()); selected.clear(); addingTo = false
                        }.padding(vertical = 12.dp), fontSize = 16.sp)
                    }
                    item { Text("+ New playlist…", Modifier.fillMaxWidth().clickable { naming = true }.padding(vertical = 12.dp),
                        color = MaterialTheme.colorScheme.primary, fontSize = 16.sp) }
                }
            },
            confirmButton = {}, dismissButton = { TextButton({ addingTo = false }) { Text("Cancel") } })
    }
}

@Composable
private fun Action(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(Modifier.clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(icon, label)
        Text(label, fontSize = 10.sp)
    }
}

@Composable
fun NameDialog(title: String, initial: String, onDone: (String?) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(onDismissRequest = { onDone(null) }, title = { Text(title) },
        text = { OutlinedTextField(text, { text = it }, singleLine = true) },
        confirmButton = { TextButton({ onDone(text.trim().ifEmpty { null }) }) { Text("OK") } },
        dismissButton = { TextButton({ onDone(null) }) { Text("Cancel") } })
}
