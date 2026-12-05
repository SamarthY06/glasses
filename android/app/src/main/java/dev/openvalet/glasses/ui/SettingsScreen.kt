package dev.openvalet.glasses.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import dev.openvalet.glasses.settings.FrameMode
import dev.openvalet.glasses.settings.SettingsMapper
import dev.openvalet.glasses.settings.VideoQualitySetting
import dev.openvalet.glasses.settings.YuvOverride
import dev.openvalet.glasses.ui.components.ScreenFrame
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(ui: UiState, vm: MainViewModel, actions: ActivityActions) {
    val s = ui.settings
    ScreenFrame("Settings", onBack = { vm.go(Screen.Home) }) {
        Section("Conversation")
        var lang by remember(s.language) { mutableStateOf(s.language) }
        OutlinedTextField(
            value = lang,
            onValueChange = {
                lang = it
                if (LANG.matches(it)) vm.updateSettings { st -> st.copy(language = it) }
            },
            label = { Text("Language (BCP-47, e.g. en-US)") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Toggle("Speak tool narration (e.g. \"Looking at the photo\")", s.speakNarration) { v ->
            vm.updateSettings { it.copy(speakNarration = v) }
        }
        Text("Speech rate: ${"%.1f".format(s.speechRate)}×")
        Slider(
            value = s.speechRate,
            onValueChange = { v -> vm.updateSettings { it.copy(speechRate = (v * 10).roundToInt() / 10f) } },
            valueRange = 0.5f..2.0f,
        )
        OutlinedButton(onClick = vm::newConversation) { Text("Start a new conversation") }

        Section("Photo")
        Choice("Source", FrameMode.entries, s.frameMode) { v -> vm.updateSettings { it.copy(frameMode = v) } }
        Toggle("Use the phone camera when the glasses camera is unavailable", s.phoneCameraFallback) { v ->
            vm.updateSettings { it.copy(phoneCameraFallback = v) }
        }
        Choice("Glasses video quality", VideoQualitySetting.entries, s.videoQuality) { v ->
            vm.updateSettings { it.copy(videoQuality = v) }
        }
        Choice("Glasses frame rate", SettingsMapper.ALLOWED_FPS, s.fps) { v -> vm.updateSettings { it.copy(fps = v) } }
        Choice("Colour layout override", YuvOverride.entries, s.yuvOverride) { v ->
            vm.updateSettings { it.copy(yuvOverride = v) }
        }
        Text("JPEG quality: ${s.jpegQuality}")
        Slider(
            value = s.jpegQuality.toFloat(),
            onValueChange = { v -> vm.updateSettings { it.copy(jpegQuality = v.roundToInt()) } },
            valueRange = 50f..95f,
        )
        Choice("Longest edge (px)", listOf(960, 1280, 1600), s.maxEdge) { v -> vm.updateSettings { it.copy(maxEdge = v) } }

        Section("Buttons")
        Toggle("Glasses / headset media button talks to Glasses", s.mediaButtons) { v ->
            vm.updateSettings { it.copy(mediaButtons = v) }
        }

        Section("Mac")
        Text("Paired with: " + (s.endpoint?.let { "${it.name ?: "Mac"} (${it.hosts.joinToString()}:${it.port})" } ?: "nothing"))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { vm.go(Screen.Pair) }) { Text("Pair again") }
            if (s.endpoint != null) OutlinedButton(onClick = vm::forgetPairing) { Text("Forget") }
        }

        Section("Glasses")
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = { vm.go(Screen.Onboarding) }) { Text("Setup checklist") }
            OutlinedButton(onClick = actions::unregisterGlasses) { Text("Unregister from Meta AI") }
        }
    }
}

private val LANG = Regex("^[A-Za-z]{2,3}(-[A-Za-z0-9]{2,8})*$")

@Composable
private fun Section(title: String) {
    HorizontalDivider()
    Text(title, style = MaterialTheme.typography.titleMedium)
}

@Composable
private fun Toggle(label: String, value: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f))
        Switch(checked = value, onCheckedChange = onChange)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(label: String, options: List<T>, selected: T, onSelect: (T) -> Unit) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        options.forEach { o ->
            FilterChip(
                selected = o == selected,
                onClick = { onSelect(o) },
                label = { Text(o.toString().lowercase().replace('_', ' ')) },
            )
        }
    }
}

