package moe.chenxy.huaweipods.ui.dialogs

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import moe.chenxy.huaweipods.R
import moe.chenxy.huaweipods.l2hc.HvsAssetPackPolicy
import moe.chenxy.huaweipods.l2hc.HvsRuntimeStatus
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.LinearProgressIndicator
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun HvsAssetPackDialog(
    show: Boolean,
    diskStatus: HvsAssetPackPolicy.HvsDiskStatus?,
    runtimeStatus: HvsRuntimeStatus,
    urlInput: String,
    onUrlInputChange: (String) -> Unit,
    busy: Boolean,
    progress: Float?,
    statusMessage: String?,
    onImportZip: () -> Unit,
    onDownloadFromUrl: () -> Unit,
    onRemove: () -> Unit,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!show) return

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .clip(RoundedCornerShape(24.dp))
                .background(MiuixTheme.colorScheme.surfaceContainer)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.l2hc_hvs_pack_title),
                style = MiuixTheme.textStyles.title4,
                fontWeight = FontWeight.SemiBold,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = stringResource(R.string.l2hc_hvs_pack_desc),
                style = MiuixTheme.textStyles.body2,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(MiuixTheme.colorScheme.surface)
                    .padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val diskLine = when {
                    diskStatus == null -> stringResource(R.string.l2hc_hvs_status_checking)
                    !diskStatus.rootAvailable -> stringResource(R.string.l2hc_hvs_status_no_root)
                    diskStatus.isComplete -> stringResource(
                        R.string.l2hc_hvs_status_ready_detail,
                        diskStatus.hvsFileCount,
                        HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES.size,
                    )
                    diskStatus.isPartiallyInstalled -> stringResource(
                        R.string.l2hc_hvs_status_incomplete_detail,
                        if (diskStatus.soExists) 1 else 0,
                        diskStatus.hvsFileCount,
                        HvsAssetPackPolicy.REQUIRED_HVS_ASSET_FILES.size,
                    )
                    else -> stringResource(R.string.l2hc_hvs_status_missing)
                }
                Text(
                    text = diskLine,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                if (diskStatus?.rootAvailable == true) {
                    Text(
                        text = stringResource(
                            if (diskStatus.l2hcExternalExists) {
                                R.string.l2hc_external_so_present
                            } else {
                                R.string.l2hc_external_so_absent
                            },
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
                if (runtimeStatus.received) {
                    Text(
                        text = stringResource(
                            R.string.l2hc_hvs_runtime_line,
                            if (runtimeStatus.active) {
                                stringResource(R.string.l2hc_hvs_runtime_active)
                            } else if (runtimeStatus.assetsReady) {
                                stringResource(R.string.l2hc_hvs_runtime_standby)
                            } else {
                                runtimeStatus.faultName.ifBlank { "MISSING" }
                            },
                        ),
                        style = MiuixTheme.textStyles.footnote1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }

            TextField(
                value = urlInput,
                onValueChange = onUrlInputChange,
                enabled = !busy,
                label = stringResource(R.string.l2hc_hvs_url_label),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            if (urlInput.trim() != HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL) {
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_reset_default_url),
                    enabled = !busy,
                    onClick = { onUrlInputChange(HvsAssetPackPolicy.DEFAULT_DOWNLOAD_URL) },
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            if (busy || !statusMessage.isNullOrBlank()) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (busy) {
                        if (progress != null) {
                            LinearProgressIndicator(
                                progress = progress,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                    if (!statusMessage.isNullOrBlank()) {
                        Text(
                            text = statusMessage,
                            style = MiuixTheme.textStyles.footnote1,
                            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_download_install),
                    enabled = !busy,
                    onClick = onDownloadFromUrl,
                    colors = ButtonDefaults.textButtonColorsPrimary(),
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_import_zip),
                    enabled = !busy,
                    onClick = onImportZip,
                    modifier = Modifier.weight(1f),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_remove),
                    enabled = !busy && (diskStatus?.isComplete == true || diskStatus?.isPartiallyInstalled == true),
                    onClick = onRemove,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_refresh),
                    enabled = !busy,
                    onClick = onRefresh,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = stringResource(R.string.l2hc_hvs_close),
                    enabled = !busy,
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}
