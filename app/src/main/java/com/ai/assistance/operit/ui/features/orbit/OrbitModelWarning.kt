package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitModelHealth

/**
 * Under the chat's header while Orbit's models cannot all work: which are not chosen or gone.
 * Tapping it opens the models page. It stays until they are fixed, as Orbit cannot reply or do its
 * background work without them.
 */
@Composable
internal fun OrbitModelWarning(status: OrbitModelHealth.Status, onOpenModels: () -> Unit) {
    if (status.ok) return
    val context = LocalContext.current
    // "还没选主模型，辅助模型已失效，多模态模型不能看图，点这里重新选择": only the parts that apply.
    val parts = listOf(
        R.string.orbit_model_warning_missing to status.missing,
        R.string.orbit_model_warning_broken to status.broken,
        R.string.orbit_model_warning_blind to status.blind,
    ).filter { it.second.isNotEmpty() }
        .map { (format, roles) -> stringResource(format, OrbitModelHealth.roles(context, roles)) }
    // Only never chosen: chosen for the first time, not again.
    val fix = if (status.broken.isEmpty() && status.blind.isEmpty()) R.string.orbit_model_warning_choose
        else R.string.orbit_model_warning_fix
    val text = (parts + stringResource(fix))
        .joinToString(stringResource(R.string.orbit_model_warning_separator))
    // The header's working line draws into its 22dp bottom margin; with large text it runs past
    // it, so the warning starts below one such line whether Orbit works or not, and never moves.
    val workingLine = with(LocalDensity.current) { MaterialTheme.typography.labelSmall.lineHeight.toDp() }
    val top = (workingLine - 18.dp).coerceAtLeast(0.dp)
    // A fixed radius: a pill while one line, still no text cut off at the ends when it wraps.
    val shape = RoundedCornerShape(20.dp)
    Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = top, bottom = 6.dp), contentAlignment = Alignment.Center) {
        Surface(
            shape = shape,
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            modifier = Modifier.widthIn(max = 420.dp).clip(shape).clickable(onClick = onOpenModels),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Icon(orbitIcon("circle-alert"), contentDescription = null, modifier = Modifier.size(18.dp))
                Text(text, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f, fill = false))
                Icon(orbitIcon("chevron-right"), contentDescription = null, modifier = Modifier.size(16.dp))
            }
        }
    }
}
