package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * What a list shows, side by side with one picked. The row scrolls, and the one picked stays in sight.
 * Only the row itself scrolls for that, so it can stand in a list.
 */
@Composable
internal fun <T> OrbitFilterChips(
    options: List<T>,
    selected: T,
    onPick: (T) -> Unit,
    inset: Dp = 20.dp,
    label: @Composable (T) -> String,
) {
    val scroll = rememberScrollState()
    // Where the picked one begins and ends in the row, its insets included.
    var place by remember { mutableStateOf(0..0) }
    val margins = with(LocalDensity.current) { inset.roundToPx() * 2 }
    val leftToRight = LocalLayoutDirection.current == LayoutDirection.Ltr
    LaunchedEffect(selected, options.indexOf(selected)) {
        // The row is laid out by the next frame.
        withFrameNanos { }
        val end = place.last - scroll.viewportSize
        if (place.first < scroll.value) scroll.animateScrollTo(place.first)
        else if (end > scroll.value) scroll.animateScrollTo(end)
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = inset, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        options.forEach { option ->
            FilterChip(
                selected = option == selected,
                onClick = { onPick(option) },
                label = { Text(label(option), maxLines = 1) },
                modifier = if (option == selected) Modifier.onPlaced {
                    val left = it.positionInParent().x.toInt()
                    // The row scrolls from where it is read from.
                    val from = if (leftToRight) left else (it.parentLayoutCoordinates?.size?.width ?: 0) - left - it.size.width
                    place = from..(from + it.size.width + margins)
                } else Modifier,
            )
        }
    }
}
