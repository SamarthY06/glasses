package dev.openvalet.glasses.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import dev.openvalet.glasses.core.TurnMark
import dev.openvalet.glasses.ui.components.ScreenFrame

@Composable
fun DiagnosticsScreen(ui: UiState, vm: MainViewModel) {
    ScreenFrame("Diagnostics", onBack = { vm.go(Screen.Home) }) {
        Text("Turns (ms after press)", style = MaterialTheme.typography.titleMedium)
        if (ui.timelines.isEmpty()) Text("No turns yet.")
        ui.timelines.forEach { t ->
            val marks = TurnMark.entries.mapNotNull { m -> t.offsetsMs[m]?.let { "${m.name.lowercase()}=$it" } }
            Text("${t.turnId.take(8)} ${t.outcome ?: "open"}", style = MaterialTheme.typography.labelLarge)
            Text(marks.joinToString("  "), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
        }

        HorizontalDivider()
        Text("Glasses", style = MaterialTheme.typography.titleMedium)
        Text("Registration: ${ui.registration.name.lowercase()}")
        ui.glassesDiagnostics?.let { g ->
            Text("Session: ${g.session}")
            Text("Stream: ${g.stream}  fps=${"%.1f".format(g.fps)}  last frame=${g.lastFrameAgeMs?.let { "$it ms ago" } ?: "none"}")
            Text("Colour layout: ${g.yuvLayout} (override in Settings: ${ui.settings.yuvOverride.name.lowercase()})")
            g.lastPreviewJpeg?.let { bytes ->
                val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
                bmp?.let {
                    Text("Colour check: a red object must look red.", style = MaterialTheme.typography.bodySmall)
                    Image(it, "Colour check preview", Modifier.fillMaxWidth().height(200.dp), contentScale = ContentScale.Fit)
                }
            }
        }

        HorizontalDivider()
        Text("Audio", style = MaterialTheme.typography.titleMedium)
        ui.audioDiagnostics?.let { a ->
            Text("Input route: ${a.route?.name?.lowercase() ?: "none"}  capture: ${a.captureDevice ?: "-"}")
            Text("Recognizer: ${if (a.recognizerAvailable) "available" else "missing"}${if (a.onDeviceRecognizer) " (on-device)" else ""}")
            Text("Text-to-speech: ${if (a.ttsReady) "ready" else "not ready"} ${a.ttsEngine ?: ""}")
            Text("Media button session: ${if (a.mediaSessionActive) "active" else "inactive"}")
        }

        HorizontalDivider()
        Text("Link", style = MaterialTheme.typography.titleMedium)
        Text("Mac: ${StatusText.link(ui.link).first}; OpenValet: ${StatusText.backend(ui.link).first}")
        (ui.link as? dev.openvalet.glasses.core.LinkStatus.Connected)?.let {
            Text("Adapter ${it.adapterVersion}; turn timeout ${it.turnTimeoutMs / 1000} s; confirm window ${it.confirmWindowMs / 1000} s")
            it.backend.detail?.let { d -> Text(d) }
        }
    }
}
