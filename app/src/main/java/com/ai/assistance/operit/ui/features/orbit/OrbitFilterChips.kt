package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** What a list shows, side by side with one picked. The row scrolls, and the one picked stays in sight. */
@Composable
internal fun <T> OrbitFilterChips(options: List<T>, selected: T, onPick: (T) -> Unit, label: @Composable (T) -> String) {
    val picked = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) {
        // The row is laid out by the next frame.
        withFrameNanos { }
        picked.bringIntoView()
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onPick(option) },
                label = { Text(label(option), maxLines = 1) },
                modifier = if (option == selected) Modifier.bringIntoViewRequester(picked) else Modifier,
            )
        }
    }
}
