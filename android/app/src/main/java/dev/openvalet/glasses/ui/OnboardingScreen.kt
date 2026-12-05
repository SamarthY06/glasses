package dev.openvalet.glasses.ui

import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import dev.openvalet.glasses.glasses.GlassesPermissionState
import dev.openvalet.glasses.glasses.RegistrationStatus
import dev.openvalet.glasses.ui.components.ChecklistRow
import dev.openvalet.glasses.ui.components.ScreenFrame

@Composable
fun OnboardingScreen(ui: UiState, vm: MainViewModel, actions: ActivityActions) {
    LaunchedEffect(Unit) { vm.refreshChecks() }
    val c = ui.checks
    val registered = ui.registration == RegistrationStatus.REGISTERED
    ScreenFrame("Set up Glasses", onBack = { vm.go(Screen.Home) }) {
        ChecklistRow(
            "Permissions",
            if (c.missingPermissions.isEmpty()) "Microphone, Bluetooth, camera and notifications granted"
            else "Missing: " + c.missingPermissions.joinToString { it.substringAfterLast('.').lowercase() },
            done = c.missingPermissions.isEmpty(),
            action = "Grant",
            onAction = actions::requestPermissions,
        )
        ChecklistRow(
            "Meta AI app in Developer Mode",
            "In the Meta AI app: Settings → your glasses → Developer Mode on. Glasses uses application ID 0.",
            done = registered,
        )
        ChecklistRow(
            "Connect the glasses to Glasses",
            when (ui.registration) {
                RegistrationStatus.SDK_UNAVAILABLE -> "The Meta Wearables SDK is not available on this phone"
                RegistrationStatus.REGISTERING -> "Finish the steps in the Meta AI app"
                RegistrationStatus.REGISTERED -> "Registered"
                else -> "Opens the Meta AI app to allow Glasses"
            },
            done = registered,
            action = "Register",
            onAction = actions::registerGlasses,
        )
        ChecklistRow(
            "Glasses camera access",
            "Lets Glasses take one photo per question from the glasses",
            done = c.glassesCamera == GlassesPermissionState.GRANTED,
            action = if (registered) "Allow" else null,
            onAction = actions::requestGlassesCamera,
        )
        ChecklistRow(
            "Pair with your Mac",
            if (ui.paired) "Paired with ${ui.settings.endpoint?.name ?: ui.settings.endpoint?.hosts?.firstOrNull()}"
            else "Run scripts/install-apk.sh --pair, or enter the details by hand",
            done = ui.paired,
            action = "Pair",
            onAction = { vm.go(Screen.Pair) },
        )
        ChecklistRow(
            "Keep Glasses running",
            "Exempt Glasses from battery optimisation so the session survives the screen turning off",
            done = c.batteryExempt,
            action = "Allow",
            onAction = actions::requestBatteryExemption,
        )
        if (c.samsungBatteryAvailable) {
            ChecklistRow(
                "Samsung: Never sleeping apps",
                "Device care → Battery → Background usage limits → Never sleeping apps → add Glasses",
                done = false,
                action = "Open",
                onAction = actions::openSamsungBattery,
            )
        }
        Button(onClick = { vm.go(Screen.Home) }) { Text("Continue") }
    }
}
