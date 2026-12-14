package moe.chenxy.huaweipods.ui.pages

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.ui.dialogs.ReleaseNotesMarkdown
import moe.chenxy.huaweipods.update.GitHubRelease
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ChangelogPage(
    releases: List<GitHubRelease>,
    loading: Boolean,
    errorMessage: String?,
    currentVersionCode: Long,
    onRetry: () -> Unit,
    onOpenReleasesInBrowser: () -> Unit,
    onSelectUpdateRelease: (GitHubRelease) -> Unit,
    onOpenReleasePage: (String) -> Unit,
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
) {
    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 16.dp,
            top = contentPadding.calculateTopPadding() + 12.dp,
            end = 16.dp,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        when {
            loading && releases.isEmpty() -> {
                item(key = "changelogLoading") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 18.dp, vertical = 22.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            InfiniteProgressIndicator(
                                color = MiuixTheme.colorScheme.primary,
                                size = 22.dp,
                            )
                            Text(
                                text = stringResource(R.string.changelog_loading),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body2,
                            )
                        }
                    }
                }
            }

            errorMessage != null && releases.isEmpty() -> {
                item(key = "changelogError") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.changelog_load_failed),
                                color = MiuixTheme.colorScheme.onSurface,
                                style = MiuixTheme.textStyles.headline1,
                            )
                            Text(
                                text = errorMessage,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body2,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                TextButton(
                                    text = stringResource(R.string.changelog_open_in_browser),
                                    onClick = onOpenReleasesInBrowser,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp),
                                )
                                TextButton(
                                    text = stringResource(R.string.changelog_retry),
                                    onClick = onRetry,
                                    modifier = Modifier
                                        .weight(1f)
                                        .heightIn(min = 44.dp),
                                    colors = ButtonDefaults.textButtonColorsPrimary(),
                                )
                            }
                        }
                    }
                }
            }

            releases.isEmpty() -> {
                item(key = "changelogEmpty") {
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.changelog_empty),
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                style = MiuixTheme.textStyles.body2,
                            )
                            TextButton(
                                text = stringResource(R.string.changelog_open_in_browser),
                                onClick = onOpenReleasesInBrowser,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 44.dp),
                            )
                        }
                    }
                }
            }

            else -> {
                items(items = releases, key = { it.tag }) { release ->
                    ChangelogReleaseCard(
                        release = release,
                        isCurrent = release.versionCode == currentVersionCode,
                        isNewer = release.versionCode > currentVersionCode,
                        onDownload = { onSelectUpdateRelease(release) },
                        onOpenReleasePage = { onOpenReleasePage(release.releaseUrl) },
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ChangelogReleaseCard(
    release: GitHubRelease,
    isCurrent: Boolean,
    isNewer: Boolean,
    onDownload: () -> Unit,
    onOpenReleasePage: () -> Unit,
) {
    val notes = release.changelog.trim().ifEmpty {
        stringResource(R.string.update_release_notes_empty)
    }
    val publishedDate = release.publishedAt.takeIf { it.length >= 10 }?.substring(0, 10)

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "${release.versionName} (${release.versionCode})",
                    color = MiuixTheme.colorScheme.onSurface,
                    style = MiuixTheme.textStyles.headline1.copy(
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                )
                if (publishedDate != null) {
                    Text(
                        text = publishedDate,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        style = MiuixTheme.textStyles.body2,
                    )
                }
            }

            if (isCurrent || release.isPrerelease || isNewer) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isCurrent) {
                        ReleaseBadge(
                            label = stringResource(R.string.changelog_badge_current),
                            color = MiuixTheme.colorScheme.primary,
                        )
                    }
                    if (isNewer) {
                        ReleaseBadge(
                            label = stringResource(R.string.changelog_badge_new),
                            color = Color(0xFF34C759),
                        )
                    }
                    if (release.isPrerelease) {
                        ReleaseBadge(
                            label = stringResource(R.string.changelog_badge_prerelease),
                            color = Color(0xFFE67C00),
                        )
                    }
                }
            }

            ReleaseNotesMarkdown(
                markdown = notes,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isNewer && !release.apkDownloadUrl.isNullOrBlank()) {
                    TextButton(
                        text = stringResource(R.string.changelog_download_version),
                        onClick = onDownload,
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 42.dp),
                        colors = ButtonDefaults.textButtonColorsPrimary(),
                    )
                }
                TextButton(
                    text = stringResource(R.string.changelog_view_release),
                    onClick = onOpenReleasePage,
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 42.dp),
                )
            }
        }
    }
}

@Composable
private fun ReleaseBadge(
    label: String,
    color: Color,
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 10.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = color,
            style = MiuixTheme.textStyles.body2.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
            ),
        )
    }
}
