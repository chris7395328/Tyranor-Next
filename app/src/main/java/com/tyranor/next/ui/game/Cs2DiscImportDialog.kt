package com.tyranor.next.ui.game

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tyranor.next.R
import com.tyranor.next.core.engine.ocs2.Cs2DiscError
import com.tyranor.next.core.engine.ocs2.Cs2DiscOutcome
import com.tyranor.next.core.engine.ocs2.Cs2FwpRequirement
import com.tyranor.next.core.game.storage.AllFilesAccess
import com.tyranor.next.theme.MiuixSettingsTheme
import com.tyranor.next.ui.common.AppAlertDialog
import com.tyranor.next.ui.common.ByteFormats
import com.tyranor.next.ui.common.DialogActionButton
import com.tyranor.next.ui.common.DialogActionRole
import com.tyranor.next.ui.common.MotionLinearProgressIndicator

/** 「添加 CatSystem2 镜像」的进度与结果。提取期间只能取消，不能误触关闭。 */
@Composable
internal fun Cs2DiscImportDialog(viewModel: Cs2DiscImportViewModel, onScan: (Uri) -> Unit) {
    val state = viewModel.state
    if (state == Cs2DiscImportViewModel.State.Idle) return
    val context = LocalContext.current
    val working = state is Cs2DiscImportViewModel.State.Working
    val close = DialogActionButton(stringResource(R.string.common_close), DialogActionRole.Cancel) { viewModel.dismiss() }
    AppAlertDialog(
        onDismissRequest = viewModel::dismiss,
        dismissEnabled = !working,
        dismissEnabledNow = { viewModel.state !is Cs2DiscImportViewModel.State.Working },
        title = { Text(stringResource(R.string.game_add_cs2_disc), style = MaterialTheme.typography.titleMedium) },
        textScrollEnabled = true,
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (state) {
                    Cs2DiscImportViewModel.State.Idle -> Unit
                    is Cs2DiscImportViewModel.State.Working -> WorkingContent(state)
                    is Cs2DiscImportViewModel.State.Failed -> BodyText(stringResource(state.problem.messageRes()))
                    is Cs2DiscImportViewModel.State.Finished -> {
                        state.outcomes.forEach { OutcomeText(it) }
                        if (state.outcomes.any { it.folderName != null }) {
                            BodyText(stringResource(R.string.cs2_disc_scan_hint))
                        }
                    }
                }
            }
        },
        actions = when {
            working -> listOf(
                DialogActionButton(
                    stringResource(R.string.common_cancel),
                    DialogActionRole.Cancel,
                    closeBeforeClick = false,
                ) { viewModel.cancel() },
            )
            state is Cs2DiscImportViewModel.State.Finished && state.outcomes.any { it.folderName != null } -> listOf(
                DialogActionButton(
                    stringResource(R.string.cs2_disc_scan),
                    DialogActionRole.Primary,
                    closeBeforeClick = true,
                ) {
                    viewModel.dismiss()
                    onScan(state.directory)
                },
                close,
            )
            state is Cs2DiscImportViewModel.State.Failed &&
                state.problem == Cs2DiscImportViewModel.Problem.ALL_FILES_ACCESS -> listOf(
                DialogActionButton(
                    stringResource(R.string.archive_permission_grant),
                    DialogActionRole.Primary,
                    closeBeforeClick = true,
                ) {
                    viewModel.dismiss()
                    AllFilesAccess.openSettings(context)
                },
                close,
            )
            else -> listOf(close)
        },
    )
}

@Composable
private fun WorkingContent(state: Cs2DiscImportViewModel.State.Working) {
    val progress = state.progress
    // 进度条是 Miuix 组件，不套主题会退回默认蓝色。
    MiuixSettingsTheme {
        MotionLinearProgressIndicator(
            progress = progress?.let { if (it.totalBytes > 0) it.copiedBytes.toFloat() / it.totalBytes else 0f },
            modifier = Modifier.fillMaxWidth(),
        )
    }
    if (progress == null) {
        BodyText(stringResource(R.string.cs2_disc_checking))
    } else {
        BodyText(
            stringResource(R.string.cs2_disc_extracting, progress.imageIndex, progress.imageCount, progress.imageName),
            maxLines = 2,
        )
        BodyText(
            "${ByteFormats.formatBinarySize(progress.copiedBytes)} / ${ByteFormats.formatBinarySize(progress.totalBytes)}",
        )
    }
}

@Composable
private fun OutcomeText(outcome: Cs2DiscOutcome) {
    val error = outcome.error
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(outcome.imageName, style = MaterialTheme.typography.titleMedium)
        Text(
            if (error == null) {
                stringResource(R.string.cs2_disc_extracted, outcome.folderName.orEmpty())
            } else {
                stringResource(error.messageRes())
            },
            style = MaterialTheme.typography.bodyMedium,
            color = if (error == null) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
        )
        if (outcome.fwpRequirement == Cs2FwpRequirement.PASSWORD_AND_DLL) {
            BodyText(stringResource(R.string.cs2_disc_fwp_missing_dll))
        }
        if (outcome.fwpRequirement != null) BodyText(stringResource(R.string.cs2_disc_fwp_password))
    }
}

@Composable
private fun BodyText(text: String, maxLines: Int = Int.MAX_VALUE) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
    )
}

private fun Cs2DiscImportViewModel.Problem.messageRes(): Int = when (this) {
    Cs2DiscImportViewModel.Problem.ALL_FILES_ACCESS -> R.string.cs2_disc_error_permission
    Cs2DiscImportViewModel.Problem.DIRECTORY_UNAVAILABLE -> R.string.cs2_disc_error_directory
    Cs2DiscImportViewModel.Problem.NO_IMAGE -> R.string.cs2_disc_error_no_image
    Cs2DiscImportViewModel.Problem.BUSY -> R.string.archive_busy
    Cs2DiscImportViewModel.Problem.FAILED -> R.string.cs2_disc_error_io
}

private fun Cs2DiscError.messageRes(): Int = when (this) {
    Cs2DiscError.UNSUPPORTED_IMAGE -> R.string.cs2_disc_error_unsupported
    Cs2DiscError.NOT_CATSYSTEM2 -> R.string.cs2_disc_error_not_cs2
    Cs2DiscError.CORRUPTED -> R.string.cs2_disc_error_corrupted
    Cs2DiscError.TARGET_EXISTS -> R.string.cs2_disc_error_exists
    Cs2DiscError.NO_SPACE -> R.string.cs2_disc_error_space
    Cs2DiscError.IO -> R.string.cs2_disc_error_io
}
