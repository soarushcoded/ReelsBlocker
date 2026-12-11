package com.reelsblocker.service

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Small, allocation-light helpers over AccessibilityNodeInfo. All lookups use the framework's
 * own ID/text search (performed in the target app), which is far cheaper than walking trees.
 *
 * Node recycling is a no-op since API 33, so nodes are simply dropped.
 */
internal object NodeQueries {

    /** Visible nodes with the exact resource ID "<pkg>:id/<name>". */
    fun findVisibleById(root: AccessibilityNodeInfo, pkg: String, idName: String): List<AccessibilityNodeInfo> =
        try {
            root.findAccessibilityNodeInfosByViewId("$pkg:id/$idName").filter { it.isVisibleToUser }
        } catch (e: RuntimeException) {
            // The target window can disappear mid-query.
            emptyList()
        }

    fun anyVisibleById(root: AccessibilityNodeInfo, pkg: String, idNames: List<String>): Boolean =
        idNames.any { findVisibleById(root, pkg, it).isNotEmpty() }

    /** Visible nodes whose text or contentDescription equals [label] (ignoring case/whitespace). */
    fun findVisibleByExactLabel(root: AccessibilityNodeInfo, label: String): List<AccessibilityNodeInfo> {
        val candidates = try {
            root.findAccessibilityNodeInfosByText(label)
        } catch (e: RuntimeException) {
            return emptyList()
        }
        return candidates.filter { node ->
            node.isVisibleToUser && (
                node.text?.toString()?.trim().equals(label, ignoreCase = true) ||
                    node.contentDescription?.toString()?.trim().equals(label, ignoreCase = true)
                )
        }
    }

    fun bounds(node: AccessibilityNodeInfo): Rect = Rect().also { node.getBoundsInScreen(it) }

    /** True if [node] is visible and covers at least [fraction] of [window]. */
    fun coversWindow(node: AccessibilityNodeInfo, window: Rect, fraction: Float): Boolean {
        if (!node.isVisibleToUser || window.isEmpty) return false
        val r = bounds(node)
        if (!r.intersect(window)) return false
        val nodeArea = r.width().toLong() * r.height().toLong()
        val windowArea = window.width().toLong() * window.height().toLong()
        return windowArea > 0 && nodeArea >= (windowArea * fraction).toLong()
    }

    /** True if the node's vertical centre is below [fraction] of the window height. */
    fun isInBottomRegion(node: AccessibilityNodeInfo, window: Rect, fraction: Float): Boolean {
        val r = bounds(node)
        return r.centerY() >= window.top + (window.height() * fraction).toInt()
    }

    /** True if the node's top edge is within the top [fraction] of the window. */
    fun isInTopRegion(node: AccessibilityNodeInfo, window: Rect, fraction: Float): Boolean {
        val r = bounds(node)
        return r.top <= window.top + (window.height() * fraction).toInt()
    }

    /** True if [node] or one of its [maxLevels] ancestors has a view ID containing a hint. */
    fun hasAncestorIdContaining(
        node: AccessibilityNodeInfo,
        hints: List<String>,
        maxLevels: Int,
    ): Boolean {
        var current: AccessibilityNodeInfo? = node
        var level = 0
        while (current != null && level <= maxLevels) {
            val id = current.viewIdResourceName?.lowercase()
            if (id != null && hints.any { id.contains(it) }) return true
            current = try {
                current.parent
            } catch (e: RuntimeException) {
                null
            }
            level++
        }
        return false
    }

    /** Text of a node, or of its direct children when the node itself is a container. */
    fun textOf(node: AccessibilityNodeInfo): List<String> {
        val own = node.text?.toString()?.takeIf { it.isNotBlank() }
        if (own != null) return listOf(own)
        val result = ArrayList<String>(2)
        val count = node.childCount.coerceAtMost(6)
        for (i in 0 until count) {
            val child = try {
                node.getChild(i)
            } catch (e: RuntimeException) {
                null
            } ?: continue
            child.text?.toString()?.takeIf { it.isNotBlank() }?.let(result::add)
        }
        return result
    }
}
