package com.vdbrowser.app

import android.webkit.WebView

/**
 * A single browser tab: its own WebView (with independent history and scroll
 * position) and its own media sniffer so detected videos are scoped per tab.
 */
class Tab(val webView: WebView) {
    val sniffer = MediaSniffer()
    var title: String = "New Tab"
    var url: String = ""
    var favicon: android.graphics.Bitmap? = null
    var preview: android.graphics.Bitmap? = null
    /** True for a fresh "New tab" until it loads its first page. */
    var showingStart: Boolean = false
    /** Restored from the last session but not loaded until the tab is first shown. */
    var pendingUrl: String? = null
    var groupId: String? = null
    /** Private tab: separate cookie profile, never saved to history or the session. */
    var incognito: Boolean = false
    /** Last finger-down position on the page, in view pixels. */
    var lastTouchX: Float = 0f
    var lastTouchY: Float = 0f
    /** Set while a new pop-up window is kept off-screen, before it's allowed or blocked. */
    var popupProbe: PopupProbe? = null
    fun isProbe() = popupProbe != null
    /** Until this time, cross-site redirects of this page without a tap are blocked. */
    var redirectGuardUntil: Long = 0L
}

/** What the user tapped when a page opened a new window. */
class PopupProbe(
    val tappedHref: String?,
    val tappedImageLink: Boolean,
    val openerHost: String?
) {
    /** Page's own verdict on the tapped link: "ok", "overlay", "none"; null while pending. */
    var tapVerdict: String? = null
    /** First real URL, held while the verdict is still pending. */
    var pendingUrl: String? = null
}
