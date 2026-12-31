package com.tyranor.next.ui.settings

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.tyranor.next.R
import com.tyranor.next.core.engine.ocs2.Ocs2GameKey
import com.tyranor.next.core.engine.ocs2.Ocs2GameKeyError
import com.tyranor.next.core.engine.ocs2.Ocs2GameKeyKind
import com.tyranor.next.core.engine.ocs2.Ocs2GameKeyResult
import com.tyranor.next.core.engine.ocs2.Ocs2GameKeyState
import com.tyranor.next.core.game.model.GamePathUtils
import com.tyranor.next.core.game.model.ScanGame
import com.tyranor.next.ui.common.AppAlertDialog
import com.tyranor.next.ui.common.AppRadioRow
import com.tyranor.next.ui.common.AppInputField
import com.tyranor.next.ui.common.ArrowPreference
import com.tyranor.next.ui.common.DialogActionButton
import com.tyranor.next.ui.common.DialogActionRole
import com.tyranor.next.ui.common.NoIndication
import com.tyranor.next.ui.common.motion.shakeOnTrigger
import com.tyranor.next.ui.common.notice.AppNotice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * CatSystem2 单游戏的封包密钥。密钥就是游戏目录里的 `game-key.json`，由 OCS2 直接读取，
 * 所以在弹窗内保存即写入文件，不参与页面顶部的「保存」。
 */
@Composable
internal fun Ocs2GameKeySettings(game: ScanGame) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var directory by remember(game.uri) { mutableStateOf<File?>(null) }
    // null = 还在读取
    var state by remember(game.uri) { mutableStateOf<Ocs2GameKeyState?>(null) }
    var unavailable by remember(game.uri) { mutableStateOf(false) }
    var editing by remember(game.uri) { mutableStateOf(false) }
    var busy by remember(game.uri) { mutableStateOf(false) }
    LaunchedEffect(game.uri) {
        val resolved = withContext(Dispatchers.IO) {
            GamePathUtils.resolveLocalDirectory(context, game.uri, allowSafOnly = false)?.let(::File)
                ?.let { it to Ocs2GameKey.read(it) }
        }
        directory = resolved?.first
        state = resolved?.second
        unavailable = resolved == null
    }

    fun apply(successMessage: Int, action: (File) -> Ocs2GameKeyResult) {
        val target = directory ?: return
        if (busy) return
        busy = true
        scope.launch {
            try {
                val (result, updated) = withContext(Dispatchers.IO) { action(target) to Ocs2GameKey.read(target) }
                state = updated
                val (message, kind) = when (result) {
                    Ocs2GameKeyResult.Success -> successMessage to AppNotice.Kind.Success
                    is Ocs2GameKeyResult.Failed -> result.error.messageRes() to AppNotice.Kind.Failure
                }
                if (result == Ocs2GameKeyResult.Success) editing = false
                AppNotice.makeText(context, message, android.widget.Toast.LENGTH_SHORT, kind).show()
            } finally {
                busy = false
            }
        }
    }

    // 读不了时按无法访问处理，不让用户去改一份不知道内容的文件。
    val current = state.takeUnless { it == Ocs2GameKeyState.Unreadable }
    ArrowPreference(
        title = stringResource(
            if (current == null || current == Ocs2GameKeyState.Missing) R.string.ocs2_game_key_create else R.string.ocs2_game_key_edit,
        ),
        summary = stringResource(
            when {
                unavailable || state == Ocs2GameKeyState.Unreadable -> R.string.ocs2_game_key_unavailable
                current == null -> R.string.common_loading
                current == Ocs2GameKeyState.Missing -> R.string.ocs2_game_key_missing
                current == Ocs2GameKeyState.Invalid -> R.string.ocs2_game_key_invalid
                else -> R.string.ocs2_game_key_present
            },
        ),
        // 写入期间不能重新打开，否则完成时会关掉新弹窗并丢掉草稿。
        enabled = current != null && !busy,
        onClick = { editing = true },
    )
    Text(
        stringResource(R.string.ocs2_game_key_note),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
    )
    if (editing && current != null) {
        Ocs2GameKeyDialog(
            current = current,
            busy = busy,
            onDismiss = { editing = false },
            onSave = { kind, value, fwpKey ->
                apply(R.string.ocs2_game_key_saved) { Ocs2GameKey.write(it, kind, value, fwpKey) }
            },
            onDelete = { apply(R.string.ocs2_game_key_deleted, Ocs2GameKey::delete) },
        )
    }
}

private fun Ocs2GameKeyError.messageRes(): Int = when (this) {
    Ocs2GameKeyError.INVALID_VALUE -> R.string.ocs2_game_key_value_invalid
    Ocs2GameKeyError.ACCESS_DENIED -> R.string.ocs2_game_key_unavailable
    Ocs2GameKeyError.IO -> R.string.ocs2_game_key_write_failed
}

@Composable
private fun Ocs2GameKeyDialog(
    current: Ocs2GameKeyState,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSave: (Ocs2GameKeyKind?, String, String?) -> Unit,
    onDelete: () -> Unit,
) {
    val present = current as? Ocs2GameKeyState.Present
    // 密钥只留在内存里，不写入可保存的界面状态。
    var kind by remember { mutableStateOf(present?.kind ?: Ocs2GameKeyKind.NAME_SEED) }
    var text by remember { mutableStateOf(present?.value.orEmpty()) }
    var password by remember { mutableStateOf(present?.fwpKey.orEmpty()) }
    var passwordRejects by remember { mutableIntStateOf(0) }
    var rejects by remember { mutableIntStateOf(0) }
    // 口令首尾的空格也是密钥的一部分，只清理 seed。
    val value = if (kind == Ocs2GameKeyKind.NAME_SEED) text.trim() else text
    val nameKind = kind.takeIf { text.isNotEmpty() }
    val fwpKey = password.takeIf { it.isNotEmpty() }
    val valid = Ocs2GameKey.canSave(nameKind, value, fwpKey)
    val invalidPassword = fwpKey != null && !Ocs2GameKey.isValidFwpKey(fwpKey)
    // 两个字段各自判断；都合法却仍不能保存，说明口令过长、合并后超出文件大小上限
    val invalidKey = nameKind != null && (!Ocs2GameKey.isValid(nameKind, value) || (!valid && !invalidPassword))
    val passwordLabel = stringResource(R.string.ocs2_game_key_fwp)
    fun submit() {
        if (busy) return
        if (valid) {
            onSave(nameKind, value, fwpKey)
        } else {
            if (invalidPassword) passwordRejects++
            if (invalidKey || !invalidPassword) rejects++
        }
    }
    val fieldLabel = stringResource(
        if (kind == Ocs2GameKeyKind.NAME_SEED) R.string.ocs2_game_key_seed else R.string.ocs2_game_key_passphrase,
    )
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                stringResource(if (current == Ocs2GameKeyState.Missing) R.string.ocs2_game_key_create else R.string.ocs2_game_key_edit),
                style = MaterialTheme.typography.titleMedium,
            )
        },
        textScrollEnabled = true,
        text = {
            CompositionLocalProvider(LocalIndication provides NoIndication) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AppRadioRow(
                        selected = kind == Ocs2GameKeyKind.NAME_SEED,
                        label = stringResource(R.string.ocs2_game_key_seed),
                        onClick = { if (!busy) kind = Ocs2GameKeyKind.NAME_SEED },
                    )
                    AppRadioRow(
                        selected = kind == Ocs2GameKeyKind.PASSPHRASE,
                        label = stringResource(R.string.ocs2_game_key_passphrase),
                        onClick = { if (!busy) kind = Ocs2GameKeyKind.PASSPHRASE },
                    )
                    AppInputField(
                        value = text,
                        onValueChange = { if (!busy) text = it },
                        onSubmit = ::submit,
                        leadingIcon = painterResource(R.drawable.ic_sheet_rename),
                        label = fieldLabel,
                        imeAction = ImeAction.Done,
                        textStyle = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.shakeOnTrigger(rejects),
                        isError = invalidKey,
                    )
                    Text(
                        stringResource(
                            if (kind == Ocs2GameKeyKind.NAME_SEED) {
                                R.string.ocs2_game_key_seed_hint
                            } else {
                                R.string.ocs2_game_key_passphrase_hint
                            },
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (invalidKey) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    Text(passwordLabel, style = MaterialTheme.typography.bodyMedium)
                    AppInputField(
                        modifier = Modifier.shakeOnTrigger(passwordRejects),
                        isError = invalidPassword,
                        value = password,
                        onValueChange = { if (!busy) password = it },
                        onSubmit = ::submit,
                        leadingIcon = painterResource(R.drawable.ic_sheet_rename),
                        label = passwordLabel,
                        imeAction = ImeAction.Done,
                        keyboardType = KeyboardType.Password,
                        autofillContentType = ContentType.Password,
                        visualTransformation = PasswordVisualTransformation(),
                        textStyle = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        stringResource(R.string.ocs2_game_key_fwp_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (invalidPassword) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        actions = buildList {
            add(
                DialogActionButton(
                    stringResource(R.string.common_save),
                    DialogActionRole.Primary,
                    enabled = valid && !busy,
                ) { submit() },
            )
            if (current != Ocs2GameKeyState.Missing) {
                add(
                    DialogActionButton(
                        stringResource(R.string.common_delete),
                        DialogActionRole.Danger,
                        enabled = !busy,
                    ) { onDelete() },
                )
            }
            add(DialogActionButton(stringResource(R.string.common_cancel), DialogActionRole.Cancel) { onDismiss() })
        },
    )
}
