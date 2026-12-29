package com.ai.assistance.operit.ui.features.about.screens

import android.content.Intent
import android.net.Uri
import android.text.Html
import android.text.method.LinkMovementMethod
import android.widget.TextView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.config.DistributionConfig
import com.ai.assistance.operit.data.updates.AppUpdateDownload
import com.ai.assistance.operit.data.updates.AppUpdateNotification
import com.ai.assistance.operit.data.updates.UpdateManager
import com.ai.assistance.operit.data.updates.UpdateStatus
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.updates.PatchUpdateInstaller
import com.ai.assistance.operit.data.updates.fullApk
import com.ai.assistance.operit.data.updates.hasApk
import com.ai.assistance.operit.data.updates.version
import com.ai.assistance.operit.util.GithubReleaseUtil
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import com.ai.assistance.operit.ui.components.CustomScaffold
import com.ai.assistance.operit.ui.features.orbit.LocalOrbitPageActive
import com.ai.assistance.operit.ui.main.components.LocalIsCurrentScreen
import com.ai.assistance.operit.ui.features.settings.components.LocalSettingsDialogStyle
import com.ai.assistance.operit.ui.features.settings.components.SettingsAlertDialog
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogActions
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogButton
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogStyle
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogSurface
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogTextButton
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogWindow
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogs
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import kotlinx.coroutines.coroutineScope
import java.util.Locale

@Composable
fun HtmlText(
    html: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium
) {
    val context = LocalContext.current
    val textColor = style.color.toArgb()

    AndroidView(
        modifier = modifier,
        factory = { context ->
            TextView(context).apply {
                this.textSize = style.fontSize.value
                this.setTextColor(textColor)
                this.movementMethod = LinkMovementMethod.getInstance()
            }
        },
        update = { textView ->
            textView.text =
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT)
                } else {
                    @Suppress("DEPRECATION") Html.fromHtml(html)
                }
        }
    )
}

private fun sortPatchMirrorNamesForDisplay(
    names: Collection<String>,
    results: Map<String, PatchUpdateInstaller.MirrorProbeSummary>
): List<String> {
    return names.sortedWith(
        compareBy<String> { name ->
            when (val summary = results[name]) {
                null -> 1
                else -> if (summary.ok) 0 else 2
            }
        }.thenByDescending { name ->
            results[name]?.speedBytesPerSec ?: Long.MIN_VALUE
        }.thenBy { name ->
            results[name]?.latencyMs ?: Long.MAX_VALUE
        }.thenBy { name ->
            name.lowercase(Locale.ROOT)
        }
    )
}

private fun sortFullMirrorNamesForDisplay(
    names: Collection<String>,
    results: Map<String, GithubReleaseUtil.ProbeResult>
): List<String> {
    return names.sortedWith(
        compareBy<String> { name ->
            when (val probe = results[name]) {
                null -> 1
                else -> if (probe.ok) 0 else 2
            }
        }.thenByDescending { name ->
            results[name]?.bytesPerSec ?: Long.MIN_VALUE
        }.thenBy { name ->
            results[name]?.latencyMs ?: Long.MAX_VALUE
        }.thenBy { name ->
            name.lowercase(Locale.ROOT)
        }
    )
}

private fun formatBytes(bytes: Long): String {
    if (bytes < 1024L) return "${bytes} B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val value = bytes.toDouble()
    return when {
        value >= gb -> String.format(Locale.US, "%.2f GB", value / gb)
        value >= mb -> String.format(Locale.US, "%.2f MB", value / mb)
        else -> String.format(Locale.US, "%.2f KB", value / kb)
    }
}

private fun formatSpeed(bytesPerSec: Long): String {
    if (bytesPerSec <= 0L) return "--/s"
    return "${formatBytes(bytesPerSec)}/s"
}


@Composable
fun InfoItem(
    icon: ImageVector,
    title: String,
    content: @Composable () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalAlignment = Alignment.Top
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(end = 16.dp, top = 2.dp)
        )
        Column {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface
            )
            Box(modifier = Modifier.padding(top = 4.dp)) { content() }
        }
    }
}

@Composable
private fun SettingsGroup(
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    // Inside Orbit the groups look like Orbit's own settings cards.
    val orbit = LocalSettingsDialogStyle.current == SettingsDialogStyle.ORBIT
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(if (orbit) 28.dp else 18.dp),
        color = if (orbit) settingsCardColor(false) else MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 0.dp,
        shadowElevation = 0.dp
    ) {
        Column(modifier = Modifier.fillMaxWidth(), content = content)
    }
}

@Composable
private fun SettingsRow(
    icon: ImageVector,
    iconTint: Color,
    title: String,
    subtitleText: String? = null,
    subtitleContent: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    /** A switch row: the whole row turns it, and screen readers read the title with its state. */
    checked: Boolean? = null,
    onCheckedChange: ((Boolean) -> Unit)? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (checked != null && onCheckedChange != null) {
                    Modifier.toggleable(
                        value = checked,
                        role = androidx.compose.ui.semantics.Role.Switch,
                        onValueChange = onCheckedChange
                    )
                } else {
                    Modifier.clickable(enabled = onClick != null) { onClick?.invoke() }
                }
            )
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Surface(
            modifier = Modifier.size(38.dp),
            shape = RoundedCornerShape(12.dp),
            color = iconTint.copy(alpha = 0.16f),
            tonalElevation = 0.dp,
            shadowElevation = 0.dp
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(20.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(12.dp))

        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            if (subtitleContent != null) {
                Box(modifier = Modifier.padding(top = 2.dp)) { subtitleContent() }
            } else if (!subtitleText.isNullOrBlank()) {
                Text(
                    text = subtitleText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (checked != null) {
            Spacer(modifier = Modifier.width(12.dp))
            Switch(checked = checked, onCheckedChange = null)
        } else if (trailing != null) {
            trailing()
        } else if (onClick != null) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

/** The about page; Orbit opens it with [SettingsDialogStyle.ORBIT] so its cards and dialogs match Orbit. */
@Composable
fun AboutScreen(
    navigateToUpdateHistory: () -> Unit,
    dialogStyle: SettingsDialogStyle = SettingsDialogStyle.MATERIAL,
) {
    SettingsDialogs(dialogStyle) { AboutScreenContent(navigateToUpdateHistory) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AboutScreenContent(navigateToUpdateHistory: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val orbitStyle = LocalSettingsDialogStyle.current == SettingsDialogStyle.ORBIT

    val preferences = remember { UserPreferencesManager.getInstance(context) }
    val betaEnabled = preferences.betaPlanEnabled.collectAsState(initial = false).value
    val autoCheckUpdates = preferences.autoCheckUpdates.collectAsState(initial = true).value

    // 获取UpdateManager实例
    val updateManager = remember { UpdateManager.getInstance(context) }

    // 监听更新状态
    var updateStatus by remember { mutableStateOf<UpdateStatus>(UpdateStatus.Initial) }

    // 观察UpdateManager的LiveData
    DisposableEffect(updateManager) {
        val observer = androidx.lifecycle.Observer<UpdateStatus> { newStatus -> updateStatus = newStatus }
        updateManager.updateStatus.observeForever(observer)

        onDispose { updateManager.updateStatus.removeObserver(observer) }
    }

    // 显示更新对话框
    var showUpdateDialog by remember { mutableStateOf(false) }
    // The window of the running download; closed, the download goes on.
    var showProgress by remember { mutableStateOf(false) }
    var pendingFullUpdateMethod by remember { mutableStateOf<UpdateStatus.Available?>(null) }
    var pendingFullUpdate by remember { mutableStateOf<UpdateStatus.Available?>(null) }
    var pendingFullUpdateInApp by remember { mutableStateOf<UpdateStatus.Available?>(null) }
    var pendingPatchUpdate by remember { mutableStateOf<UpdateStatus.PatchAvailable?>(null) }

    // 添加开源许可对话框状态
    var showLicenseDialog by remember { mutableStateOf(false) }

    // The version this build was made as. Not from PackageManager: at start-up the browser engine
    // rewrites the app's cached PackageInfo.versionName to its Chromium version (158.0...), which
    // would show here and make every update look older.
    val appVersion = com.ai.assistance.operit.BuildConfig.VERSION_NAME

    // 检查更新：每次点都真的去查。从列表行点的，查完弹结果框；从失败框里点“重试”的，
    // 结果直接显示在那个框里，用户中途关掉框就不再弹回来（结果看列表行）。
    // 进页面时不再自动弹出上次的结果。
    var checkUpdateJob by remember { mutableStateOf<Job?>(null) }
    // 这页不在最前面时（上面盖了别的页、正在离场）不再等结果，免得结果框弹到别的页上；
    // 检查本身由 UpdateManager 继续跑完，结果显示在列表行里。
    val inFront = LocalIsCurrentScreen.current && LocalOrbitPageActive.current
    LaunchedEffect(inFront) {
        if (!inFront) {
            checkUpdateJob?.cancel()
            showUpdateDialog = false
            showProgress = false
        }
    }
    fun checkForUpdates(fromDialog: Boolean = false) {
        if (checkUpdateJob?.isActive == true) return
        checkUpdateJob = scope.launch {
            updateManager.checkForUpdates(appVersion)
            if (!fromDialog) showUpdateDialog = true
        }
    }

    // 从指定源下载
    fun downloadFromUrl(downloadUrl: String) {
        // 打开浏览器下载
        val intent = Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse(downloadUrl)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        showUpdateDialog = false
    }

    /** [source]: where to download from, see [AppUpdateDownload.start]. */
    fun startDownload(update: UpdateStatus, source: String) {
        showUpdateDialog = false
        AppUpdateDownload.start(context, update, source)
        showProgress = true
    }

    // 处理下载更新 - 自动测速并选择最快下载源
    fun handleDownload() {
        when (val status = updateStatus) {
            is UpdateStatus.Available -> {
                if (status.hasApk) {
                    showUpdateDialog = false
                    pendingFullUpdateMethod = status
                } else {
                    // 如果没有APK下载链接，则直接打开更新页面
                    val intent = Intent(Intent.ACTION_VIEW).apply {
                        data = Uri.parse(status.updateUrl)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    context.startActivity(intent)
                    showUpdateDialog = false
                }
            }
            is UpdateStatus.PatchAvailable -> {
                showUpdateDialog = false
                pendingPatchUpdate = status
            }
            else -> return
        }
    }

    // 显示开源许可对话框
    if (showLicenseDialog) {
        LicenseDialog(onDismiss = { showLicenseDialog = false })
    }

    if (inFront && showProgress) {
        UpdateProgressWindow(
            onHide = {
                showProgress = false
                AppUpdateDownload.tellBackground(context)
            },
            onClose = { showProgress = false },
        )
    }

    if (pendingFullUpdateMethod != null) {
        val status = pendingFullUpdateMethod!!
        FullUpdateMethodDialog(
            onDismiss = { pendingFullUpdateMethod = null },
            onBrowser = {
                pendingFullUpdateMethod = null
                pendingFullUpdate = status
            },
            onInApp = {
                pendingFullUpdateMethod = null
                pendingFullUpdateInApp = status
            }
        )
    }

    if (pendingFullUpdate != null) {
        val status = pendingFullUpdate!!
        DownloadSourceDialog(
            updateStatus = status,
            onDismiss = { pendingFullUpdate = null },
            onDownload = { url ->
                pendingFullUpdate = null
                downloadFromUrl(url)
            }
        )
    }

    if (pendingFullUpdateInApp != null) {
        val status = pendingFullUpdateInApp!!
        DownloadSourceDialog(
            updateStatus = status,
            onDismiss = { pendingFullUpdateInApp = null },
            onDownload = { url ->
                pendingFullUpdateInApp = null
                startDownload(status, url)
            }
        )
    }

    if (pendingPatchUpdate != null) {
        val status = pendingPatchUpdate!!
        val fullApk = status.fullApk()
        PatchDownloadSourceDialog(
            patchUrl = status.patchUrl,
            metaUrl = status.metaUrl,
            onDismiss = { pendingPatchUpdate = null },
            onDownload = { mirrorKey ->
                pendingPatchUpdate = null
                startDownload(status, mirrorKey)
            },
            onFullApk = fullApk?.let { full -> { pendingPatchUpdate = null; pendingFullUpdateInApp = full } },
        )
    }

    // 更新对话框
    if (inFront && showUpdateDialog) {
        UpdateDialog(
            updateStatus = updateStatus,
            appVersion = appVersion,
            downloaded = AppUpdateDownload.has(updateStatus.version),
            onDismiss = { showUpdateDialog = false },
            onConfirm = {
                if (AppUpdateDownload.has(updateStatus.version)) {
                    showUpdateDialog = false
                    AppUpdateDownload.install(context)
                } else if (updateStatus is UpdateStatus.Available || updateStatus is UpdateStatus.PatchAvailable) {
                    handleDownload()
                } else if (updateStatus is UpdateStatus.Error) {
                    checkForUpdates(fromDialog = true)
                } else if (updateStatus !is UpdateStatus.Checking) {
                    showUpdateDialog = false
                }
            }
        )
    }

    CustomScaffold() { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .background(if (orbitStyle) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.surface)
                .padding(innerPadding),
            contentPadding = if (orbitStyle) PaddingValues(start = 20.dp, end = 20.dp, top = 0.dp, bottom = 32.dp)
                else PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 10.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Surface(
                        modifier = Modifier.size(80.dp),
                        shape = CircleShape,
                        tonalElevation = 1.dp,
                        color = MaterialTheme.colorScheme.surfaceVariant
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            // Opened from Orbit: Orbit's own home-screen icon, both of its layers.
                            if (orbitStyle) Image(
                                painter = painterResource(id = R.drawable.ic_launcher_orbit_background),
                                contentDescription = null,
                                modifier = Modifier.size(80.dp)
                            )
                            Image(
                                painter = painterResource(id = if (orbitStyle) R.drawable.ic_launcher_orbit_foreground
                                    else R.drawable.ic_launcher_simple_foreground),
                                contentDescription = stringResource(R.string.app_logo_description),
                                modifier = Modifier.size(80.dp)
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        // Opened from Orbit it is Orbit's page (Orbit, Orbit Dev...), not the older Operit Ry app's.
                        text = stringResource(id = if (orbitStyle) R.string.orbit_launcher_name else R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    Text(
                        text = stringResource(id = R.string.about_version, appVersion),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp)
                    )
                }
            }

            item {
                val updateSubtitle = when (val status = updateStatus) {
                    is UpdateStatus.Available -> context.getString(R.string.new_version, appVersion, status.newVersion)
                    is UpdateStatus.PatchAvailable -> context.getString(R.string.new_version, appVersion, status.newVersion)
                    is UpdateStatus.UpToDate -> context.getString(R.string.already_latest_version, appVersion)
                    is UpdateStatus.Error -> status.message
                    is UpdateStatus.Checking -> context.getString(R.string.checking_updates)
                    else -> null
                }

                SettingsGroup {
                    val download = AppUpdateDownload.state.collectAsState().value
                    val ready = download?.phase == AppUpdateDownload.Phase.READY
                    if (download != null) SettingsRow(
                        icon = Icons.Default.Update,
                        iconTint = MaterialTheme.colorScheme.primary,
                        title = when (download.phase) {
                            AppUpdateDownload.Phase.READY -> stringResource(id = R.string.update_ready, download.version)
                            AppUpdateDownload.Phase.FAILED -> stringResource(id = R.string.update_not_finished)
                            else -> AppUpdateNotification.title(context, download.version)
                        },
                        subtitleText = if (ready) stringResource(id = R.string.update_ready_tap)
                            else AppUpdateNotification.line(download).ifEmpty { null },
                        trailing = if (!download.running) null else {
                            {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        },
                        onClick = {
                            if (ready) AppUpdateDownload.install(context) else showProgress = true
                        }
                    )
                    if (ready) HorizontalDivider(modifier = Modifier.padding(start = 66.dp))
                    // The row above says it already.
                    val downloaded = ready && updateStatus.version == download?.version
                    // Something newer can still be looked for while a downloaded version waits.
                    if (download == null || ready) SettingsRow(
                        icon = Icons.Default.Update,
                        iconTint = MaterialTheme.colorScheme.primary,
                        title = stringResource(id = R.string.check_for_updates),
                        subtitleText = updateSubtitle.takeUnless { downloaded },
                        trailing = {
                            if (updateStatus is UpdateStatus.Checking) {
                                CircularProgressIndicator(
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(18.dp)
                                )
                            } else {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        },
                        // 检查中不可点；还没查过、已是最新、上次失败：都重新检查一次。
                        onClick = if (updateStatus is UpdateStatus.Checking) null else {
                            {
                                if (updateStatus.version != null && !downloaded) showUpdateDialog = true else checkForUpdates()
                            }
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.NewReleases,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        title = stringResource(id = R.string.beta_plan),
                        subtitleText = stringResource(id = R.string.beta_plan_desc),
                        checked = betaEnabled,
                        onCheckedChange = { enabled ->
                            updateManager.setBetaPlan(enabled)
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.Autorenew,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(id = R.string.auto_check_updates),
                        subtitleText = stringResource(id = R.string.auto_check_updates_desc),
                        checked = autoCheckUpdates,
                        onCheckedChange = { enabled ->
                            com.ai.assistance.operit.data.updates.AppUpdateAutoCheck.setEnabled(context, enabled)
                        }
                    )
                }
            }

            item {
                SettingsGroup {
                    SettingsRow(
                        icon = Icons.Default.Public,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(id = R.string.official_website),
                        subtitleText = DistributionConfig.WEBSITE_URL,
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DistributionConfig.WEBSITE_URL)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.Language,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(id = R.string.project_url),
                        subtitleText = DistributionConfig.PROJECT_URL,
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DistributionConfig.PROJECT_URL)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.Star,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(id = R.string.star_on_github),
                        onClick = {
                            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(DistributionConfig.PROJECT_URL)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.History,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(R.string.update_log),
                        onClick = { navigateToUpdateHistory() }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.Source,
                        iconTint = MaterialTheme.colorScheme.secondary,
                        title = stringResource(id = R.string.open_source_licenses),
                        onClick = { showLicenseDialog = true }
                    )
                }
            }

            item {
                SettingsGroup {
                    SettingsRow(
                        icon = Icons.Default.Email,
                        iconTint = MaterialTheme.colorScheme.primary,
                        title = stringResource(id = R.string.contact),
                        subtitleText = DistributionConfig.ISSUES_URL,
                        onClick = {
                            val intent = Intent(
                                Intent.ACTION_VIEW,
                                Uri.parse(DistributionConfig.ISSUES_URL)
                            ).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(intent)
                        }
                    )

                    HorizontalDivider(modifier = Modifier.padding(start = 66.dp))

                    SettingsRow(
                        icon = Icons.Default.Person,
                        iconTint = MaterialTheme.colorScheme.primary,
                        title = stringResource(id = R.string.developer),
                        subtitleContent = {
                            HtmlText(
                                html = stringResource(id = R.string.about_developer),
                                style = MaterialTheme.typography.bodySmall.copy(
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            )
                        }
                    )
                }
            }

            item {
                Text(
                    text = stringResource(id = R.string.about_copyright),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateDialog(
    updateStatus: UpdateStatus,
    appVersion: String,
    downloaded: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    SettingsAlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            val icon = when (updateStatus) {
                is UpdateStatus.Available -> Icons.Default.Update
                is UpdateStatus.PatchAvailable -> Icons.Default.Update
                is UpdateStatus.Checking -> Icons.Default.Download
                is UpdateStatus.UpToDate -> Icons.Default.CheckCircle
                is UpdateStatus.Error -> Icons.Default.Error
                else -> Icons.Default.Update
            }
            Icon(icon, contentDescription = null)
        },
        title = {
            val titleText = when (updateStatus) {
                is UpdateStatus.Available -> stringResource(id = R.string.new_version_found)
                is UpdateStatus.PatchAvailable -> stringResource(id = R.string.new_version_found)
                is UpdateStatus.Checking -> stringResource(id = R.string.checking_updates)
                is UpdateStatus.UpToDate -> stringResource(id = R.string.check_complete)
                is UpdateStatus.Error -> stringResource(id = R.string.check_failed)
                else -> stringResource(id = R.string.update_check)
            }
            Text(text = titleText)
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                when (val status = updateStatus) {
                    is UpdateStatus.Available -> {
                        Text(
                            text = "$appVersion -> ${status.newVersion}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        if (status.releaseNotes.isNotEmpty() && !status.newVersion.contains("+")) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            Text(
                                stringResource(id = R.string.update_content),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                            Text(status.releaseNotes, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    is UpdateStatus.PatchAvailable -> {
                        Text(
                            text = "$appVersion -> ${status.newVersion}",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        // A stable release's notes; a nightly patch's body is its JSON meta.
                        if (status.releaseNotes.isNotBlank() && !status.releaseNotes.trimStart().startsWith("{")) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            Text(
                                stringResource(id = R.string.update_content),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                            Text(status.releaseNotes, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    is UpdateStatus.UpToDate -> {
                        Text(stringResource(id = R.string.already_latest_version, appVersion))
                    }
                    is UpdateStatus.Error -> {
                        Text(status.message)
                    }
                    else -> {
                        Box(contentAlignment = Alignment.Center, modifier = Modifier.fillMaxWidth().padding(16.dp)) {
                            CircularProgressIndicator()
                        }
                    }
                }
            }
        },
        orbitScrollable = false,
        confirmButton = {
            SettingsDialogButton(
                onClick = onConfirm,
                enabled = updateStatus !is UpdateStatus.Checking
            ) {
                Text(
                    when {
                        downloaded -> stringResource(id = R.string.install)
                        updateStatus is UpdateStatus.Available -> stringResource(id = R.string.download)
                        updateStatus is UpdateStatus.PatchAvailable -> stringResource(id = R.string.patch_update)
                        updateStatus is UpdateStatus.Error -> stringResource(id = R.string.action_retry)
                        else -> stringResource(id = R.string.ok)
                    }
                )
            }
        },
        dismissButton = if (updateStatus !is UpdateStatus.Checking) {
            { SettingsDialogTextButton(onClick = onDismiss) { Text(stringResource(id = R.string.close)) } }
        } else null
    )
}

/**
 * How the download of a new version is going. It can be put away at any time with [onHide]: the
 * download goes on without it. [onClose]: there is nothing left to show.
 */
@Composable
private fun UpdateProgressWindow(onHide: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val state = AppUpdateDownload.state.collectAsState().value
    val ended = state == null || state.phase == AppUpdateDownload.Phase.READY
    LaunchedEffect(ended) { if (ended) onClose() }
    DisposableEffect(Unit) {
        AppUpdateDownload.watched = true
        onDispose { AppUpdateDownload.watched = false }
    }
    if (state == null || ended) return
    val failed = state.phase == AppUpdateDownload.Phase.FAILED
    // Whether there is anything to download is not known yet.
    val checking = state.phase == AppUpdateDownload.Phase.CHECKING
    val cancel = {
        AppUpdateDownload.cancel(context)
        onClose()
    }
    SettingsDialogWindow(onDismissRequest = { if (failed) cancel() else onHide() }) {
        SettingsDialogSurface(
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 6.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (failed) stringResource(id = R.string.update_not_finished)
                        else AppUpdateNotification.title(context, state.version),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                // Scrolls when it is too tall, so the buttons stay in reach.
                Column(
                    modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (state.message.isNotEmpty()) Text(
                        text = state.message,
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (!failed) UpdateProgress(state)
                }
                SettingsDialogActions(material = { buttons ->
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { buttons() }
                }) {
                    SettingsDialogTextButton(onClick = cancel) {
                        Text(stringResource(id = when {
                            failed -> R.string.close
                            checking -> R.string.cancel
                            else -> R.string.update_cancel_download
                        }))
                    }
                    SettingsDialogButton(onClick = { if (failed) AppUpdateDownload.retry(context) else onHide() }) {
                        Text(stringResource(id = when {
                            failed -> R.string.action_retry
                            checking -> R.string.update_hide
                            else -> R.string.update_go_background
                        }))
                    }
                }
            }
        }
    }
}

/** How far a running download is. */
@Composable
private fun UpdateProgress(state: AppUpdateDownload.State) {
    val selecting = state.phase == AppUpdateDownload.Phase.SELECTING_SOURCE && state.mirrorsTotal > 0
    val part = when {
        selecting -> state.mirrorsTried.toFloat() / state.mirrorsTotal
        state.chainTotal > 0 -> state.chainScanned.toFloat() / state.chainTotal
        else -> state.percent?.let { it / 100f }
    }
    if (part == null) LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
    else LinearProgressIndicator(progress = part.coerceIn(0f, 1f), modifier = Modifier.fillMaxWidth())
    if (state.phase == AppUpdateDownload.Phase.DOWNLOADING) {
        DownloadLine(state.readBytes, state.totalBytes, state.bytesPerSecond)
    }
    if (selecting) {
        Text(
            text = stringResource(id = R.string.patch_update_mirror_progress, state.mirrorsTried, state.mirrorsTotal),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            sortPatchMirrorNamesForDisplay(state.mirrors.keys, state.mirrors).forEach { name ->
                state.mirrors[name]?.let { MirrorLine(name, it) }
            }
        }
    } else if (state.chainTotal > 0) {
        Text(
            text = stringResource(id = R.string.patch_update_chain_progress, state.chainScanned, state.chainTotal),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** One source that was tried out, and how it did. */
@Composable
private fun MirrorLine(name: String, summary: PatchUpdateInstaller.MirrorProbeSummary) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = name,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium
        )
        Column(horizontalAlignment = Alignment.End) {
            Text(
                text = stringResource(id = if (summary.ok) R.string.patch_update_mirror_available else R.string.patch_update_mirror_unavailable),
                style = MaterialTheme.typography.bodySmall,
                color = if (summary.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            Text(
                text = if (summary.ok) "${formatSpeed(summary.speedBytesPerSec ?: 0L)} · ${summary.latencyMs ?: 0L}ms"
                    else stringResource(id = R.string.patch_update_mirror_test_failed),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FullUpdateMethodDialog(
    onDismiss: () -> Unit,
    onBrowser: () -> Unit,
    onInApp: () -> Unit
) {
    SettingsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(id = R.string.select_update_method)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = stringResource(id = R.string.select_update_method_desc),
                    style = MaterialTheme.typography.bodyMedium
                )
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { onInApp() },
                    shape = RoundedCornerShape(10.dp),
                    tonalElevation = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = stringResource(id = R.string.update_in_app),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(id = R.string.update_in_app_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                Surface(
                    modifier = Modifier.fillMaxWidth().clickable { onBrowser() },
                    shape = RoundedCornerShape(10.dp),
                    tonalElevation = 1.dp,
                    color = MaterialTheme.colorScheme.surfaceContainerLow
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            text = stringResource(id = R.string.update_via_browser),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = stringResource(id = R.string.update_via_browser_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            SettingsDialogTextButton(onClick = onDismiss) { Text(stringResource(id = R.string.cancel)) }
        }
    )
}

/** How much is here and how fast it comes, or that nothing comes for now. */
@Composable
private fun DownloadLine(readBytes: Long, totalBytes: Long?, bytesPerSecond: Long?) {
    val size = if (totalBytes != null && totalBytes > 0) "${formatBytes(readBytes)} / ${formatBytes(totalBytes)}" else formatBytes(readBytes)
    val speed = bytesPerSecond?.let(::formatSpeed) ?: stringResource(id = R.string.update_download_stopped)
    Text(
        text = "$size · $speed",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadSourceDialog(
    updateStatus: UpdateStatus,
    onDismiss: () -> Unit,
    onDownload: (String) -> Unit
) {
    val status = updateStatus as? UpdateStatus.Available
    val mirroredUrls = remember(status) {
        status?.let { GithubReleaseUtil.getMirroredUrls(it.downloadUrl) } ?: emptyMap()
    }

    val probeUrls = remember(status, mirroredUrls) {
        status?.let {
            buildMap {
                putAll(mirroredUrls)
                put("GitHub", it.downloadUrl)
            }
        } ?: emptyMap()
    }

    var probeResults by remember(probeUrls) {
        mutableStateOf<Map<String, GithubReleaseUtil.ProbeResult>>(emptyMap())
    }

    LaunchedEffect(probeUrls) {
        if (probeUrls.isEmpty()) {
            probeResults = emptyMap()
            return@LaunchedEffect
        }
        probeResults = emptyMap()
        coroutineScope {
            probeUrls.forEach { (name, url) ->
                launch {
                    val r = GithubReleaseUtil.probeUrl(url)
                    probeResults = probeResults.toMutableMap().apply { put(name, r) }
                }
            }
        }
    }

    fun autoSelect() {
        val selected = GithubReleaseUtil.fastest(probeResults) ?: return
        val url = probeUrls[selected] ?: return
        onDownload(url)
    }

    val autoEnabled = probeResults.values.any { it.ok }
    val orderedProbeKeys = remember(probeUrls, probeResults) {
        sortFullMirrorNamesForDisplay(probeUrls.keys, probeResults)
    }

    @Composable
    fun MirrorSourceRow(
        title: String,
        desc: String?,
        icon: ImageVector,
        probe: GithubReleaseUtil.ProbeResult?,
        enabled: Boolean,
        onClick: () -> Unit
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (desc != null) {
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            if (probe == null && probeUrls.isNotEmpty()) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            } else if (probe != null) {
                val text = if (probe.ok) {
                    probe.latencyMs?.let { "${it}ms" } ?: "ok"
                } else {
                    stringResource(id = R.string.patch_update_mirror_test_failed)
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (probe.ok) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = 64.dp, max = 140.dp)
                )
            }
        }
    }

    SettingsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(id = R.string.select_download_source)) },
        text = {
            Column {
                Text(
                    stringResource(id = R.string.select_download_source_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                LazyColumn {
                    items(orderedProbeKeys) { name ->
                        val probe = probeResults[name]
                        val isGitHub = name == "GitHub"
                        val url = probeUrls[name] ?: return@items
                        val enabled = probe?.ok == true
                        MirrorSourceRow(
                            title = if (isGitHub) stringResource(id = R.string.github_source) else stringResource(id = R.string.mirror_download, name),
                            desc = if (isGitHub) stringResource(id = R.string.github_source_desc) else null,
                            icon = if (isGitHub) Icons.Default.Language else Icons.Default.Storage,
                            probe = probe,
                            enabled = enabled,
                            onClick = { onDownload(url) }
                        )
                    }
                }
            }
        },
        orbitScrollable = false,
        confirmButton = {
            SettingsDialogButton(onClick = { autoSelect() }, enabled = autoEnabled) {
                Text(stringResource(id = R.string.auto_select))
            }
        },
        dismissButton = {
            SettingsDialogTextButton(onClick = onDismiss) {
                Text(stringResource(id = R.string.cancel))
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PatchDownloadSourceDialog(
    patchUrl: String,
    metaUrl: String,
    onDismiss: () -> Unit,
    onDownload: (String) -> Unit,
    /** Offered when no source can reach the patch: the same version as a whole APK. */
    onFullApk: (() -> Unit)? = null,
) {
    val patchMirrors = remember(patchUrl) { GithubReleaseUtil.getMirroredUrls(patchUrl) }
    val metaMirrors = remember(metaUrl) { GithubReleaseUtil.getMirroredUrls(metaUrl) }

    val keys = remember(patchUrl, metaUrl, patchMirrors, metaMirrors) {
        val set = LinkedHashSet<String>()
        set.addAll(patchMirrors.keys)
        set.addAll(metaMirrors.keys)
        set.add("GitHub")
        set.toList()
    }

    var probeResults by remember(patchUrl, metaUrl) {
        mutableStateOf<Map<String, PatchUpdateInstaller.MirrorProbeSummary>>(emptyMap())
    }

    LaunchedEffect(patchUrl, metaUrl) {
        probeResults = emptyMap()
        coroutineScope {
            keys.forEach { key ->
                launch {
                    val patchProbeUrl = if (key == "GitHub") patchUrl else patchMirrors[key] ?: patchUrl
                    val metaProbeUrl = if (key == "GitHub") metaUrl else metaMirrors[key] ?: metaUrl

                    val summary = PatchUpdateInstaller.probeMirror(patchProbeUrl, metaProbeUrl)
                    probeResults = probeResults.toMutableMap().apply { put(key, summary) }
                }
            }
        }
    }

    fun autoSelect() {
        val bestKey = PatchUpdateInstaller.fastestMirror(probeResults) ?: return
        onDownload(bestKey)
    }

    val autoEnabled = probeResults.values.any { it.ok }
    val allFailed = probeResults.size == keys.size && !autoEnabled
    val orderedKeys = remember(keys, probeResults) {
        sortPatchMirrorNamesForDisplay(keys, probeResults)
    }

    @Composable
    fun MirrorSourceRow(
        title: String,
        desc: String?,
        icon: ImageVector,
        summary: PatchUpdateInstaller.MirrorProbeSummary?,
        enabled: Boolean,
        onClick: () -> Unit
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable(enabled = enabled) { onClick() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, contentDescription = null)
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (desc != null) {
                    Text(
                        text = desc,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.width(10.dp))
            if (summary == null && keys.isNotEmpty()) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
            } else if (summary != null) {
                val text = if (summary.ok) {
                    summary.latencyMs?.let { "${it}ms" } ?: "ok"
                } else {
                    stringResource(id = R.string.patch_update_mirror_test_failed)
                }
                Text(
                    text = text,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (summary.ok) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.End,
                    modifier = Modifier.widthIn(min = 64.dp, max = 140.dp)
                )
            }
        }
    }

    SettingsAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(id = R.string.select_download_source)) },
        text = {
            Column {
                Text(
                    stringResource(id = R.string.patch_update_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                LazyColumn {
                    items(orderedKeys) { name ->
                        val summary = probeResults[name]
                        val title =
                            if (name == "GitHub") {
                                stringResource(id = R.string.github_source)
                            } else {
                                stringResource(id = R.string.mirror_download, name)
                            }
                        val desc =
                            if (name == "GitHub") {
                                stringResource(id = R.string.github_source_desc)
                            } else {
                                stringResource(id = R.string.china_mirror_desc)
                            }
                        val icon = if (name == "GitHub") Icons.Default.Language else Icons.Default.Storage
                        val enabled = summary?.ok == true
                        MirrorSourceRow(
                            title = title,
                            desc = desc,
                            icon = icon,
                            summary = summary,
                            enabled = enabled,
                            onClick = { onDownload(name) }
                        )
                    }
                }
            }
        },
        orbitScrollable = false,
        confirmButton = {
            if (allFailed && onFullApk != null) {
                SettingsDialogButton(onClick = onFullApk) {
                    Text(stringResource(id = R.string.patch_update_use_full))
                }
            } else {
                SettingsDialogButton(onClick = { autoSelect() }, enabled = autoEnabled) {
                    Text(stringResource(id = R.string.auto_select))
                }
            }
        },
        dismissButton = {
            SettingsDialogTextButton(onClick = onDismiss) {
                Text(stringResource(id = R.string.cancel))
            }
        }
    )
}
