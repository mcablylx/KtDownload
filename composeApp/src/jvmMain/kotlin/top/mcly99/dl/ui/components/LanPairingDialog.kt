package top.mcly99.dl.ui.components

/**
 * 发送前的配对码输入框。
 *
 * 只有对方广播里声明「接收需要配对」时才会弹出来；对方关掉了开关就不会弹，
 * 直接发。输入限制成 6 位数字，与接收端生成的配对码形态一致，避免用户输错格式后
 * 只得到一句「传输失败」。
 */

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import top.mcly99.dl.theme.FlowDownColors
import top.mcly99.dl.theme.LanTokenStrings
import top.mcly99.dl.utils.AppConstants

@Composable
fun LanPairingDialog(
    strings: LanTokenStrings,
    deviceName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    val valid = code.length == AppConstants.PAIRING_CODE_LENGTH && code.all { it.isDigit() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.dialogTitle, color = FlowDownColors.Foreground) },
        text = {
            Column(Modifier.widthIn(min = 380.dp)) {
                Text(
                    strings.dialogDesc(deviceName),
                    style = MaterialTheme.typography.bodySmall,
                    color = FlowDownColors.MutedForeground,
                )
                Spacer(Modifier.height(10.dp))
                CompactTextField(
                    value = code,
                    onValueChange = { input ->
                        code = input.filter { it.isDigit() }.take(AppConstants.PAIRING_CODE_LENGTH)
                    },
                    placeholder = strings.dialogPlaceholder,
                    modifier = Modifier.fillMaxWidth(),
                    onSubmit = { if (valid) onConfirm(code) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(code) }, enabled = valid) {
                Text(strings.dialogConfirm)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(strings.dialogCancel) }
        },
        containerColor = FlowDownColors.Card,
        titleContentColor = FlowDownColors.Foreground,
        textContentColor = FlowDownColors.MutedForeground,
    )
}
