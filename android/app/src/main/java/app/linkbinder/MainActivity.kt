package app.linkbinder

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.TextButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.linkbinder.ui.BuildScreen
import app.linkbinder.ui.Accent
import app.linkbinder.ui.AccentMuted
import app.linkbinder.ui.AntMark
import app.linkbinder.ui.CanvasBg
import app.linkbinder.ui.GuideDialog
import app.linkbinder.ui.RecipesScreen
import app.linkbinder.ui.Hairline
import app.linkbinder.ui.HistoryScreen
import app.linkbinder.ui.Ink
import app.linkbinder.ui.LinkBinderTheme
import app.linkbinder.ui.Muted
import app.linkbinder.ui.OptionsScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by lazy { MainViewModel.get(application) }
    private var askedNotifications = false
    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            LinkBinderTheme {
                // The progress notification needs permission on Android 13+; ask the first time a build starts.
                LaunchedEffect(vm.running) {
                    if (vm.running && !askedNotifications && Build.VERSION.SDK_INT >= 33 &&
                        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                        askedNotifications = true
                        notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                }
                App(vm)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShare(intent)
    }

    /** "Share" a page from the browser to LinkBinder: its link is added to the queue. */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("text/") != true) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
        Toast.makeText(this, vm.addLinks(text).replace("Added", "Added to LinkBinder queue:"), Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    // Back from another tab returns to Build first, instead of closing the app.
    BackHandler(enabled = tab != 0) { tab = 0 }
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notify: (String) -> Unit = { msg -> scope.launch { snack.showSnackbar(msg) } }
    val tabs = listOf(Triple("Build", Icons.Filled.Home, 0), Triple("Format", Icons.Filled.Edit, 1),
        Triple("History", Icons.Filled.DateRange, 2), Triple("Recipes", Icons.Filled.Star, 3))
    var guide by rememberSaveable { mutableStateOf(false) }

    Scaffold(
        containerColor = CanvasBg,
        topBar = {
            TopAppBar(
                title = {
                    if (tab == 0) Row(verticalAlignment = Alignment.CenterVertically) {
                        AntMark(22)
                        Text("LinkBinder", fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, color = Ink,
                            modifier = Modifier.padding(start = 8.dp))
                    } else Text(tabs[tab].first, fontWeight = FontWeight.SemiBold, color = Ink)
                },
                actions = {
                    if (tab == 1) TextButton(onClick = { vm.showPreview = true }) { Text("Preview", color = Accent) }
                    // The guide (what the app can do, troubleshooting) is one tap away on every tab.
                    IconButton(onClick = { guide = true }) { Icon(Icons.Filled.Info, contentDescription = "Guide", tint = Muted) }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = CanvasBg),
            )
        },
        bottomBar = {
            Column {
                HorizontalDivider(color = Hairline, thickness = 0.5.dp)
                NavigationBar(containerColor = Color.White) {
                    tabs.forEach { (label, icon, index) ->
                        NavigationBarItem(
                            selected = tab == index, onClick = { tab = index },
                            icon = { Icon(icon, contentDescription = label) },
                            label = { Text(if (index == 2 && vm.history.isNotEmpty()) "$label (${vm.history.size})" else label) },
                            colors = NavigationBarItemDefaults.colors(selectedIconColor = Accent, selectedTextColor = Ink,
                                indicatorColor = AccentMuted, unselectedIconColor = Muted, unselectedTextColor = Muted),
                        )
                    }
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> BuildScreen(vm, notify)
                1 -> OptionsScreen(vm, notify)
                2 -> HistoryScreen(vm, notify)
                else -> RecipesScreen(vm, notify, openBuild = { tab = 0 })
            }
        }
    }
    if (guide) GuideDialog(onClose = { guide = false })
}
