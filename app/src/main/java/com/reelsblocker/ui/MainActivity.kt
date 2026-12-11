package com.reelsblocker.ui

import android.Manifest
import android.os.Bundle
import android.view.MotionEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.reelsblocker.ble.BleApprovalGate
import com.reelsblocker.ui.components.PendingApprovalDialog
import com.reelsblocker.ui.pairing.PairingScreen
import com.reelsblocker.ui.pairing.PairingViewModel
import com.reelsblocker.ui.theme.ReelsBlockerTheme

/**
 * Single-activity app: the dashboard, the v2 QR pairing screen and the Owner Approval dialog.
 *
 * Hardening:
 *  - FLAG_SECURE: no screenshots, screen recording or Recents thumbnail (covers QR + camera).
 *  - setHideOverlayWindows(true): third-party overlays are hidden while this window shows.
 *  - Touches are dropped whenever another app's window covers this one (fully or partially),
 *    so overlays can't trick a tap onto Lock/Unlock/Approve/Remove (tapjacking).
 *  - Edge-to-edge (mandatory on Android 16+); all state lives in ViewModels so rotation and
 *    multi-window resizing never reset input.
 */
class MainActivity : ComponentActivity() {

    private val viewModel: DashboardViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setHideOverlayWindows(true)
        window.decorView.filterTouchesWhenObscured = true

        setContent {
            ReelsBlockerTheme {
                AppContent(viewModel)
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // While visible, BLE approval requests appear as an in-app dialog instead of a notification.
        BleApprovalGate.setUiVisible(this, true)
    }

    override fun onStop() {
        BleApprovalGate.setUiVisible(this, false)
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        viewModel.refreshPermissions()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val obscuredFlags = MotionEvent.FLAG_WINDOW_IS_OBSCURED or
            MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED
        if ((event.flags and obscuredFlags) != 0) return false
        return super.dispatchTouchEvent(event)
    }
}

@Composable
private fun AppContent(dashboard: DashboardViewModel) {
    val screen by dashboard.screen.collectAsStateWithLifecycle()
    val permissions by dashboard.permissions.collectAsStateWithLifecycle()
    val pending by dashboard.pendingApproval.collectAsStateWithLifecycle()
    val pairingSession by dashboard.pairingSession.collectAsStateWithLifecycle()

    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { dashboard.refreshPermissions() }

    when (screen) {
        AppScreen.DASHBOARD -> DashboardRoute(dashboard)
        AppScreen.PAIRING -> PairingScreen(
            viewModel = viewModel<PairingViewModel>(key = "pairing-$pairingSession"),
            cameraGranted = permissions.cameraGranted,
            onRequestCamera = { cameraPermission.launch(Manifest.permission.CAMERA) },
            onPaired = { name ->
                dashboard.closePairing()
                dashboard.showMessage("Paired with $name.")
            },
            onClose = dashboard::closePairing,
        )
    }

    val request = pending
    if (request != null) {
        val now = rememberElapsedRealtime(ticking = true)
        PendingApprovalDialog(
            request = request,
            nowElapsedMs = now,
            onApprove = { dashboard.approvePending(request.requestToken) },
            onDeny = { dashboard.denyPending(request.requestToken) },
        )
    }
}
