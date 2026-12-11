package com.reelsblocker.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.reelsblocker.ble.BleApprovalGate
import com.reelsblocker.ble.PendingBleCommand

/**
 * Owner Approval Gate, in-app variant. Runs in a SecureDialog (FLAG_SECURE, hidden overlays,
 * obscured touches dropped). Dismissing it does nothing: the request then expires after 30 s.
 */
@Composable
fun PendingApprovalDialog(
    request: PendingBleCommand,
    nowElapsedMs: Long,
    onApprove: () -> Unit,
    onDeny: () -> Unit,
) {
    val remainingMs = (request.expiresAtElapsedMs - nowElapsedMs).coerceAtLeast(0L)
    val remainingSeconds = (remainingMs + 999L) / 1000L
    SecureDialog(title = "Request from ${request.friendName}", onDismissRequest = {}) {
        Text(
            "${request.friendName} wants to ${request.description}.",
            style = MaterialTheme.typography.bodyLarge,
        )
        Text(
            "Only approve if you expected this. Expires in ${remainingSeconds}s.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        LinearProgressIndicator(
            progress = { remainingMs.toFloat() / BleApprovalGate.APPROVAL_WINDOW_MS.toFloat() },
            modifier = Modifier.fillMaxWidth(),
        )
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, androidx.compose.ui.Alignment.End)) {
            OutlinedButton(onClick = onDeny) { Text("Deny") }
            Button(onClick = onApprove, enabled = remainingMs > 0L) { Text("Approve") }
        }
    }
}
