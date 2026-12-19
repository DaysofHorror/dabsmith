package com.bedroomcode.dabsmith.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.bedroomcode.dabsmith.location.AppGraph
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration

class MainActivity : ComponentActivity() {

    private val hasLocation = mutableStateOf(false)
    private var acquired = false

    private val askLocation = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasLocation.value = checkLocation()
        if (hasLocation.value && !acquired) { AppGraph.location.acquire(); acquired = true }
    }
    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun checkLocation() = ContextCompat.checkSelfPermission(
        this, Manifest.permission.ACCESS_FINE_LOCATION
    ) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppGraph.init(this)
        Configuration.getInstance().apply {
            load(applicationContext, getSharedPreferences("osmdroid", MODE_PRIVATE))
            userAgentValue = packageName
            // Keep map tiles in the app's own storage (shared storage is blocked on modern Android).
            osmdroidBasePath = java.io.File(filesDir, "osmdroid").apply { mkdirs() }
            osmdroidTileCache = java.io.File(cacheDir, "osmdroid-tiles").apply { mkdirs() }
        }
        enableEdgeToEdge()
        hasLocation.value = checkLocation()
        if (!hasLocation.value) requestLocation()

        lifecycleScope.launch {
            AppGraph.settings.keepScreenOn.collect { on ->
                if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }

        setContent {
            DabTheme {
                var tab by rememberSaveable { mutableIntStateOf(0) }
                var crash by remember { mutableStateOf(readCrash()) }
                crash?.let { report ->
                    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
                    AlertDialog(
                        onDismissRequest = {},
                        title = { Text("Dabsmith crashed last time") },
                        text = {
                            androidx.compose.foundation.layout.Column(
                                Modifier.verticalScroll(rememberScrollState())
                            ) {
                                Text("Copy this report and paste it to Claude so it can be fixed.")
                                Text(report, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                clipboard.setText(androidx.compose.ui.text.AnnotatedString(report))
                            }) { Text("Copy report") }
                        },
                        dismissButton = {
                            TextButton(onClick = { clearCrash(); crash = null }) { Text("Close") }
                        },
                    )
                }
                Scaffold(
                    bottomBar = {
                        NavigationBar {
                            listOf(
                                "Now" to Icons.Filled.Home,
                                "Map" to Icons.Filled.Place,
                                "Log" to Icons.AutoMirrored.Filled.List,
                                "Settings" to Icons.Filled.Settings,
                            ).forEachIndexed { i, (label, icon) ->
                                NavigationBarItem(
                                    selected = tab == i, onClick = { tab = i },
                                    icon = { Icon(icon, label) }, label = { Text(label) },
                                )
                            }
                        }
                    }
                ) { pad ->
                    val mod = Modifier.padding(pad)
                    when (tab) {
                        0 -> NowScreen(mod, hasLocation.value, ::requestLocation, ::requestNotifications)
                        1 -> MapScreen(mod)
                        2 -> LogScreen(mod)
                        else -> SettingsScreen(mod)
                    }
                }
            }
        }
    }

    private fun crashFile() = java.io.File(filesDir, com.bedroomcode.dabsmith.DabsmithApp.CRASH_FILE)
    private fun readCrash(): String? = crashFile().takeIf { it.exists() }?.readText()
    private fun clearCrash() { crashFile().delete() }

    private fun requestLocation() = askLocation.launch(
        arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)
    )

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onStart() {
        super.onStart()
        if (checkLocation() && !acquired) { AppGraph.location.acquire(); acquired = true }
    }

    override fun onStop() {
        if (acquired) { AppGraph.location.release(); acquired = false }
        super.onStop()
    }
}
