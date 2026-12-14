package com.karaokecast.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.LibraryMusic
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.framework.CastButtonFactory
import com.karaokecast.download.Downloads
import com.karaokecast.player.Karaoke

class MainActivity : AppCompatActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) handleIntent(intent)
        setContent { KaraokeTheme { MainScreen(vm) } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND) {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let {
                vm.tab.value = Tab.FIND
                vm.submit(it)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val tab by vm.tab.collectAsState()
    val player by Karaoke.state.collectAsState()
    val active by Downloads.active.collectAsState()
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(Unit) { vm.messages.collect { snack.showSnackbar(it) } }

    val notifPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("KaraokeCast") },
                actions = { CastButton() },
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(tab == Tab.SING, { vm.tab.value = Tab.SING },
                    icon = { Icon(Icons.Default.Mic, null) }, label = { Text("Sing") })
                NavigationBarItem(tab == Tab.FIND, { vm.tab.value = Tab.FIND },
                    icon = { Icon(Icons.Default.Search, null) }, label = { Text("Find") })
                NavigationBarItem(tab == Tab.QUEUE, { vm.tab.value = Tab.QUEUE },
                    icon = {
                        BadgedBox(badge = { if (player.queue.isNotEmpty()) Badge { Text("${player.queue.size}") } }) {
                            Icon(Icons.AutoMirrored.Filled.QueueMusic, null)
                        }
                    }, label = { Text("Queue") })
                NavigationBarItem(tab == Tab.LIBRARY, { vm.tab.value = Tab.LIBRARY },
                    icon = {
                        BadgedBox(badge = { if (active.isNotEmpty()) Badge { Text("${active.size}") } }) {
                            Icon(Icons.Default.LibraryMusic, null)
                        }
                    }, label = { Text("Library") })
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { pad ->
        Box(Modifier.padding(pad)) {
            when (tab) {
                Tab.SING -> SingScreen(vm)
                Tab.FIND -> FindScreen(vm)
                Tab.QUEUE -> QueueScreen(vm)
                Tab.LIBRARY -> LibraryScreen(vm)
            }
        }
    }
    DownloadDialogs(vm)
    PerformanceSetup()
}

@Composable
private fun CastButton() {
    AndroidView(
        factory = { ctx ->
            MediaRouteButton(ctx).also { runCatching { CastButtonFactory.setUpMediaRouteButton(ctx, it) } }
        },
        modifier = Modifier.size(48.dp),
    )
}
