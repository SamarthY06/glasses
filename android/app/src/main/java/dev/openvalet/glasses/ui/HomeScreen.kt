package dev.openvalet.glasses.ui

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import dev.openvalet.glasses.core.Phase
import dev.openvalet.glasses.ui.components.ConfirmCard
import dev.openvalet.glasses.ui.components.ScreenFrame
import dev.openvalet.glasses.ui.components.StatusChip
import dev.openvalet.glasses.ui.components.TalkButton
import dev.openvalet.glasses.ui.components.TurnCard

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HomeScreen(ui: UiState, vm: MainViewModel) {
    val s = ui.session
    ScreenFrame("Glasses", trailing = {
        TextButton(onClick = { vm.go(Screen.Settings) }) { Text("Settings") }
    }) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val (linkText, linkTone) = StatusText.link(ui.link)
            StatusChip("Mac", linkText, linkTone)
            val (beText, beTone) = StatusText.backend(ui.link)
            StatusChip("OpenValet", beText, beTone)
            val (gText, gTone) = StatusText.glasses(ui.glasses)
            StatusChip("Glasses", gText, gTone)
            s.frameSource?.let { StatusChip("Photo", it.name.lowercase().replace('_', ' '), dev.openvalet.glasses.ui.components.ChipTone.GOOD) }
        }

        if (!ui.paired) {
            Text("Glasses is not paired with your Mac yet.", style = MaterialTheme.typography.bodyLarge)
            Button(onClick = { vm.go(Screen.Pair) }) { Text("Pair with Mac") }
        }

        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            val label = when (s.phase) {
                Phase.Off -> "Start"
                Phase.Idle, Phase.Ready -> "Talk"
                is Phase.Listening -> "Done"
                is Phase.Answering -> "Stop"
                is Phase.Confirming -> "Answer"
            }
            TalkButton(
                label = label,
                active = s.phase is Phase.Listening,
                enabled = ui.serviceRunning,
                onDown = vm::talkDown,
                onUp = vm::talkUp,
            )
        }
        Text(
            when (s.phase) {
                Phase.Off -> "Start the session to talk through your glasses."
                Phase.Idle -> "Waiting for your Mac. You can still try."
                Phase.Ready -> "Hold to talk, or tap to start and tap again to finish."
                is Phase.Listening -> s.partial.ifBlank { "Listening…" }
                is Phase.Answering -> s.statusLine ?: "Thinking…"
                is Phase.Confirming -> "Say yes or no, or tap a button."
            },
            style = MaterialTheme.typography.bodyLarge,
        )

        val p = s.phase
        if (p is Phase.Confirming) ConfirmCard(p.prompt, onYes = { vm.answer(true) }, onNo = { vm.answer(false) })

        if (p is Phase.Answering || p is Phase.Confirming) {
            val q = (p as? Phase.Answering)?.transcript ?: (p as Phase.Confirming).transcript
            TurnCard("Now", q, s.spokenText)
        }
        s.lastTurn?.let { TurnCard("Last", it.question, it.answer, it.outcome) }

        ui.glassesDiagnostics?.lastPreviewJpeg?.let { bytes ->
            val bmp = remember(bytes) { BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap() }
            bmp?.let {
                Image(it, "Last frame", Modifier.fillMaxWidth().height(180.dp), contentScale = ContentScale.Fit)
            }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (ui.serviceRunning) {
                OutlinedButton(onClick = vm::stopSession) { Text("Stop session") }
            } else {
                Button(onClick = { vm.startSession() }) { Text("Start session") }
            }
            TextButton(onClick = { vm.go(Screen.Diagnostics) }) { Text("Diagnostics") }
        }
    }
}
