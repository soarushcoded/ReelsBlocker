package com.reelsblocker.ui.pairing

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.reelsblocker.ble.PairingException
import com.reelsblocker.ble.PairingSecrets
import com.reelsblocker.ble.QrPairingCrypto
import com.reelsblocker.core.SafeLog
import com.reelsblocker.state.AppLockState
import com.reelsblocker.state.CommandResult
import com.reelsblocker.state.LocalIdentity
import com.reelsblocker.state.LockController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.GeneralSecurityException
import java.security.KeyPair

enum class PairingStage { LOADING, NEED_NAME, SCANNING, CONFIRM, SAVING, DONE, UNAVAILABLE }

/** Secret-free pairing screen state. The shared secret stays inside [PairingSecrets]. */
data class PairingUiState(
    val stage: PairingStage = PairingStage.LOADING,
    val myName: String = "",
    val nameInput: String = "",
    val qrText: String? = null,
    val friendName: String? = null,
    val safetyNumber: String? = null,
    val error: String? = null,
)

/**
 * Mutual X25519 QR pairing. A fresh ephemeral key pair is generated every time the screen
 * opens; the derived secret is persisted only after the owner confirms the Safety Number.
 */
class PairingViewModel(application: Application) : AndroidViewModel(application) {

    private val controller = LockController.getInstance(application)

    private val _state = MutableStateFlow(PairingUiState())
    val state: StateFlow<PairingUiState> = _state.asStateFlow()

    private var identity: LocalIdentity? = null
    private var keyPair: KeyPair? = null
    private var secrets: PairingSecrets? = null
    private var lastRejectedQr: String? = null

    init {
        viewModelScope.launch { loadIdentity() }
    }

    private suspend fun loadIdentity() {
        val id = controller.localIdentity()
        identity = id
        when {
            id == null -> _state.update {
                it.copy(stage = PairingStage.UNAVAILABLE, error = "Secure storage is unavailable.")
            }

            !controller.state.value.canManageFriends -> _state.update {
                it.copy(stage = PairingStage.UNAVAILABLE, error = "Must be Unlocked to pair a friend.")
            }

            id.name.isBlank() -> _state.update { it.copy(stage = PairingStage.NEED_NAME) }
            else -> startShowingQr(id)
        }
    }

    fun setNameInput(value: String) {
        _state.update { it.copy(nameInput = value.take(AppLockState.MAX_USER_NAME_LENGTH), error = null) }
    }

    fun saveName() {
        val name = _state.value.nameInput.trim()
        if (name.isEmpty()) {
            _state.update { it.copy(error = "Enter the name your friend should see.") }
            return
        }
        viewModelScope.launch {
            when (val result = controller.setUserName(name)) {
                CommandResult.Success -> loadIdentity()
                is CommandResult.Rejected -> _state.update { it.copy(error = result.reason.userMessage) }
            }
        }
    }

    private suspend fun startShowingQr(id: LocalIdentity) {
        try {
            val pair = withContext(Dispatchers.Default) { QrPairingCrypto.generateEphemeralKeyPair() }
            keyPair?.let { QrPairingCrypto.discardKeyPair(it) }
            keyPair = pair
            val qr = QrPairingCrypto.encodeQrPayload(id.userId, id.name, pair)
            _state.update {
                it.copy(stage = PairingStage.SCANNING, myName = id.name, qrText = qr, error = null)
            }
        } catch (e: GeneralSecurityException) {
            SafeLog.w("X25519 unavailable", e)
            _state.update {
                it.copy(stage = PairingStage.UNAVAILABLE, error = "This phone doesn't support X25519 pairing.")
            }
        } catch (e: PairingException) {
            _state.update {
                it.copy(stage = PairingStage.UNAVAILABLE, error = "Couldn't create a pairing code.")
            }
        }
    }

    /** Called by the camera analyzer for every decoded QR (main thread). */
    fun onQrScanned(text: String) {
        if (_state.value.stage != PairingStage.SCANNING) return
        if (text == lastRejectedQr) return
        val id = identity ?: return
        val pair = keyPair ?: return
        _state.update { it.copy(stage = PairingStage.LOADING, error = null) }
        viewModelScope.launch {
            try {
                val derived = withContext(Dispatchers.Default) {
                    val friend = QrPairingCrypto.decodeQrPayload(text, id.userId)
                    QrPairingCrypto.deriveSecrets(pair, id.userId, friend)
                }
                secrets?.wipe()
                secrets = derived
                _state.update {
                    it.copy(
                        stage = PairingStage.CONFIRM,
                        friendName = derived.friend.name,
                        safetyNumber = derived.safetyNumber,
                    )
                }
            } catch (e: PairingException) {
                lastRejectedQr = text
                _state.update { it.copy(stage = PairingStage.SCANNING, error = messageFor(e.reason)) }
            }
        }
    }

    /** "Codes Match — Save Friend". */
    fun confirmSafetyNumber() {
        val pending = secrets ?: return
        if (_state.value.stage != PairingStage.CONFIRM) return
        _state.update { it.copy(stage = PairingStage.SAVING, error = null) }
        viewModelScope.launch {
            val friend = pending.toTrustedFriend(pairedAtEpochMs = System.currentTimeMillis())
            val result = controller.addTrustedFriend(friend)
            pending.wipe()
            secrets = null
            when (result) {
                CommandResult.Success -> _state.update { it.copy(stage = PairingStage.DONE) }
                is CommandResult.Rejected -> _state.update {
                    it.copy(stage = PairingStage.SCANNING, error = result.reason.userMessage)
                }
            }
        }
    }

    /** Codes differ (or the owner changed their mind): discard and scan again. */
    fun rejectSafetyNumber() {
        secrets?.wipe()
        secrets = null
        _state.update {
            it.copy(
                stage = PairingStage.SCANNING,
                friendName = null,
                safetyNumber = null,
                error = "Not saved. If the codes differed, someone may be interfering — try again.",
            )
        }
    }

    private fun messageFor(reason: PairingException.Reason): String = when (reason) {
        PairingException.Reason.NOT_A_PAIRING_CODE -> "That QR code isn't a Reels Blocker pairing code."
        PairingException.Reason.UNSUPPORTED_VERSION -> "Your friend needs to update Reels Blocker."
        PairingException.Reason.OWN_CODE -> "That's this phone's own code. Scan your friend's screen."
        PairingException.Reason.INVALID_KEY -> "That pairing code is damaged. Ask your friend to reopen it."
        PairingException.Reason.KEY_AGREEMENT_FAILED -> "Pairing failed. Ask your friend to reopen their code."
    }

    /** Drops every secret of this pairing session (screen closed or friend saved). */
    fun discard() {
        secrets?.wipe()
        secrets = null
        keyPair?.let { QrPairingCrypto.discardKeyPair(it) }
        keyPair = null
        _state.update { it.copy(qrText = null) }
    }

    override fun onCleared() {
        discard()
        super.onCleared()
    }
}
