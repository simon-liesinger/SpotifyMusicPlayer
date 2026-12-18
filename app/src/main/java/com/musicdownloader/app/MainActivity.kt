package com.musicdownloader.app

import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Spa
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import com.musicdownloader.app.player.MusicPlayerService
import com.musicdownloader.app.ui.DashboardScreen
import com.musicdownloader.app.ui.PlaylistsScreen
import com.musicdownloader.app.ui.SettingsScreen
import com.musicdownloader.app.ui.theme.SpotifyMusicPlayerTheme
import org.woheller69.freeDroidWarn.FreeDroidWarn

class MainActivity : ComponentActivity() {
    private var controller: ListenableFuture<MediaController>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        FreeDroidWarn.showWarningOnUpgrade(this, BuildConfig.VERSION_CODE)
        enableEdgeToEdge()
        requestBatteryOptimizationExemption()
        val engine = (application as MusicApp).engine
        setContent {
            SpotifyMusicPlayerTheme(darkTheme = true) {
                var tab by rememberSaveable { mutableIntStateOf(1) } // open on the dashboard
                Scaffold(bottomBar = {
                    NavigationBar {
                        NavigationBarItem(tab == 0, { tab = 0 }, { Icon(Icons.AutoMirrored.Filled.QueueMusic, null) }, label = { Text("Playlists") })
                        NavigationBarItem(tab == 1, { tab = 1 }, { Icon(Icons.Default.Spa, null) }, label = { Text("Dashboard") })
                        NavigationBarItem(tab == 2, { tab = 2 }, { Icon(Icons.Default.Settings, null) }, label = { Text("Settings") })
                    }
                }) { pad ->
                    Box(Modifier.fillMaxSize().padding(pad)) {
                        when (tab) {
                            0 -> PlaylistsScreen(engine)
                            1 -> DashboardScreen(engine)
                            else -> SettingsScreen(engine)
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as MusicApp).engine.reloadIfChanged()
        // Connecting a controller starts the session service, which runs the playback notification.
        controller = MediaController.Builder(this, SessionToken(this, ComponentName(this, MusicPlayerService::class.java))).buildAsync()
    }

    override fun onStop() {
        controller?.let { MediaController.releaseFuture(it) }
        controller = null
        super.onStop()
    }

    private fun requestBatteryOptimizationExemption() {
        val pm = getSystemService(PowerManager::class.java)
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).setData(Uri.parse("package:$packageName")))
        }
    }
}
