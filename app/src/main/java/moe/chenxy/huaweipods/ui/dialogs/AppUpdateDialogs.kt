package moe.chenxy.huaweipods.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.io.File
import java.util.Locale
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.update.UpdateDownloadState
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun AvailableUpdateDialog(
    show: Boolean,
    currentVersion: String,
    latestVersion: String,
    releaseNotes: String,
    canDownloadInApp: Boolean = false,
    downloadState: UpdateDownloadState = UpdateDownloadState.Idle,
    onLater: () -> Unit,
    onStartDownload: () -> Unit = {},
    onInstallDownloaded: (File) -> Unit = {},
    onOpenRelease: () -> Unit,
) {
    val normalizedReleaseNotes = releaseNotes.trim()
    val displayedReleaseNotes = if (normalizedReleaseNotes.isEmpty()) {
        stringResource(R.string.update_release_notes_empty)
    } else {
        normalizedReleaseNotes
    }

    AppUpdatePlatformDialog(
        show = show,
        title = stringResource(R.string.update_available_title),
        summary = stringResource(
            R.string.update_available_summary,
            currentVersion,
            latestVersion,
        ),
        completed = false,
        onDismissRequest = onLater,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = stringResource(R.string.update_release_notes),
                color = MiuixTheme.colorScheme.onSurface,
                style = MiuixTheme.textStyles.headline1,
            )
            ReleaseNotesMarkdown(
                markdown = displayedReleaseNotes,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 220.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .padding(horizontal = 14.dp, vertical = 12.dp)
                    .verticalScroll(rememberScrollState()),
            )
            UpdateDownloadStatusSection(downloadState = downloadState)
            Text(
                text = stringResource(R.string.update_install_restart_hint),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.body2,
            )
        }

        val primaryText = when (downloadState) {
            is UpdateDownloadState.Downloading -> {
                if (downloadState.totalBytes > 0L) {
                    val percent = ((downloadState.downloadedBytes * 100L) / downloadState.totalBytes)
                        .toInt()
                        .coerceIn(0, 100)
                    stringResource(R.string.update_downloading, percent)
                } else {
                    stringResource(R.string.update_downloading_indeterminate)
                }
            }

            is UpdateDownloadState.Downloaded -> stringResource(R.string.update_install_now)
            is UpdateDownloadState.Failed -> stringResource(R.string.update_retry_download)
            UpdateDownloadState.Idle -> if (canDownloadInApp) {
                stringResource(R.string.update_download_now)
            } else {
                stringResource(R.string.update_go_to_release)
            }
        }
        val primaryEnabled = downloadState !is UpdateDownloadState.Downloading
        val onPrimary: () -> Unit = {
            when (downloadState) {
                is UpdateDownloadState.Downloading -> Unit
                is UpdateDownloadState.Downloaded -> onInstallDownloaded(downloadState.file)
                is UpdateDownloadState.Failed -> onStartDownload()
                UpdateDownloadState.Idle -> if (canDownloadInApp) onStartDownload() else onOpenRelease()
            }
        }

        UpdateDialogActions(
            primaryText = primaryText,
            primaryEnabled = primaryEnabled,
            onLater = onLater,
            onPrimary = onPrimary,
        )

        if (canDownloadInApp) {
            Text(
                text = stringResource(R.string.update_open_release_page),
                color = MiuixTheme.colorScheme.primary,
                style = MiuixTheme.textStyles.body2,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .clickable(onClick = onOpenRelease)
                    .padding(vertical = 6.dp),
            )
        }
    }
}

@Composable
private fun UpdateDownloadStatusSection(downloadState: UpdateDownloadState) {
    when (downloadState) {
        UpdateDownloadState.Idle -> Unit

        is UpdateDownloadState.Downloading -> {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (downloadState.totalBytes > 0L) {
                    val fraction = (downloadState.downloadedBytes.toFloat() / downloadState.totalBytes.toFloat())
                        .coerceIn(0f, 1f)
                    val percent = (fraction * 100f).toInt().coerceIn(0, 100)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.update_downloading, percent),
                            color = MiuixTheme.colorScheme.onSurface,
                            style = MiuixTheme.textStyles.body2,
                        )
                        Text(
                            text = stringResource(
                                R.string.update_download_progress_bytes,
                                formatMegabytes(downloadState.downloadedBytes),
                                formatMegabytes(downloadState.totalBytes),
                            ),
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp))
                            .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.12f)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxHeight()
                                .fillMaxWidth(fraction)
                                .clip(RoundedCornerShape(3.dp))
                                .background(MiuixTheme.colorScheme.primary),
                        )
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        InfiniteProgressIndicator(
                            color = MiuixTheme.colorScheme.primary,
                            size = 18.dp,
                        )
                        Text(
                            text = stringResource(R.string.update_downloading_indeterminate),
                            color = MiuixTheme.colorScheme.onSurface,
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                }
            }
        }

        is UpdateDownloadState.Downloaded -> {
            if (downloadState.needsPermission) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(MiuixTheme.colorScheme.primary.copy(alpha = 0.10f))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                ) {
                    Text(
                        text = stringResource(R.string.update_install_permission_hint),
                        color = MiuixTheme.colorScheme.primary,
                        style = MiuixTheme.textStyles.body2,
                    )
                }
            }
        }

        is UpdateDownloadState.Failed -> {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFFD93025).copy(alpha = 0.10f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(
                    text = stringResource(R.string.update_download_failed, downloadState.message),
                    color = Color(0xFFD93025),
                    style = MiuixTheme.textStyles.body2,
                )
            }
        }
    }
}

private fun formatMegabytes(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}

@Composable
fun UpdatedAppDialog(
    show: Boolean,
    versionName: String,
    onLater: () -> Unit,
    onRestartScope: () -> Unit,
) {
    AppUpdatePlatformDialog(
        show = show,
        title = stringResource(R.string.update_completed_title),
        summary = stringResource(R.string.update_completed_summary, versionName),
        completed = true,
        onDismissRequest = {},
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MiuixTheme.colorScheme.surface)
                .padding(horizontal = 14.dp, vertical = 12.dp),
        ) {
            Text(
                text = stringResource(R.string.update_restart_recommended),
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                style = MiuixTheme.textStyles.body2,
            )
        }
        UpdateDialogActions(
            primaryText = stringResource(R.string.update_restart_scope),
            onLater = onLater,
            onPrimary = onRestartScope,
        )
    }
}

@Composable
private fun AppUpdatePlatformDialog(
    show: Boolean,
    title: String,
    summary: String,
    completed: Boolean,
    onDismissRequest: () -> Unit,
    content: @Composable () -> Unit,
) {
    if (!show) return

    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 430.dp)
                    .clip(RoundedCornerShape(28.dp))
                    .background(MiuixTheme.colorScheme.surfaceContainer)
                    .padding(horizontal = 24.dp, vertical = 22.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    UpdateDialogLogo(completed = completed)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = title,
                            color = MiuixTheme.colorScheme.onSurface,
                            style = MiuixTheme.textStyles.headline1.copy(
                                fontSize = 24.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                        )
                        Text(
                            text = stringResource(R.string.app_name),
                            color = MiuixTheme.colorScheme.primary,
                            style = MiuixTheme.textStyles.body2,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.055f))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                ) {
                    Text(
                        text = summary,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2,
                    )
                }
                content()
            }
        }
    }
}

@Composable
private fun UpdateDialogLogo(completed: Boolean) {
    Box(modifier = Modifier.size(58.dp)) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(17.dp))
                .background(MiuixTheme.colorScheme.primary),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = null,
                modifier = Modifier.size(46.dp),
                colorFilter = ColorFilter.tint(Color.White),
            )
        }
        if (completed) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .size(23.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF34C759)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "✓",
                    color = Color.White,
                    style = MiuixTheme.textStyles.body2.copy(
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                )
            }
        }
    }
}

@Composable
private fun UpdateDialogActions(
    primaryText: String,
    primaryEnabled: Boolean = true,
    onLater: () -> Unit,
    onPrimary: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(
            text = stringResource(R.string.update_later),
            onClick = onLater,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
        )
        TextButton(
            text = primaryText,
            enabled = primaryEnabled,
            onClick = onPrimary,
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
            colors = ButtonDefaults.textButtonColorsPrimary(),
        )
    }
}
