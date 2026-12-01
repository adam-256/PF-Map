package com.pfmap.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import com.pfmap.app.companion.CompanionScreen
import com.pfmap.app.companion.CompanionViewModel
import com.pfmap.app.ui.MainScreen
import com.pfmap.app.ui.MapViewModel
import com.pfmap.app.ui.trip.TripScreen
import com.pfmap.app.ui.trip.TripViewModel

class MainActivity : ComponentActivity() {
    private val vm: MapViewModel by viewModels()
    private val tripVm: TripViewModel by viewModels()
    private val companionVm: CompanionViewModel by viewModels()
    private val requested = androidx.compose.runtime.mutableStateOf<String?>(null)

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        intent.getStringExtra("screen")?.let { requested.value = it }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        setContent {
            AppTheme {
                // The app reopens on whichever screen was used last.
                var screen by rememberSaveable { mutableStateOf(intent?.getStringExtra("screen") ?: prefs.getString("screen", "map") ?: "map") }
                fun go(to: String) { screen = to; prefs.edit().putString("screen", to).apply() }
                // A tapped check-in notification opens the companion.
                requested.value?.let { go(it); requested.value = null }
                when (screen) {
                    "trip" -> TripScreen(tripVm, onBack = { go("map") })
                    "companion" -> CompanionScreen(companionVm, onBack = { go("map") })
                    else -> MainScreen(vm, onOpenTrip = { go("trip") }, onOpenCompanion = { go("companion") })
                }
            }
        }
    }
}

private val Light = lightColorScheme(
    primary = Color(0xFF6A2C91),
    onPrimary = Color.White,
    primaryContainer = Color(0xFFEBDCFF),
    onPrimaryContainer = Color(0xFF2A0B44),
    secondary = Color(0xFF8A6D00),
    secondaryContainer = Color(0xFFFFE08A),
    surface = Color(0xFFFFFBFF),
)
private val Dark = darkColorScheme(
    primary = Color(0xFFD7B8FF),
    onPrimary = Color(0xFF3E1260),
    primaryContainer = Color(0xFF55207A),
    onPrimaryContainer = Color(0xFFEBDCFF),
    secondary = Color(0xFFFFD23F),
)

@Composable
fun AppTheme(content: @Composable () -> Unit) =
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light, content = content)
