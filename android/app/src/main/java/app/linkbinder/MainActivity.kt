package app.linkbinder

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Home
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import app.linkbinder.ui.BuildScreen
import app.linkbinder.ui.Border
import app.linkbinder.ui.HistoryScreen
import app.linkbinder.ui.Ink
import app.linkbinder.ui.LinkBinderTheme
import app.linkbinder.ui.Muted
import app.linkbinder.ui.OptionsScreen
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) handleShare(intent)
        setContent {
            LinkBinderTheme {
                // Keep the screen awake while a long extraction runs.
                DisposableEffect(vm.running) {
                    if (vm.running) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    onDispose { }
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
        val urls = Regex("https?://\\S+").findAll(text).map { it.value.trimEnd(')', ']', '.', ',', '"', '\'') }.toList()
        Toast.makeText(this, vm.addLinks(urls.joinToString("\n").ifEmpty { text }), Toast.LENGTH_SHORT).show()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun App(vm: MainViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val snack = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val notify: (String) -> Unit = { msg -> scope.launch { snack.showSnackbar(msg) } }
    val tabs = listOf(Triple("Build", Icons.Filled.Home, 0), Triple("PDF options", Icons.Filled.Edit, 1),
        Triple("History", Icons.Filled.DateRange, 2))

    Scaffold(
        containerColor = Color.White,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text("LinkBinder", fontWeight = FontWeight.SemiBold, color = Ink)
                            Text("Web links → one clean PDF · on this phone", fontSize = 12.sp, color = Muted)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.White),
                )
                HorizontalDivider(color = Border)
            }
        },
        bottomBar = {
            NavigationBar(containerColor = Color.White) {
                tabs.forEach { (label, icon, index) ->
                    NavigationBarItem(
                        selected = tab == index, onClick = { tab = index },
                        icon = { Icon(icon, contentDescription = label) },
                        label = { Text(if (index == 2 && vm.history.isNotEmpty()) "$label (${vm.history.size})" else label) },
                        colors = NavigationBarItemDefaults.colors(selectedIconColor = Ink, selectedTextColor = Ink,
                            indicatorColor = Color(0xFFEEF0F3), unselectedIconColor = Muted, unselectedTextColor = Muted),
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                0 -> BuildScreen(vm, notify)
                1 -> OptionsScreen(vm)
                else -> HistoryScreen(vm, notify)
            }
        }
    }
}
