package top.mcly99.dl.ui.components

/**
 * 「局域网传输」页的问号弹窗：把最常见的连不上原因和放行命令直接写在应用里。
 *
 * 起因是一次真实排障：Mac 能看到 Windows、Windows 看不到 Mac，代码两端完全对称，
 * 最后定位到 Windows 防火墙默认丢弃入站 UDP 9876 广播 —— 但用户没有任何入口能知道
 * 「要放行 UDP 9876」。这里把结论变成可复制的命令，省掉一次翻 README。
 *
 * 文案与命令来自 [top.mcly99.dl.theme.LanHelpStrings]（纯数据，含中英双语），本文件只负责渲染
 * 与复制剪贴板，不含任何网络判断逻辑。KtDownload 自有实现。
 */

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import top.mcly99.dl.theme.FlowDownColors
import top.mcly99.dl.theme.LanHelpItem
import top.mcly99.dl.theme.LanHelpStrings
import top.mcly99.dl.utils.AppConstants
import top.mcly99.dl.utils.copyTextToClipboard

@Composable
fun LanHelpDialog(
    strings: LanHelpStrings,
    onDismiss: () -> Unit,
) {
    // 复制反馈按「命令原文」记，同一条命令复制后变绿，1.5 秒后复原
    var copied by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(copied) {
        if (copied != null) {
            delay(AppConstants.COPY_FEEDBACK_MS)
            copied = null
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(strings.title, color = FlowDownColors.Foreground) },
        text = {
            Column(
                Modifier
                    .widthIn(min = 460.dp)
                    .heightIn(max = 460.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    strings.intro,
                    style = MaterialTheme.typography.bodySmall,
                    color = FlowDownColors.MutedForeground,
                )
                Spacer(Modifier.height(12.dp))
                strings.items.forEachIndexed { index, item ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 10.dp),
                            color = FlowDownColors.MutedForeground.copy(alpha = 0.25f),
                        )
                    }
                    LanHelpItemRow(
                        item = item,
                        strings = strings,
                        copied = copied,
                        onCopy = { copied = it },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(strings.close) }
        },
        containerColor = FlowDownColors.Card,
        titleContentColor = FlowDownColors.Foreground,
        textContentColor = FlowDownColors.MutedForeground,
    )
}

@Composable
private fun LanHelpItemRow(
    item: LanHelpItem,
    strings: LanHelpStrings,
    copied: String?,
    onCopy: (String) -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Text(item.question, style = MaterialTheme.typography.titleSmall, color = FlowDownColors.Primary)
        Spacer(Modifier.height(4.dp))
        Text(item.answer, style = MaterialTheme.typography.bodySmall, color = FlowDownColors.Foreground)
        if (item.commands.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                strings.commandHint,
                style = MaterialTheme.typography.labelSmall,
                color = FlowDownColors.MutedForeground,
            )
            Spacer(Modifier.height(4.dp))
            item.commands.forEach { command ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
                    shape = RoundedCornerShape(6.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = FlowDownColors.Muted.copy(alpha = 0.3f),
                    ),
                ) {
                    Row(
                        Modifier.padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // 命令用等宽字体：防火墙规则很长，比例字体换行后很难核对参数
                        Text(
                            command,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = FontFamily.Monospace,
                            color = FlowDownColors.Foreground,
                        )
                        IconButton(
                            onClick = {
                                copyTextToClipboard(command)
                                onCopy(command)
                            },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                if (copied == command) Icons.Default.CheckCircle else Icons.Default.ContentCopy,
                                contentDescription = if (copied == command) strings.copiedCommand else strings.copyCommand,
                                tint = if (copied == command) FlowDownColors.Green else FlowDownColors.MutedForeground,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}
