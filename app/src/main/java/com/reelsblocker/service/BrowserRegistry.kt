package com.reelsblocker.service

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import com.reelsblocker.core.SafeLog

/**
 * Known browsers plus any other installed app that can open arbitrary https links (discovered
 * through package visibility <queries> in the manifest). Chrome Custom Tabs run inside the
 * browser's own package, so they are covered automatically.
 */
internal class BrowserRegistry(private val context: Context) {

    @Volatile
    private var packages: Set<String> = BlockerSignatures.KNOWN_BROWSER_PACKAGES

    fun isBrowser(packageName: String): Boolean = packageName in packages

    fun refresh() {
        val discovered = try {
            val probe = Intent(Intent.ACTION_VIEW, Uri.parse(PROBE_URL))
                .addCategory(Intent.CATEGORY_BROWSABLE)
            context.packageManager
                .queryIntentActivities(
                    probe,
                    PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
                )
                .mapNotNull { it.activityInfo?.packageName }
                .filterNot { it in BlockerSignatures.NEVER_BROWSER_PACKAGES || it == context.packageName }
                .toSet()
        } catch (e: RuntimeException) {
            SafeLog.w("Browser discovery failed", e)
            emptySet()
        }
        packages = BlockerSignatures.KNOWN_BROWSER_PACKAGES + discovered
    }

    private companion object {
        /** Neutral reserved domain: no app verifies it, so only general browsers resolve it. */
        const val PROBE_URL = "https://example.com/"
    }
}
