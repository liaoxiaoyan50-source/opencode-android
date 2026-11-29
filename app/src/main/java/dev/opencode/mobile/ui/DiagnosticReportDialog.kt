package dev.opencode.mobile.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp

/**
 * Shows the complete diagnostic report, including the engine.log tail.
 * The content is scrollable and can be copied without truncation.
 */
@Composable
internal fun DiagnosticReportDialog(
    report: String,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("信息") },
        text = { DiagnosticReportContent(report) },
        confirmButton = {
            Row {
                TextButton(onClick = { clipboard.setText(AnnotatedString(report)) }) {
                    Text("复制完整报告")
                }
                TextButton(onClick = onDismiss) {
                    Text("关闭")
                }
            }
        },
    )
}

@Composable
internal fun DiagnosticReportContent(report: String) {
    Column(
        modifier = Modifier
            .heightIn(max = 520.dp)
            .verticalScroll(rememberScrollState()),
    ) {
        Text(report, fontFamily = FontFamily.Monospace)
    }
}
