package com.reelsblocker.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.reelsblocker.R
import com.reelsblocker.core.SafeLog
import com.reelsblocker.data.model.CommandSource
import com.reelsblocker.data.model.LockMode
import com.reelsblocker.data.model.LockState
import com.reelsblocker.receiver.BootLockReceiver
import com.reelsblocker.state.LockController
import com.reelsblocker.state.LockUiState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The enforcement engine. Active only while ARMED_LOCKED; does nothing in ONBOARDING or
 * ARMED_UNLOCKED.
 *
 *  - Inspects every visible application window (split-screen and Samsung pop-up windows
 *    included), not just the focused one.
 *  - YouTube Shorts / Instagram Reels / Shorts-Reels URLs -> GLOBAL_ACTION_BACK (500 ms
 *    debounce); if the same thing is still on screen 800 ms later -> GLOBAL_ACTION_HOME.
 *  - Anti-tamper screens -> GLOBAL_ACTION_HOME.
 *  - Checkpoints the timed lock every 60 s, applies expiry lazily, and registers the
 *    ACTION_SHUTDOWN checkpoint receiver.
 */
class ReelsBlockerAccessibilityService : AccessibilityService() {

    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var controller: LockController
    private lateinit var detector: ViolationDetector
    private lateinit var browsers: BrowserRegistry

    private var shutdownReceiver: BootLockReceiver? = null

    /** Last Settings activity class seen in a TYPE_WINDOW_STATE_CHANGED event. */
    private var lastSettingsClassName: String? = null

    private var scanScheduled = false
    private var lastActionUptimeMs = 0L
    private var pendingVerification: Runnable? = null

    private val scanRunnable = Runnable {
        scanScheduled = false
        scanAndEnforce()
    }

    // ------------------------------------------------------------------ v2: DM-shared Reel allowance

    /** One allowed Reel opened from a DM thread. In memory only; never persisted. */
    private class DmReelGraceSession(
        val packageName: String,
        val startedAtElapsedMs: Long,
        var initialFingerprint: String?,
        var initialPagerIndex: Int?,
    )

    /** Last time a DM inbox/thread was seen on screen (elapsedRealtime; 0 = never). */
    private var lastDmThreadSeenElapsedMs = 0L
    private var dmReelGrace: DmReelGraceSession? = null

    private val graceFingerprintCheck = Runnable { scheduleScan(immediate = true) }

    // ================================================================== lifecycle

    override fun onServiceConnected() {
        super.onServiceConnected()
        controller = LockController.getInstance(this)
        detector = ViolationDetector(appLabel = getString(R.string.app_name), ownPackage = packageName)
        browsers = BrowserRegistry(this).also { it.refresh() }
        shutdownReceiver = BootLockReceiver.registerShutdownCheckpoint(this)
        LockNotifications.ensureChannel(this)

        scope.launch {
            try {
                controller.initialize()
            } catch (e: Exception) {
                SafeLog.w("Controller init failed in service", e)
            }
            // Catch anything already on screen when the service (re)starts.
            scheduleScan(immediate = true)
        }
        scope.launch { observeStateForNotifications() }
        scope.launch { runMaintenanceLoop() }
    }

    override fun onInterrupt() {
        // Feedback-less service: nothing to interrupt.
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        shutdownReceiver?.let { BootLockReceiver.unregisterShutdownCheckpoint(this, it) }
        shutdownReceiver = null
        scope.cancel()
        super.onDestroy()
    }

    // ================================================================== events

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || !::controller.isInitialized) return
        val pkg = event.packageName?.toString()

        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            pkg == BlockerSignatures.SETTINGS_PACKAGE
        ) {
            lastSettingsClassName = event.className?.toString()
        }

        if (!controller.isBlockingActive()) {
            dmReelGrace = null
            return
        }
        if (pkg == packageName) return

        if (pkg != null && pkg in BlockerSignatures.INSTAGRAM_PACKAGES) {
            when (event.eventType) {
                // A tap inside a DM thread (e.g. on a shared Reel): note the DM context right away,
                // before the Reels viewer replaces the thread on screen.
                AccessibilityEvent.TYPE_VIEW_CLICKED -> noteDmContextFromEvent(event, pkg)
                AccessibilityEvent.TYPE_VIEW_SCROLLED -> if (onReelsPagerScrolled(event, pkg)) return
            }
        }

        val relevant = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            (pkg != null && isWatchedPackage(pkg))
        if (!relevant) return

        scheduleScan(immediate = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED)
    }

    private fun isWatchedPackage(pkg: String): Boolean =
        pkg == BlockerSignatures.YOUTUBE_PACKAGE ||
            pkg in BlockerSignatures.INSTAGRAM_PACKAGES ||
            pkg == BlockerSignatures.SETTINGS_PACKAGE ||
            pkg in BlockerSignatures.FULLY_BLOCKED_PACKAGES_WHILE_LOCKED ||
            pkg in BlockerSignatures.UNINSTALLER_PACKAGES ||
            browsers.isBrowser(pkg)

    /** Coalesces bursts of content-change events into one scan. */
    private fun scheduleScan(immediate: Boolean) {
        if (immediate) {
            handler.removeCallbacks(scanRunnable)
            scanScheduled = true
            handler.post(scanRunnable)
            return
        }
        if (scanScheduled) return
        scanScheduled = true
        handler.postDelayed(scanRunnable, SCAN_COALESCE_MS)
    }

    // ================================================================== detection

    private fun scanAndEnforce() {
        // Fail-closed but not trigger-happy: wait for the vault to load (well under a second),
        // the post-initialize scan in onServiceConnected catches anything already on screen.
        if (!controller.state.value.isLoaded && controller.state.value.vaultError == null) return
        if (!controller.isBlockingActive()) return
        val violation = findViolation() ?: return
        enforce(violation)
    }

    private fun findViolation(): Violation? {
        val now = SystemClock.elapsedRealtime()
        var reelsViewerOnScreen = false
        var found: Violation? = null
        for (target in collectTargets()) {
            if (target.packageName in BlockerSignatures.INSTAGRAM_PACKAGES &&
                detector.isInstagramDmVisible(target.root, target.packageName)
            ) {
                lastDmThreadSeenElapsedMs = now
            }
            val violation = detector.detect(target, browsers::isBrowser, lastSettingsClassName) ?: continue
            if (violation.kind == ViolationKind.INSTAGRAM_REELS &&
                violation.signature == ViolationDetector.SIGNATURE_REELS_VIEWER
            ) {
                reelsViewerOnScreen = true
                if (isAllowedDmReel(target, now)) continue
            }
            if (found == null) found = violation
        }
        // Leaving the Reels viewer (back to DMs, Stories, Feed or another app) ends the allowance,
        // so the next Reel tapped in a DM gets its own single-Reel allowance.
        if (!reelsViewerOnScreen) dmReelGrace = null
        return found
    }

    /**
     * Decides whether a visible Reels viewer is the ONE Reel the user opened from a DM thread.
     * Reels opened from the Reels tab, Explore or the Feed never qualify.
     */
    private fun isAllowedDmReel(target: WindowTarget, now: Long): Boolean {
        val session = dmReelGrace
        if (session != null && session.packageName == target.packageName) {
            val age = now - session.startedAtElapsedMs
            if (age < BlockerSignatures.DM_REEL_SETTLE_MS) {
                handler.removeCallbacks(graceFingerprintCheck)
                handler.postDelayed(graceFingerprintCheck, BlockerSignatures.DM_REEL_SETTLE_MS - age + FINGERPRINT_RECHECK_MARGIN_MS)
                return true
            }
            if (detector.isInstagramReelsTabSelected(target)) {
                dmReelGrace = null
                return false
            }
            val fingerprint = detector.instagramReelFingerprint(target)
            val initial = session.initialFingerprint
            if (initial == null) {
                if (!fingerprint.isNullOrEmpty()) session.initialFingerprint = fingerprint
                return true
            }
            if (!fingerprint.isNullOrEmpty() && fingerprint != initial) {
                // Swiped to a second Reel: allowance over, bounce back to the DM thread.
                dmReelGrace = null
                return false
            }
            return true
        }

        val openedFromDm = lastDmThreadSeenElapsedMs > 0L &&
            now - lastDmThreadSeenElapsedMs <= BlockerSignatures.DM_REEL_GRACE_WINDOW_MS
        if (openedFromDm && !detector.isInstagramReelsTabSelected(target)) {
            dmReelGrace = DmReelGraceSession(
                packageName = target.packageName,
                startedAtElapsedMs = now,
                initialFingerprint = null,
                initialPagerIndex = null,
            )
            handler.removeCallbacks(graceFingerprintCheck)
            handler.postDelayed(graceFingerprintCheck, BlockerSignatures.DM_REEL_SETTLE_MS + FINGERPRINT_RECHECK_MARGIN_MS)
            return true
        }
        return false
    }

    private fun noteDmContextFromEvent(event: AccessibilityEvent, pkg: String) {
        val root = try {
            event.source?.window?.root
        } catch (e: RuntimeException) {
            null
        } ?: return
        if (detector.isInstagramDmVisible(root, pkg)) lastDmThreadSeenElapsedMs = SystemClock.elapsedRealtime()
    }

    /**
     * During a DM Reel allowance, a scroll of the Reels pager itself (not a comments sheet or
     * reply box) to a different index means "next Reel": bounce immediately.
     *
     * @return true if the event was handled (a bounce was issued).
     */
    private fun onReelsPagerScrolled(event: AccessibilityEvent, pkg: String): Boolean {
        val session = dmReelGrace ?: return false
        if (session.packageName != pkg) return false
        val source = event.source ?: return false
        val pagerId = "$pkg:id/${BlockerSignatures.INSTAGRAM_REELS_PAGER_ID}"
        val isPager = source.viewIdResourceName == pagerId ||
            (try { source.parent?.viewIdResourceName } catch (e: RuntimeException) { null }) == pagerId
        if (!isPager) return false

        val from = event.fromIndex
        val to = event.toIndex
        if (from < 0 && to < 0) return false
        val initial = session.initialPagerIndex
        if (initial == null) {
            if (from >= 0 && to >= 0 && from != to) {
                bounceFromDmReel(pkg)
                return true
            }
            session.initialPagerIndex = if (from >= 0) from else to
            return false
        }
        val moved = (from >= 0 && from != initial) || (to >= 0 && to != initial)
        if (moved) {
            bounceFromDmReel(pkg)
            return true
        }
        return false
    }

    private fun bounceFromDmReel(pkg: String) {
        dmReelGrace = null
        enforce(Violation(ViolationKind.INSTAGRAM_REELS, pkg, ViolationDetector.SIGNATURE_REELS_VIEWER))
    }

    /** Every visible application window; falls back to the active window if none reported. */
    private fun collectTargets(): List<WindowTarget> {
        val result = ArrayList<WindowTarget>(4)
        val windowList: List<AccessibilityWindowInfo> = try {
            windows
        } catch (e: RuntimeException) {
            emptyList()
        }
        for (window in windowList) {
            if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION) continue
            val root = window.root ?: continue
            val pkg = root.packageName?.toString() ?: continue
            val bounds = Rect().also { window.getBoundsInScreen(it) }
            result.add(WindowTarget(root, pkg, bounds, window.title?.toString()))
        }
        if (result.isEmpty()) {
            val root = rootInActiveWindow ?: return result
            val pkg = root.packageName?.toString() ?: return result
            val bounds = Rect().also { root.getBoundsInScreen(it) }
            result.add(WindowTarget(root, pkg, bounds, null))
        }
        return result
    }

    // ================================================================== enforcement

    private fun enforce(violation: Violation) {
        val now = SystemClock.uptimeMillis()
        if (now - lastActionUptimeMs < ACTION_DEBOUNCE_MS) return
        lastActionUptimeMs = now

        if (violation.kind == ViolationKind.TAMPER) {
            performGlobalAction(GLOBAL_ACTION_HOME)
            return
        }

        performGlobalAction(GLOBAL_ACTION_BACK)
        pendingVerification?.let { handler.removeCallbacks(it) }
        val verification = Runnable { verifyAfterBack(violation) }
        pendingVerification = verification
        handler.postDelayed(verification, ESCALATION_DELAY_MS)
    }

    /**
     * BACK only affects the focused window, and some screens ignore it. If the exact same
     * violation is still visible (same app; same URL for browsers), escalate to HOME.
     */
    private fun verifyAfterBack(original: Violation) {
        pendingVerification = null
        if (!controller.isBlockingActive()) return
        val current = findViolation() ?: return
        val same = current.kind == original.kind &&
            current.packageName == original.packageName &&
            (original.kind != ViolationKind.BROWSER_URL || current.signature == original.signature)
        if (same) {
            lastActionUptimeMs = SystemClock.uptimeMillis()
            performGlobalAction(GLOBAL_ACTION_HOME)
        }
    }

    // ================================================================== maintenance

    /**
     * Every 60 s while a timed lock or a protected friend removal is running: persist the
     * remaining time (so a reboot or crash can never shorten it) and apply expiry/removal.
     * Every 30 min: refresh installed browsers.
     */
    private suspend fun runMaintenanceLoop() {
        var ticks = 0
        while (scope.isActive) {
            delay(LockController.CHECKPOINT_INTERVAL_MS)
            ticks++
            val state = controller.state.value
            val timedLock = state.lockState == LockState.ARMED_LOCKED && state.lockMode == LockMode.TIMED
            val friendRemovalPending = state.trustedFriends.any { it.isRemovalPending }
            if (timedLock || friendRemovalPending) {
                try {
                    controller.checkTimedExpiry()
                    controller.checkpointNow()
                } catch (e: Exception) {
                    SafeLog.w("Checkpoint failed", e)
                }
            }
            if (ticks % BROWSER_REFRESH_TICKS == 0) browsers.refresh()
        }
    }

    private suspend fun observeStateForNotifications() {
        var previous: LockUiState? = null
        controller.state.collect { current ->
            val prev = previous
            previous = current
            if (prev == null || !prev.isLoaded) return@collect
            val timedLockJustEnded = prev.lockState == LockState.ARMED_LOCKED &&
                prev.lockMode == LockMode.TIMED &&
                current.lockState == LockState.ARMED_UNLOCKED &&
                current.recentActivity.firstOrNull()?.source == CommandSource.TIMER
            if (timedLockJustEnded) LockNotifications.notifyTimedLockEnded(this)
            if (current.isLocked && !prev.isLocked) scheduleScan(immediate = true)
        }
    }

    private companion object {
        const val FINGERPRINT_RECHECK_MARGIN_MS = 100L
        const val SCAN_COALESCE_MS = 120L
        const val ACTION_DEBOUNCE_MS = 500L
        const val ESCALATION_DELAY_MS = 800L
        const val BROWSER_REFRESH_TICKS = 30
    }
}
