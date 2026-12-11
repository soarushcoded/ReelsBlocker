package com.reelsblocker.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.reelsblocker.ui.LockChoice
import com.reelsblocker.ui.LockOptionsUi
import com.reelsblocker.ui.PinEntryUi
import com.reelsblocker.ui.PinStage

// ====================================================================== PIN dialogs

@Composable
fun UnlockPinDialog(
    entry: PinEntryUi,
    cooldownText: String?,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    SecureDialog(title = "Unlock with Friend PIN", onDismissRequest = onDismiss) {
        Text(
            "Ask a friend to enter their PIN. Any one of the configured Friend PINs unlocks.",
            style = MaterialTheme.typography.bodyMedium,
        )
        if (cooldownText != null) {
            Text(cooldownText, color = MaterialTheme.colorScheme.error)
        }
        ErrorText(entry.error)
        PinKeypad(
            length = entry.length,
            busy = entry.busy,
            submitLabel = "OK",
            onDigit = onDigit,
            onBackspace = onBackspace,
            onSubmit = onSubmit,
        )
        DialogButtons(dismissLabel = "Cancel", onDismiss = onDismiss, dismissEnabled = !entry.busy)
    }
}

/** Add (label + PIN + confirm) or Change (PIN + confirm) a Friend PIN. */
@Composable
fun FriendPinDialog(
    isChange: Boolean,
    friendLabel: String,
    entry: PinEntryUi,
    onLabelChange: (String) -> Unit,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val title = if (isChange) "Change PIN for $friendLabel" else "Add Friend PIN"
    SecureDialog(title = title, onDismissRequest = onDismiss) {
        if (!isChange) {
            OutlinedTextField(
                value = entry.label,
                onValueChange = onLabelChange,
                label = { Text("Friend's name") },
                singleLine = true,
                enabled = entry.stage == PinStage.ENTER && !entry.busy,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                supportingText = { Text("Shown in the app. Never the PIN.") },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Text(
            text = if (entry.stage == PinStage.ENTER) {
                "Hand the phone to your friend: they enter a 6–12 digit PIN only they know."
            } else {
                "Enter the same PIN again to confirm."
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        ErrorText(entry.error)
        PinKeypad(
            length = entry.length,
            busy = entry.busy,
            submitLabel = if (entry.stage == PinStage.ENTER) "Next" else "Save",
            onDigit = onDigit,
            onBackspace = onBackspace,
            onSubmit = onSubmit,
        )
        DialogButtons(dismissLabel = "Cancel", onDismiss = onDismiss, dismissEnabled = !entry.busy)
    }
}

// ====================================================================== lock options

@Composable
fun LockOptionsDialog(
    options: LockOptionsUi,
    onChoice: (LockChoice) -> Unit,
    onHoursChange: (String) -> Unit,
    onMinutesChange: (String) -> Unit,
    onQuickDuration: (Int) -> Unit,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "Lock Reels",
    footnote: String? = null,
    confirmLabelManual: String = "Lock now",
    confirmLabelTimed: String = "Start Timed Lock",
) {
    SecureDialog(title = title, onDismissRequest = onDismiss) {
        Column(modifier = Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            ChoiceRow(
                selected = options.choice == LockChoice.MANUAL,
                title = "Lock until unlocked manually",
                subtitle = "Stays locked until a friend enters their PIN.",
                onClick = { onChoice(LockChoice.MANUAL) },
            )
            ChoiceRow(
                selected = options.choice == LockChoice.TIMED,
                title = "Lock for custom time",
                subtitle = "Unlocks automatically when the timer ends (or earlier with a Friend PIN).",
                onClick = { onChoice(LockChoice.TIMED) },
            )
        }

        if (options.choice == LockChoice.TIMED) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                QUICK_DURATIONS.forEach { (label, minutes) ->
                    val selected = (options.hours.toIntOrNull() ?: 0) * 60 +
                        (options.minutes.toIntOrNull() ?: 0) == minutes
                    FilterChip(
                        selected = selected,
                        onClick = { onQuickDuration(minutes) },
                        label = { Text(label) },
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = options.hours,
                    onValueChange = onHoursChange,
                    label = { Text("Hours (0–168)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next),
                    modifier = Modifier.weight(1f),
                )
                OutlinedTextField(
                    value = options.minutes,
                    onValueChange = onMinutesChange,
                    label = { Text("Minutes (0–59)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                    modifier = Modifier.weight(1f),
                )
            }
        }

        Text(
            footnote ?: (
                "No PIN is needed to lock. Unlocking needs a Friend PIN" +
                    if (options.choice == LockChoice.TIMED) " or the timer ending." else "."
                ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        ErrorText(options.error)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, enabled = !options.busy) { Text("Cancel") }
            Button(onClick = onConfirm, enabled = !options.busy) {
                Text(if (options.choice == LockChoice.TIMED) confirmLabelTimed else confirmLabelManual)
            }
        }
    }
}

@Composable
private fun ChoiceRow(selected: Boolean, title: String, subtitle: String, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = selected, onClick = onClick, role = Role.RadioButton),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        RadioButton(selected = selected, onClick = null)
        Column {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// ====================================================================== confirmations

@Composable
fun ConfirmDialog(
    title: String,
    body: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    SecureDialog(title = title, onDismissRequest = onDismiss) {
        Text(body, style = MaterialTheme.typography.bodyMedium)
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            TextButton(onClick = onDismiss) { Text("Cancel") }
            Button(onClick = onConfirm) { Text(confirmLabel) }
        }
    }
}

// ====================================================================== shared bits

@Composable
private fun ErrorText(error: String?) {
    if (error != null) {
        Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun DialogButtons(dismissLabel: String, onDismiss: () -> Unit, dismissEnabled: Boolean) {
    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        TextButton(onClick = onDismiss, enabled = dismissEnabled) { Text(dismissLabel) }
    }
}

private val QUICK_DURATIONS: List<Pair<String, Int>> = listOf(
    "30m" to 30,
    "1h" to 60,
    "2h" to 120,
    "4h" to 240,
)
