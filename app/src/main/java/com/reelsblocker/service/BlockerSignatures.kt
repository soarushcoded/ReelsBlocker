package com.reelsblocker.service

/**
 * Every app-specific fingerprint the blocker relies on, in one place.
 *
 * When YouTube, Instagram, a browser or One UI renames a view, only this file changes.
 * Matching rules (enforced by the detectors):
 *  - IDs are matched exactly ("<package>:id/<name>"), never by substring.
 *  - Player/viewer containers only count when visible AND covering most of their window, so
 *    thumbnails, shelves and inline previews never trigger.
 *  - Browsers are judged ONLY by their address bar; web page content is never read.
 */
object BlockerSignatures {

    // ================================================================== YouTube

    const val YOUTUBE_PACKAGE: String = "com.google.android.youtube"

    /** Full-screen Shorts player containers. */
    val YOUTUBE_SHORTS_PLAYER_IDS: List<String> = listOf(
        "reel_recycler",
        "reel_watch_fragment_root",
        "reel_player_page_container",
        "shorts_player_view_pager",
    )

    /** Bottom-navigation tab label (matched exactly against text/contentDescription). */
    const val YOUTUBE_SHORTS_TAB_LABEL: String = "Shorts"

    /** Bottom-navigation container IDs used to confirm a "Shorts" node is the nav tab. */
    val YOUTUBE_NAV_CONTAINER_IDS: List<String> = listOf("pivot_bar", "bottom_navigation")

    // ================================================================== Instagram

    val INSTAGRAM_PACKAGES: Set<String> = setOf("com.instagram.android", "com.instagram.lite")

    /**
     * Reels ("Clips" internally) full-screen viewer containers.
     * NOTE: Instagram's reel_viewer_* IDs belong to STORIES and are deliberately absent.
     */
    val INSTAGRAM_REELS_VIEWER_IDS: List<String> = listOf(
        "clips_viewer_view_pager",
        "clips_video_container",
        "clips_viewer_root",
    )

    /** Reels action bar (like/comment/share). Counts only together with a viewer container. */
    const val INSTAGRAM_REELS_UFI_ID: String = "clips_ufi_component"

    /** Bottom-navigation Reels tab. */
    const val INSTAGRAM_REELS_TAB_ID: String = "clips_tab"
    const val INSTAGRAM_REELS_TAB_LABEL: String = "Reels"

    /** Stories viewer: if visible, the screen is a Story and is never blocked. */
    val INSTAGRAM_STORIES_IDS: List<String> = listOf(
        "reel_viewer_root",
        "reel_viewer_image_view",
        "reel_viewer_texture_view",
    )

    /**
     * Direct Messages views. Never used as a trigger; a Reel previewed inside a chat is too
     * small to pass the full-screen check, and a Reel opened from a chat is bounced back to it.
     */
    val INSTAGRAM_DM_IDS: List<String> = listOf("direct_inbox", "message_list", "row_thread_composer")

    // ------------------------------------------------------------------ v2: DM-shared Reel allowance

    /** Any of these visible means the user is in Direct Messages (inbox or a thread). */
    val INSTAGRAM_DM_CONTEXT_IDS: List<String> = INSTAGRAM_DM_IDS + "thread_fragment_container"

    /** The vertical Reels pager whose scroll events mean "moved to another Reel". */
    const val INSTAGRAM_REELS_PAGER_ID: String = "clips_viewer_view_pager"

    /** A Reel opened within this long after a DM thread was on screen counts as DM-shared. */
    const val DM_REEL_GRACE_WINDOW_MS: Long = 3_500L

    /** Wait this long after opening before snapshotting the Reel's identity (async loading). */
    const val DM_REEL_SETTLE_MS: Long = 1_500L

    /**
     * View-ID fragments of the Reel overlay that identify WHICH Reel is showing (creator
     * handle, caption, audio label). Combined into a fingerprint; a different fingerprint after
     * the settle window means the user swiped to another Reel.
     */
    val INSTAGRAM_REEL_FINGERPRINT_ID_HINTS: List<String> = listOf(
        "username",
        "author",
        "caption",
        "audio",
        "music",
    )

    /** Overlay elements that change while the SAME Reel plays: never part of the fingerprint. */
    val INSTAGRAM_REEL_FINGERPRINT_IGNORE_HINTS: List<String> = listOf(
        "like",
        "count",
        "comment",
        "share",
        "timer",
        "time",
        "progress",
        "seek",
        "follow",
    )

    // ================================================================== full-screen thresholds

    /** A player/viewer must cover at least this fraction of its window to count as "open". */
    const val FULL_SCREEN_COVERAGE: Float = 0.55f

    /** Bottom-nav tabs must sit in the lowest part of the window. */
    const val BOTTOM_NAV_REGION: Float = 0.75f

    // ================================================================== browsers

    /** Address-bar view IDs per known browser (Custom Tabs run inside the browser package). */
    val BROWSER_URL_BAR_IDS: Map<String, List<String>> = mapOf(
        "com.android.chrome" to listOf("url_bar", "title_url_container", "omnibox_text_field"),
        "com.chrome.beta" to listOf("url_bar", "title_url_container"),
        "com.sec.android.app.sbrowser" to listOf("location_bar_edit_text", "custom_tab_toolbar_url_text"),
        "com.sec.android.app.sbrowser.beta" to listOf("location_bar_edit_text"),
        "org.mozilla.firefox" to listOf("mozac_browser_toolbar_url_view", "url_bar_title"),
        "org.mozilla.focus" to listOf("mozac_browser_toolbar_url_view", "display_url"),
        "com.brave.browser" to listOf("url_bar", "title_url_container"),
        "com.microsoft.emmx" to listOf("url_bar", "title_url_container"),
        "com.opera.browser" to listOf("url_field", "url_bar"),
        "com.opera.mini.native" to listOf("url_field", "url_bar"),
        "com.duckduckgo.mobile.android" to listOf("omnibarTextInput"),
        "com.vivaldi.browser" to listOf("url_bar", "title_url_container"),
    )

    val KNOWN_BROWSER_PACKAGES: Set<String> = BROWSER_URL_BAR_IDS.keys

    /** Tried (with the window's own package prefix) for browsers/Custom Tabs we don't know. */
    val GENERIC_URL_BAR_ID_NAMES: List<String> = listOf(
        "url_bar",
        "location_bar_edit_text",
        "mozac_browser_toolbar_url_view",
        "omnibox_text_field",
        "title_url_container",
        "url_field",
    )

    /** View-ID fragments that mark an unknown browser's address bar (top of window only). */
    val URL_BAR_ID_HINTS: List<String> = listOf("url", "omnibox", "location_bar", "address_bar", "addressbar")

    /** Address bar must lie in the top part of the window. */
    const val URL_BAR_REGION: Float = 0.25f

    /** Never treated as browsers even if they handle https links. */
    val NEVER_BROWSER_PACKAGES: Set<String> = setOf(YOUTUBE_PACKAGE) + INSTAGRAM_PACKAGES

    /**
     * Applied to the normalized address-bar text (trimmed, lowercased, scheme removed).
     * Anything else — youtube.com/watch, instagram.com/direct|stories|p/... — is allowed.
     */
    val BLOCKED_URL_PATTERNS: List<Regex> = listOf(
        Regex("""^(?:www\.|m\.)?youtube\.com/shorts(?:/|\?|$)"""),
        Regex("""^(?:www\.)?youtu\.be/shorts(?:/|\?|$)"""),
        Regex("""^(?:www\.|m\.)?instagram\.com/(?:reels?|share/reel|[^/]+/reel)(?:/|\?|$)"""),
    )

    // ================================================================== anti-tamper

    const val SETTINGS_PACKAGE: String = "com.android.settings"

    /** Every screen of these packages is off-limits while locked. */
    val FULLY_BLOCKED_PACKAGES_WHILE_LOCKED: Set<String> = setOf(
        "com.samsung.accessibility",        // One UI Accessibility settings
        "com.samsung.knox.securefolder",    // Samsung Secure Folder
    )

    /** Settings screen titles that are off-limits while locked (matched exactly, any case). */
    val SETTINGS_BLOCKED_TITLES: List<String> = listOf(
        "Accessibility",
        "Device admin apps",
        "Device admin app",
        "Device administrators",
        "Device administrator",
        "Date and time",
        "Date & time",
        "Private space",
    )

    /** Settings activity class-name fragments that are off-limits while locked. */
    val SETTINGS_BLOCKED_CLASS_HINTS: List<String> = listOf(
        "DeviceAdminAdd",
        "DeviceAdminSettings",
        "AccessibilitySettings",
        "ToggleAccessibilityService",
        "AccessibilityServiceWarning",
        "DateTimeSettings",
        "PrivateSpace",
    )

    /** View-ID fragments identifying a screen's title bar (Samsung + AOSP). */
    val TITLE_CONTAINER_ID_HINTS: List<String> = listOf(
        "toolbar",
        "action_bar",
        "app_bar",
        "appbar",
        "collapsing",
    )

    /** Screen titles must lie in the top part of the window. */
    const val TITLE_REGION: Float = 0.30f

    /**
     * Buttons that only exist on an app's own App Info / Storage screens. Combined with this
     * app's label on the same screen they identify OUR App Info, Force Stop or Clear Data page.
     */
    val APP_INFO_ACTION_LABELS: List<String> = listOf(
        "Force stop",
        "Clear data",
        "Clear storage",
        "Clear cache",
        "Uninstall",
    )

    /** Packages that show uninstall confirmations. Blocked only when they name THIS app. */
    val UNINSTALLER_PACKAGES: Set<String> = setOf(
        "com.google.android.packageinstaller",
        "com.android.packageinstaller",
        "com.android.vending",
        "com.samsung.android.lool",
    )

    const val UNINSTALL_KEYWORD: String = "Uninstall"
}
