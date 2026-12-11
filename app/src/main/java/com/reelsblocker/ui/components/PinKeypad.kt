package com.reelsblocker.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.reelsblocker.security.PinManager

/**
 * Masked PIN keypad. Shows only filled/empty dots; the digits live in the ViewModel's
 * PinBuffer. No system keyboard is used, so no keyboard app ever sees the PIN.
 */
@Composable
fun PinKeypad(
    length: Int,
    busy: Boolean,
    submitLabel: String,
    onDigit: (Char) -> Unit,
    onBackspace: () -> Unit,
    onSubmit: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        PinDots(length)
        val rows = listOf(listOf('1', '2', '3'), listOf('4', '5', '6'), listOf('7', '8', '9'))
        rows.forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                row.forEach { digit -> DigitKey(digit, enabled = !busy, onClick = { onDigit(digit) }) }
            }
        }
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(
                onClick = onBackspace,
                enabled = !busy && length > 0,
                modifier = Modifier
                    .size(KEY_SIZE)
                    .semantics { contentDescription = "Delete digit" },
            ) {
                Text("⌫", style = MaterialTheme.typography.titleLarge)
            }
            DigitKey('0', enabled = !busy, onClick = { onDigit('0') })
            Box(modifier = Modifier.size(KEY_SIZE), contentAlignment = Alignment.Center) {
                if (busy) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                } else {
                    TextButton(
                        onClick = onSubmit,
                        enabled = length >= PinManager.MIN_PIN_LENGTH,
                        modifier = Modifier.size(KEY_SIZE),
                    ) {
                        Text(submitLabel, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}

@Composable
private fun PinDots(length: Int) {
    val slots = maxOf(PinManager.MIN_PIN_LENGTH, length)
    val dots = buildString {
        repeat(length) { append('●') }
        repeat(slots - length) { append('○') }
    }
    Text(
        text = dots,
        style = MaterialTheme.typography.headlineSmall,
        modifier = Modifier
            .height(40.dp)
            .semantics { contentDescription = "$length digits entered" },
    )
}

@Composable
private fun DigitKey(digit: Char, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        modifier = Modifier.size(KEY_SIZE),
    ) {
        Text(digit.toString(), style = MaterialTheme.typography.titleLarge)
    }
}

private val KEY_SIZE = 64.dp
