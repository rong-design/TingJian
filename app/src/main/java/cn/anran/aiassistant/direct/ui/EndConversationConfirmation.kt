package cn.anran.aiassistant.direct.ui

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester

@Composable
internal fun EndConversationConfirmation(
    returnsToSensing: Boolean,
    onContinue: () -> Unit,
    onSave: () -> Unit,
) {
    val continueFocus = remember { FocusRequester() }
    AlertDialog(
        onDismissRequest = onContinue,
        title = { Text("结束当前对话？") },
        text = {
            Text(if (returnsToSensing) "录音保存到历史后，将回到智能感知。"
                else "录音保存到历史后，将回到待机并释放麦克风。")
        },
        confirmButton = {
            Button(onClick = onContinue, modifier = Modifier.focusRequester(continueFocus)) {
                Text("继续对话")
            }
            LaunchedEffect(Unit) { continueFocus.requestFocus() }
        },
        dismissButton = { TextButton(onClick = onSave) { Text("保存并结束") } },
    )
}
