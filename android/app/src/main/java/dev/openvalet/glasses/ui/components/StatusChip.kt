package dev.openvalet.glasses.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class ChipTone { GOOD, WAIT, BAD, OFF }

@Composable
fun StatusChip(label: String, value: String, tone: ChipTone, modifier: Modifier = Modifier) {
    val dot = when (tone) {
        ChipTone.GOOD -> Color(0xFF4CAF50)
        ChipTone.WAIT -> Color(0xFFFFB300)
        ChipTone.BAD -> Color(0xFFE53935)
        ChipTone.OFF -> Color(0xFF9E9E9E)
    }
    Row(
        modifier = modifier
            .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(50))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Start,
    ) {
        Spacer(Modifier.size(8.dp).background(dot, CircleShape))
        Spacer(Modifier.width(6.dp))
        Text("$label: $value", style = MaterialTheme.typography.labelMedium)
    }
}
