package com.reelsblocker.service

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import java.util.ArrayDeque
import java.util.Locale

/** What was found, and how to respond to it. */
internal enum class ViolationKind {
    YOUTUBE_SHORTS,
    INSTAGRAM_REELS,
    BROWSER_URL,
    TAMPER,
}

/**
 * @property signature identifies "the same thing" across re-checks (e.g. the exact blocked URL),
 *                     used to decide whether BACK worked or HOME is needed.
 */
internal data class Violation(
    val kind: ViolationKind,
    val packageName: String,
    val signature: String,
)

/** One application window to inspect (an unfocused split-screen or pop-up window included). */
internal class WindowTarget(
    val root: AccessibilityNodeInfo,
    val packageName: String,
    val bounds: Rect,
    val title: String?,
)

/**
 * Pure detection logic. Never performs actions; never reads web page bodies.
 *
 * @param appLabel this app's user-visible name, used to recognise its own App Info / uninstall
 *                 screens without touching any other app's.
 */
internal class ViolationDetector(
    private val appLabel: String,
    private val ownPackage: String,
) {

    fun detect(
        target: WindowTarget,
        isBrowser: (String) -> Boolean,
        lastSettingsClassName: String?,
    ): Violation? {
        val pkg = target.packageName
        if (pkg == ownPackage) return null
        return when {
            pkg == BlockerSignatures.YOUTUBE_PACKAGE -> detectYouTubeShorts(target)
            pkg in BlockerSignatures.INSTAGRAM_PACKAGES -> detectInstagramReels(target)
            pkg in BlockerSignatures.FULLY_BLOCKED_PACKAGES_WHILE_LOCKED ->
                Violation(ViolationKind.TAMPER, pkg, "package")
            pkg == BlockerSignatures.SETTINGS_PACKAGE -> detectSettingsTamper(target, lastSettingsClassName)
            pkg in BlockerSignatures.UNINSTALLER_PACKAGES -> detectUninstallOfThisApp(target)
            isBrowser(pkg) -> detectBrowserUrl(target)
            else -> null
        }
    }

    // ------------------------------------------------------------------ YouTube

    private fun detectYouTubeShorts(target: WindowTarget): Violation? {
        val pkg = target.packageName
        val playerOpen = BlockerSignatures.YOUTUBE_SHORTS_PLAYER_IDS.any { id ->
            NodeQueries.findVisibleById(target.root, pkg, id).any { node ->
                NodeQueries.coversWindow(node, target.bounds, BlockerSignatures.FULL_SCREEN_COVERAGE)
            }
        }
        if (playerOpen) return Violation(ViolationKind.YOUTUBE_SHORTS, pkg, "player")

        val shortsTabSelected = NodeQueries
            .findVisibleByExactLabel(target.root, BlockerSignatures.YOUTUBE_SHORTS_TAB_LABEL)
            .any { node ->
                node.isSelected && isBottomNavItem(node, target, BlockerSignatures.YOUTUBE_NAV_CONTAINER_IDS)
            }
        if (shortsTabSelected) return Violation(ViolationKind.YOUTUBE_SHORTS, pkg, "tab")
        return null
    }

    // ------------------------------------------------------------------ Instagram

    private fun detectInstagramReels(target: WindowTarget): Violation? {
        val pkg = target.packageName

        // Stories use reel_viewer_* IDs: a visible Story is never blocked.
        if (NodeQueries.anyVisibleById(target.root, pkg, BlockerSignatures.INSTAGRAM_STORIES_IDS)) {
            return null
        }

        val viewerNodes = BlockerSignatures.INSTAGRAM_REELS_VIEWER_IDS.flatMap { id ->
            NodeQueries.findVisibleById(target.root, pkg, id)
        }
        val viewerFullScreen = viewerNodes.any { node ->
            NodeQueries.coversWindow(node, target.bounds, BlockerSignatures.FULL_SCREEN_COVERAGE)
        }
        val ufiWithViewer = viewerNodes.isNotEmpty() &&
            NodeQueries.findVisibleById(target.root, pkg, BlockerSignatures.INSTAGRAM_REELS_UFI_ID).isNotEmpty() &&
            viewerNodes.any {
                NodeQueries.coversWindow(it, target.bounds, BlockerSignatures.FULL_SCREEN_COVERAGE / 2f)
            }
        if (viewerFullScreen || ufiWithViewer) {
            return Violation(ViolationKind.INSTAGRAM_REELS, pkg, SIGNATURE_REELS_VIEWER)
        }
        if (isInstagramReelsTabSelected(target)) {
            return Violation(ViolationKind.INSTAGRAM_REELS, pkg, SIGNATURE_REELS_TAB)
        }
        return null
    }

    // ------------------------------------------------------------------ v2: DM-shared Reel helpers

    /** True while a DM inbox or thread is visible in this Instagram window. */
    fun isInstagramDmVisible(root: AccessibilityNodeInfo, pkg: String): Boolean =
        NodeQueries.anyVisibleById(root, pkg, BlockerSignatures.INSTAGRAM_DM_CONTEXT_IDS)

    /** True if the bottom-navigation Reels tab is the selected tab. */
    fun isInstagramReelsTabSelected(target: WindowTarget): Boolean {
        val pkg = target.packageName
        val tabById = NodeQueries.findVisibleById(target.root, pkg, BlockerSignatures.INSTAGRAM_REELS_TAB_ID)
            .any { it.isSelected }
        if (tabById) return true
        return NodeQueries
            .findVisibleByExactLabel(target.root, BlockerSignatures.INSTAGRAM_REELS_TAB_LABEL)
            .any { node ->
                node.isSelected &&
                    NodeQueries.isInBottomRegion(node, target.bounds, BlockerSignatures.BOTTOM_NAV_REGION)
            }
    }

    /**
     * Identity of the Reel currently on screen: visible creator / caption / audio texts inside the
     * Reels viewer (like counts, timers, etc. excluded). Null if nothing identifying is visible.
     */
    fun instagramReelFingerprint(target: WindowTarget): String? {
        val pkg = target.packageName
        val viewer = BlockerSignatures.INSTAGRAM_REELS_VIEWER_IDS
            .flatMap { NodeQueries.findVisibleById(target.root, pkg, it) }
            .firstOrNull { NodeQueries.coversWindow(it, target.bounds, BlockerSignatures.FULL_SCREEN_COVERAGE) }
            ?: return null

        val parts = LinkedHashSet<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(viewer to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_FINGERPRINT_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            if (!node.isVisibleToUser) continue
            val id = node.viewIdResourceName?.lowercase()
            if (id != null &&
                BlockerSignatures.INSTAGRAM_REEL_FINGERPRINT_ID_HINTS.any { id.contains(it) } &&
                BlockerSignatures.INSTAGRAM_REEL_FINGERPRINT_IGNORE_HINTS.none { id.contains(it) }
            ) {
                val text = (node.text ?: node.contentDescription)?.toString()?.trim()
                if (!text.isNullOrEmpty() && !COUNTER_LIKE.matches(text)) parts.add(text)
            }
            if (depth >= MAX_FINGERPRINT_DEPTH) continue
            for (i in 0 until node.childCount) {
                val child = try {
                    node.getChild(i)
                } catch (e: RuntimeException) {
                    null
                } ?: continue
                queue.add(child to depth + 1)
            }
        }
        return if (parts.isEmpty()) null else parts.joinToString(separator = "|")
    }

    private fun isBottomNavItem(
        node: AccessibilityNodeInfo,
        target: WindowTarget,
        containerIds: List<String>,
    ): Boolean {
        if (!NodeQueries.isInBottomRegion(node, target.bounds, BlockerSignatures.BOTTOM_NAV_REGION)) {
            return false
        }
        // Prefer confirming the nav container; fall back to position (already checked).
        return NodeQueries.hasAncestorIdContaining(node, containerIds, maxLevels = 6) ||
            node.isClickable ||
            (node.parent?.isClickable == true)
    }

    // ------------------------------------------------------------------ browsers (URL bar only)

    private fun detectBrowserUrl(target: WindowTarget): Violation? {
        val pkg = target.packageName
        val candidates = urlBarCandidates(target)
        for (node in candidates) {
            // The user is typing in the address bar: never act on unfinished input.
            if (node.isFocused) continue
            for (raw in NodeQueries.textOf(node)) {
                val normalized = normalizeUrl(raw) ?: continue
                if (BlockerSignatures.BLOCKED_URL_PATTERNS.any { it.containsMatchIn(normalized) }) {
                    return Violation(ViolationKind.BROWSER_URL, pkg, normalized)
                }
            }
        }
        return null
    }

    private fun urlBarCandidates(target: WindowTarget): List<AccessibilityNodeInfo> {
        val pkg = target.packageName
        val known = BlockerSignatures.BROWSER_URL_BAR_IDS[pkg].orEmpty()
        val byKnownId = known.flatMap { NodeQueries.findVisibleById(target.root, pkg, it) }
        if (byKnownId.isNotEmpty()) return byKnownId

        val byGenericId = BlockerSignatures.GENERIC_URL_BAR_ID_NAMES
            .flatMap { NodeQueries.findVisibleById(target.root, pkg, it) }
            .filter { NodeQueries.isInTopRegion(it, target.bounds, BlockerSignatures.URL_BAR_REGION) }
        if (byGenericId.isNotEmpty()) return byGenericId

        return findTopToolbarUrlNodes(target)
    }

    /**
     * Bounded breadth-first search of the browser chrome for an address-bar-like text view in
     * the top of the window. Never descends into a WebView, so page content is never read.
     */
    private fun findTopToolbarUrlNodes(target: WindowTarget): List<AccessibilityNodeInfo> {
        val result = ArrayList<AccessibilityNodeInfo>(2)
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        queue.add(target.root to 0)
        var visited = 0
        while (queue.isNotEmpty() && visited < MAX_TOOLBAR_NODES) {
            val (node, depth) = queue.removeFirst()
            visited++
            val className = node.className?.toString().orEmpty()
            if (className.contains("WebView")) continue
            if (!NodeQueries.isInTopRegion(node, target.bounds, BlockerSignatures.URL_BAR_REGION)) continue

            val id = node.viewIdResourceName?.lowercase()
            val isTextView = className.endsWith("EditText") || className.endsWith("TextView")
            if (isTextView && id != null && BlockerSignatures.URL_BAR_ID_HINTS.any { id.contains(it) }) {
                result.add(node)
                continue
            }
            if (depth >= MAX_TOOLBAR_DEPTH) continue
            val count = node.childCount
            for (i in 0 until count) {
                val child = try {
                    node.getChild(i)
                } catch (e: RuntimeException) {
                    null
                } ?: continue
                queue.add(child to depth + 1)
            }
        }
        return result
    }

    // ------------------------------------------------------------------ anti-tamper

    private fun detectSettingsTamper(target: WindowTarget, lastSettingsClassName: String?): Violation? {
        val pkg = target.packageName

        val className = lastSettingsClassName.orEmpty()
        if (BlockerSignatures.SETTINGS_BLOCKED_CLASS_HINTS.any { className.contains(it) }) {
            return Violation(ViolationKind.TAMPER, pkg, "class")
        }

        val windowTitle = target.title?.trim()
        if (windowTitle != null &&
            (BlockerSignatures.SETTINGS_BLOCKED_TITLES.any { it.equals(windowTitle, ignoreCase = true) } ||
                windowTitle.equals(appLabel, ignoreCase = true))
        ) {
            return Violation(ViolationKind.TAMPER, pkg, "window-title")
        }

        val blockedTitleOnScreen = (BlockerSignatures.SETTINGS_BLOCKED_TITLES + appLabel).any { title ->
            NodeQueries.findVisibleByExactLabel(target.root, title).any { node -> isScreenTitle(node, target) }
        }
        if (blockedTitleOnScreen) return Violation(ViolationKind.TAMPER, pkg, "title")

        // Our own App Info / Storage page: our label AND an app-management button on screen.
        val ourLabelVisible = NodeQueries.findVisibleByExactLabel(target.root, appLabel).isNotEmpty()
        if (ourLabelVisible) {
            val managementButton = BlockerSignatures.APP_INFO_ACTION_LABELS.any { label ->
                NodeQueries.findVisibleByExactLabel(target.root, label).isNotEmpty()
            }
            if (managementButton) return Violation(ViolationKind.TAMPER, pkg, "app-info")
        }
        return null
    }

    private fun isScreenTitle(node: AccessibilityNodeInfo, target: WindowTarget): Boolean =
        NodeQueries.isInTopRegion(node, target.bounds, BlockerSignatures.TITLE_REGION) &&
            NodeQueries.hasAncestorIdContaining(node, BlockerSignatures.TITLE_CONTAINER_ID_HINTS, maxLevels = 5)

    private fun detectUninstallOfThisApp(target: WindowTarget): Violation? {
        val namesThisApp = NodeQueries.findVisibleByExactLabel(target.root, appLabel).isNotEmpty() ||
            containsVisibleText(target.root, appLabel)
        if (!namesThisApp) return null
        val mentionsUninstall = containsVisibleText(target.root, BlockerSignatures.UNINSTALL_KEYWORD)
        return if (mentionsUninstall) Violation(ViolationKind.TAMPER, target.packageName, "uninstall") else null
    }

    private fun containsVisibleText(root: AccessibilityNodeInfo, text: String): Boolean = try {
        root.findAccessibilityNodeInfosByText(text).any { it.isVisibleToUser }
    } catch (e: RuntimeException) {
        false
    }

    companion object {
        const val SIGNATURE_REELS_VIEWER: String = "viewer"
        const val SIGNATURE_REELS_TAB: String = "tab"

        private const val MAX_FINGERPRINT_NODES = 250
        private const val MAX_FINGERPRINT_DEPTH = 25

        /** Like/view counts and timestamps: "1,234", "12.5K", "3:41", "2d". */
        private val COUNTER_LIKE = Regex("""^[\d.,:\s]+[kKmMbBdDhHwWsS]?$""")

        private const val MAX_TOOLBAR_NODES = 160
        private const val MAX_TOOLBAR_DEPTH = 14

        /** Trim, lowercase, strip scheme. Returns null for text that cannot be a URL. */
        fun normalizeUrl(raw: String): String? {
            var s = raw.trim().lowercase(Locale.ROOT)
            if (s.isEmpty() || s.contains(' ')) return null
            s = s.removePrefix("https://").removePrefix("http://")
            return if (s.contains('.')) s else null
        }
    }
}
