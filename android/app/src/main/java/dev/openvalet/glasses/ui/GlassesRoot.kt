package dev.openvalet.glasses.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/** Things only the Activity can do (launchers, DAT registration). */
interface ActivityActions {
    fun requestPermissions()
    fun requestGlassesCamera()
    fun requestBatteryExemption()
    fun openSamsungBattery()
    fun registerGlasses()
    fun unregisterGlasses()
}

private val GlassesDark: ColorScheme = darkColorScheme(
    primary = Color(0xFF7FD1C7),
    onPrimary = Color(0xFF00201C),
    secondary = Color(0xFFB0CCC7),
    background = Color(0xFF101418),
    surface = Color(0xFF161B20),
)

private val GlassesLight: ColorScheme = lightColorScheme(
    primary = Color(0xFF006A62),
    secondary = Color(0xFF4A635F),
)

@Composable
fun GlassesTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) GlassesDark else GlassesLight, content = content)
}

@Composable
fun GlassesRoot(vm: MainViewModel, actions: ActivityActions) {
    val screen by vm.screen.collectAsStateWithLifecycle()
    val ui by vm.ui.collectAsStateWithLifecycle()
    val pair by vm.pair.collectAsStateWithLifecycle()
    GlassesTheme {
        BackHandler(enabled = screen != Screen.Home) { vm.go(Screen.Home) }
        when (screen) {
            Screen.Onboarding -> OnboardingScreen(ui, vm, actions)
            Screen.Home -> HomeScreen(ui, vm)
            Screen.Pair -> PairScreen(pair, vm)
            Screen.Settings -> SettingsScreen(ui, vm, actions)
            Screen.Diagnostics -> DiagnosticsScreen(ui, vm)
        }
    }
}
