package com.reelsblocker.ui.pairing

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * Split-screen mutual QR pairing: top half shows THIS phone's QR, bottom half scans the
 * friend's QR. The Safety Number confirmation replaces the scanner in the bottom half (rather
 * than covering the screen) so the friend can still scan this phone's QR at the same time.
 * Runs inside MainActivity, so FLAG_SECURE and overlay protection apply.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PairingScreen(
    cameraGranted: Boolean,
    onRequestCamera: () -> Unit,
    onPaired: (String) -> Unit,
    onClose: () -> Unit,
    viewModel: PairingViewModel = viewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val close = {
        viewModel.discard()
        onClose()
    }
    BackHandler(onBack = close)

    LaunchedEffect(state.stage) {
        if (state.stage == PairingStage.DONE) {
            viewModel.discard()
            onPaired(state.friendName ?: "friend")
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Add Friend (QR)") },
                actions = { TextButton(onClick = close) { Text("Close") } },
            )
        },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            when (state.stage) {
                PairingStage.NEED_NAME -> NamePrompt(
                    name = state.nameInput,
                    error = state.error,
                    onNameChange = viewModel::setNameInput,
                    onSave = viewModel::saveName,
                )

                PairingStage.UNAVAILABLE -> Text(
                    state.error ?: "Pairing is unavailable.",
                    color = MaterialTheme.colorScheme.error,
                )

                else -> {
                    // ---------------- top half: this phone's QR
                    Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        Column(
                            modifier = Modifier.fillMaxSize().padding(12.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Your friend scans this", style = MaterialTheme.typography.titleMedium)
                            val qr = state.qrText
                            if (qr == null) {
                                CircularProgressIndicator()
                            } else {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(Color.White)
                                        .padding(8.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    QrCodeImage(qr)
                                }
                                Text("Shown as “${state.myName}”", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }

                    // ---------------- bottom half: scanner or Safety Number confirmation
                    Card(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        when (state.stage) {
                            PairingStage.CONFIRM, PairingStage.SAVING -> SafetyNumberPanel(
                                friendName = state.friendName.orEmpty(),
                                safetyNumber = state.safetyNumber.orEmpty(),
                                saving = state.stage == PairingStage.SAVING,
                                onConfirm = viewModel::confirmSafetyNumber,
                                onReject = viewModel::rejectSafetyNumber,
                            )

                            else -> ScannerPanel(
                                cameraGranted = cameraGranted,
                                scanning = state.stage == PairingStage.SCANNING,
                                error = state.error,
                                onRequestCamera = onRequestCamera,
                                onScanned = viewModel::onQrScanned,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NamePrompt(name: String, error: String?, onNameChange: (String) -> Unit, onSave: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.widthIn(max = 520.dp)) {
        Text("What should your friend see?", style = MaterialTheme.typography.headlineSmall)
        Text(
            "Your name is shown on your friend's phone when you pair and when you send requests.",
            style = MaterialTheme.typography.bodyMedium,
        )
        OutlinedTextField(
            value = name,
            onValueChange = onNameChange,
            label = { Text("Your name") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        if (error != null) Text(error, color = MaterialTheme.colorScheme.error)
        Button(onClick = onSave, modifier = Modifier.fillMaxWidth()) { Text("Continue") }
    }
}

@Composable
private fun ScannerPanel(
    cameraGranted: Boolean,
    scanning: Boolean,
    error: String?,
    onRequestCamera: () -> Unit,
    onScanned: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Scan your friend's code", style = MaterialTheme.typography.titleMedium)
        if (!cameraGranted) {
            Text("Camera access is needed to scan your friend's QR code.", textAlign = TextAlign.Center)
            Button(onClick = onRequestCamera) { Text("Allow camera") }
        } else {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                QrScannerView(active = scanning, onScanned = onScanned, modifier = Modifier.fillMaxSize())
                if (!scanning) CircularProgressIndicator()
            }
        }
        if (error != null) {
            Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun SafetyNumberPanel(
    friendName: String,
    safetyNumber: String,
    saving: Boolean,
    onConfirm: () -> Unit,
    onReject: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Pair with $friendName?", style = MaterialTheme.typography.titleLarge)
        Text(
            "Verify this 6-digit code matches your friend's screen before saving",
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.bodyMedium,
        )
        Text(
            safetyNumber,
            fontSize = 40.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 4.sp,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onReject, enabled = !saving) { Text("Codes differ") }
            Button(onClick = onConfirm, enabled = !saving) {
                Text(if (saving) "Saving…" else "Codes Match — Save Friend")
            }
        }
    }
}
