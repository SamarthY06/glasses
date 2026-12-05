package dev.openvalet.glasses.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.openvalet.glasses.ui.components.ScreenFrame

@Composable
fun PairScreen(pair: PairUiState, vm: MainViewModel) {
    val confirm = pair.confirm
    ScreenFrame("Pair with your Mac", onBack = { vm.go(Screen.Home) }) {
        if (confirm != null) {
            Text("Pair Glasses with this Mac?", style = MaterialTheme.typography.titleMedium)
            Text("Name: ${confirm.name ?: "(not given)"}")
            Text("Addresses: ${confirm.hosts.joinToString()}")
            Text("Port: ${confirm.port}")
            Text("Only accept this if you just ran the pairing command on your own Mac.", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(onClick = vm::savePairing) { Text("Pair") }
                OutlinedButton(onClick = vm::testConnection, enabled = !pair.testing) { Text(if (pair.testing) "Testing…" else "Test") }
                OutlinedButton(onClick = vm::cancelPairConfirm) { Text("Cancel") }
            }
        } else {
            Text(
                "On the Mac run: cd adapter && uv run glasses-adapter pair. Enter the address, port and token it prints.",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = pair.host,
                onValueChange = { vm.editPair(host = it) },
                label = { Text("Mac address (e.g. 192.168.1.20)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            OutlinedTextField(
                value = pair.port,
                onValueChange = { vm.editPair(port = it.filter(Char::isDigit).take(5)) },
                label = { Text("Port") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            OutlinedTextField(
                value = pair.token,
                onValueChange = { v -> if (!(v.startsWith("glasses://") && vm.pastePairingUri(v))) vm.editPair(token = v.trim()) },
                label = { Text("Token (43 characters)") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedButton(onClick = vm::testConnection, enabled = !pair.testing) { Text(if (pair.testing) "Testing…" else "Test") }
                Button(onClick = vm::savePairing) { Text("Save") }
            }
        }
        pair.message?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}
