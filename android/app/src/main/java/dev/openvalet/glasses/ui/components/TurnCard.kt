package dev.openvalet.glasses.ui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@Composable
fun TurnCard(title: String, question: String, answer: String, footer: String? = null) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(title, style = MaterialTheme.typography.labelLarge)
            if (question.isNotBlank()) Text("“$question”", style = MaterialTheme.typography.bodyLarge)
            if (answer.isNotBlank()) Text(answer, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
            footer?.let { Text(it, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(top = 6.dp)) }
        }
    }
}
