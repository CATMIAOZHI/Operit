package com.ai.assistance.operit.ui.features.websession.browser

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.features.orbit.OrbitSiteIcons
import com.ai.assistance.operit.ui.features.orbit.SiteIconImage
import java.util.Locale

/** The site's name as people read it: the host without "www.", or the address itself. */
internal fun siteHost(url: String): String =
    runCatching { Uri.parse(url).host }.getOrNull()?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: url

internal fun isBlankPage(url: String): Boolean = url.isBlank() || url == "about:blank"

/** What a site may ask to use, in words. */
@Composable
internal fun sitePermissionName(kind: String): String =
    when (kind) {
        "camera" -> stringResource(R.string.web_session_site_permission_camera)
        "microphone" -> stringResource(R.string.web_session_site_permission_microphone)
        "location" -> stringResource(R.string.web_session_site_permission_location)
        "protected_media" -> stringResource(R.string.web_session_site_permission_protected_media)
        "midi" -> stringResource(R.string.web_session_site_permission_midi)
        else -> kind
    }

/** The site's own icon, asked from the site itself; [SiteAvatar] until it is there or when it has none. */
@Composable
internal fun SiteIcon(url: String, size: Dp = 36.dp, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val hosts = remember(url) { listOf(siteHost(url)) }
    val icon by key(hosts) {
        produceState(OrbitSiteIcons.cached("", hosts)) {
            if (value == null) value = OrbitSiteIcons.load(context, "", hosts)
        }
    }
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        val shown = icon
        if (shown == null) SiteAvatar(url, size) else SiteIconImage(shown, size)
    }
}

/** A round badge with the site's first letter, tinted the same way every time for the same site. */
@Composable
internal fun SiteAvatar(url: String, size: Dp = 36.dp, modifier: Modifier = Modifier) {
    val host = remember(url) { siteHost(url) }
    val letter = remember(host) {
        host.firstOrNull { it.isLetterOrDigit() }?.uppercase(Locale.getDefault()) ?: "·"
    }
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (Math.floorMod(host.hashCode(), 3)) {
        0 -> colors.primaryContainer to colors.onPrimaryContainer
        1 -> colors.secondaryContainer to colors.onSecondaryContainer
        else -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    Box(
        modifier.size(size).clip(CircleShape).background(container),
        contentAlignment = Alignment.Center,
    ) {
        Text(letter, color = content, fontWeight = FontWeight.SemiBold, fontSize = (size.value * 0.42f).sp)
    }
}
