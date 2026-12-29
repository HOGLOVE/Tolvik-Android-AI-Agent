package com.mobileagent.ui.settings.screens

import com.mobileagent.ui.panels.AppAlertDialog
import com.mobileagent.ui.panels.AppDialogConfirmButton
import com.mobileagent.ui.panels.AppDialogDismissButton
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.mobileagent.R
import com.mobileagent.ui.theme.Spacing

/**
 * 备份口令对话框（B1 / S3）。两种模式共用一个组件，避免两份几乎相同的 UI：
 *
 * - [BackupPassphraseMode.Export]：设口令 + 确认口令，两次不一致就地报错、不关闭。留空则走「不加密导出」，
 *   此时额外要求一次二次确认——明文备份里是全部会话正文，误触代价太高。
 * - [BackupPassphraseMode.Import]：只输一次口令，没有确认框（用户手上只有一份文件，抄错只能重输）。
 *
 * 口令用 `CharArray` 传递而不是 `String`：String 不可主动擦除，会长期留在堆里。
 */
@Composable
fun BackupPassphraseDialog(
    mode: BackupPassphraseMode,
    onDismiss: () -> Unit,
    onConfirm: (CharArray?) -> Unit
) {
    var passphrase by remember { mutableStateOf("") }
    var confirm by remember { mutableStateOf("") }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    // 留空导出时的二次确认：第一次点「导出」只切到确认态，不直接写文件。
    var plaintextWarning by remember { mutableStateOf(false) }

    val title = when {
        mode == BackupPassphraseMode.Export && plaintextWarning -> stringResource(R.string.backup_plain_confirm_title)
        mode == BackupPassphraseMode.Export -> stringResource(R.string.backup_set_passphrase)
        else -> stringResource(R.string.backup_enter_passphrase)
    }

    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (mode == BackupPassphraseMode.Export && plaintextWarning) {
                    Text(
                        text = stringResource(R.string.backup_plain_confirm_message),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                    return@Column
                }

                Text(
                    text = if (mode == BackupPassphraseMode.Export) {
                        stringResource(R.string.backup_passphrase_hint)
                    } else {
                        stringResource(R.string.backup_enter_passphrase_hint)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                OutlinedTextField(
                    value = passphrase,
                    onValueChange = { passphrase = it; errorRes = null },
                    singleLine = true,
                    label = { Text(stringResource(R.string.backup_passphrase_label)) },
                    visualTransformation = PasswordVisualTransformation(),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Spacing.md)
                )

                if (mode == BackupPassphraseMode.Export) {
                    OutlinedTextField(
                        value = confirm,
                        onValueChange = { confirm = it; errorRes = null },
                        singleLine = true,
                        label = { Text(stringResource(R.string.backup_passphrase_confirm_label)) },
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = Spacing.sm)
                    )
                }

                errorRes?.let {
                    Spacer(Modifier.height(Spacing.sm))
                    Text(
                        text = stringResource(it),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        },
        confirmButton = {
            if (mode == BackupPassphraseMode.Export && plaintextWarning) {
                AppDialogConfirmButton(onClick = { onConfirm(null) }) {
                    Text(stringResource(R.string.backup_plain_confirm_action))
                }
            } else if (mode == BackupPassphraseMode.Export && passphrase.isEmpty()) {
                // 留空 = 想导出明文：先切到二次确认，不直接写文件
                AppDialogConfirmButton(onClick = { plaintextWarning = true }) {
                    Text(stringResource(R.string.backup_export_without_encryption))
                }
            } else {
                AppDialogConfirmButton(
                    onClick = {
                        if (mode == BackupPassphraseMode.Export) {
                            if (passphrase != confirm) {
                                errorRes = R.string.backup_passphrase_mismatch
                            } else {
                                onConfirm(passphrase.toCharArray())
                            }
                        } else {
                            if (passphrase.isEmpty()) {
                                errorRes = R.string.backup_passphrase_empty
                            } else {
                                onConfirm(passphrase.toCharArray())
                            }
                        }
                    }
                ) {
                    Text(
                        stringResource(
                            if (mode == BackupPassphraseMode.Export) R.string.backup_export else R.string.chat_confirm
                        )
                    )
                }
            }
        },
        dismissButton = {
            AppDialogDismissButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** 口令对话框的两种用途。 */
enum class BackupPassphraseMode { Export, Import }
