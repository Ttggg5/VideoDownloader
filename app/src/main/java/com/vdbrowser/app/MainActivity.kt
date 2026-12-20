package com.vdbrowser.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.view.WindowManager
import android.graphics.Bitmap
import android.os.Build
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.color.MaterialColors
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.vdbrowser.app.databinding.ActivityMainBinding
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding

    private val tabs = mutableListOf<Tab>()
    private var currentIndex = 0
    /** A video (or other element) shown full screen by the page, if any. */
    private var fullscreenView: View? = null
    private var fullscreenCallback: WebChromeClient.CustomViewCallback? = null
    private val currentTab get() = tabs[currentIndex]

    private var barHidden = false
    private var scrollAccum = 0
    private val barInterpolator = android.view.animation.PathInterpolator(0.4f, 0f, 0.2f, 1f)
    private var badgeTab: Tab? = null
    private var badgeCount = 0
    private val incognitoProfileSupported by lazy {
        WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)
    }
    private var sharedCookieWarned = false
    /** Tabs closed but still undoable; destroyed when their snackbar ends. */
    private val pendingClosed = mutableListOf<Tab>()

    private var adBlockEnabled = true
    private var tabStripAdapter: TabStripAdapter? = null
    private var isWide = false

    // User options (persisted in the "settings" SharedPreferences).
    private var minSizeBytes = 0L
    private var gestureSwipe = true
    private var gestureHold = true
    private var gestureVideo = true
    private var videoGestures: VideoGestureLayer? = null
    private var desktopMode = false
    private var searchEngine = "google"
    private var textZoom = 100

    private val mobileUa by lazy {
        WebSettings.getDefaultUserAgent(this).replace("; wv", "")
    }

    /** User-agent in effect, captured for off-main-thread size fetches. */
    @Volatile
    private var currentUa: String = ""

    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusUpdater = object : Runnable {
        override fun run() {
            updateDownloadStatus()
            statusHandler.postDelayed(this, 800)
        }
    }

    /**
     * Find the href of a long-pressed image link. requestFocusNodeHref reports
     * the *focused* node, which can be a link touched earlier, so its answer is
     * only trusted when its image src matches the pressed image; otherwise the
     * link is looked up at the touch point in the page.
     */
    private fun resolveImageLink(web: WebView, tab: Tab, imageSrc: String?) {
        val reply = Handler(Looper.getMainLooper()) { msg ->
            val href = msg.data?.getString("url")
            val src = msg.data?.getString("src")
            if (!href.isNullOrBlank() && !imageSrc.isNullOrBlank() && src == imageSrc) {
                showLinkMenu(href, imageSrc)
            } else {
                linkAtTouchPoint(web, tab) { found ->
                    if (found != null || !imageSrc.isNullOrBlank()) showLinkMenu(found, imageSrc)
                }
            }
            true
        }
        web.requestFocusNodeHref(reply.obtainMessage())
    }

    private fun linkAtTouchPoint(web: WebView, tab: Tab, onResult: (String?) -> Unit) {
        @Suppress("DEPRECATION")
        val scale = web.scale.takeIf { it > 0f } ?: resources.displayMetrics.density
        val x = tab.lastTouchX / scale
        val y = tab.lastTouchY / scale
        val js = "(function(){var e=document.elementFromPoint($x,$y);" +
            "var a=e&&e.closest?e.closest('a[href]'):null;return a?a.href:null;})()"
        web.evaluateJavascript(js) { result ->
            val href = runCatching { org.json.JSONTokener(result).nextValue() as? String }.getOrNull()
            onResult(href?.takeIf { it.isNotBlank() })
        }
    }

    /**
     * Run [showMenu] unless the press is on a video thumbnail that plays a
     * preview while held: opening a sheet would cancel the touch and stop it.
     */
    private fun unlessPreview(web: WebView, tab: Tab, showMenu: () -> Unit) {
        @Suppress("DEPRECATION")
        val scale = web.scale.takeIf { it > 0f } ?: resources.displayMetrics.density
        val x = tab.lastTouchX / scale
        val y = tab.lastTouchY / scale
        web.evaluateJavascript(MediaScanJs.previewCheck(x, y)) { result ->
            if (result != "true") showMenu()
        }
    }

    /** Visible text of the link under the last touch (for "Copy link text"). */
    private fun linkTextAtTouchPoint(web: WebView, tab: Tab, onResult: (String?) -> Unit) {
        @Suppress("DEPRECATION")
        val scale = web.scale.takeIf { it > 0f } ?: resources.displayMetrics.density
        val x = tab.lastTouchX / scale
        val y = tab.lastTouchY / scale
        val js = "(function(){var e=document.elementFromPoint($x,$y);" +
            "var a=e&&e.closest?e.closest('a[href]'):null;" +
            "return a?(a.innerText||a.title||'').trim().substring(0,300):null;})()"
        web.evaluateJavascript(js) { result ->
            val text = runCatching { org.json.JSONTokener(result).nextValue() as? String }.getOrNull()
            onResult(text?.replace(Regex("\\s+"), " ")?.trim()?.takeIf { it.isNotBlank() })
        }
    }

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* ignored */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val prefs = getSharedPreferences("settings", MODE_PRIVATE)
        adBlockEnabled = prefs.getBoolean("adblock", true)
        minSizeBytes = prefs.getLong("min_size", 0L)
        desktopMode = prefs.getBoolean("desktop", false)
        searchEngine = prefs.getString("search_engine", "google") ?: "google"
        textZoom = prefs.getInt("text_zoom", 100)
        currentUa = if (desktopMode) DESKTOP_UA else mobileUa
        AdBlocker.init(applicationContext)

        isWide = resources.getBoolean(R.bool.is_wide)
        wipeIncognitoIfDone()   // leftovers if the app was killed with incognito tabs open
        requestNotificationPermissionIfNeeded()
        setupUi()
        setupBackNavigation()

        val shared = resolveInitialUrl(intent)
        val restored = prefs.getBoolean("restore_tabs", true) && restoreSession()
        when {
            shared != null -> addTabAndSelect(createTab(shared))
            !restored -> openNewTab()
        }

        if (savedInstanceState == null) checkForUpdatesQuietly()
    }

    // ------------------------------------------------------------- Session

    /** Tabs worth reopening next time: real pages only (no blank start pages). */
    private fun sessionTabs(): List<Tab> =
        tabs.filter { !it.incognito && (it.pendingUrl ?: it.url).isNotBlank() }

    private fun saveSession() {
        if (tabs.isEmpty()) return
        TabGroups.prune(this, (tabs + pendingClosed).mapNotNullTo(HashSet()) { it.groupId })
        val keep = sessionTabs()
        Session.save(
            this,
            keep.map { Session.SavedTab(it.pendingUrl ?: it.url, it.title, it.groupId) },
            keep.indexOf(currentTab).coerceAtLeast(0)
        )
    }

    /**
     * Rebuild last session's tabs. Only the selected one loads now; the rest
     * load the first time they're opened, so startup stays quick.
     */
    private fun restoreSession(): Boolean {
        val saved = Session.load(this) ?: return false
        saved.tabs.forEach { s ->
            val tab = createTab(null)
            tab.url = s.url
            tab.title = s.title.ifBlank { s.url }
            tab.groupId = s.group
            tab.pendingUrl = s.url
            tabs.add(tab)
        }
        selectTab(saved.current)
        return true
    }

    // ------------------------------------------------------------- Updates

    /** At most once a day, look for a newer release and offer it. */
    private fun checkForUpdatesQuietly() {
        val now = System.currentTimeMillis()
        if (now - prefs().getLong("last_update_check", 0L) < UPDATE_CHECK_INTERVAL_MS) return
        Updater.check { result ->
            if (result !is Updater.CheckResult.Failed) {
                prefs().edit().putLong("last_update_check", now).apply()
            }
            if (result is Updater.CheckResult.Available && !isFinishing) {
                UpdatePrompt.show(this, result.update, binding.root)
            }
        }
    }

    /**
     * We handle configuration changes ourselves (see the manifest) so tabs and
     * their WebViews survive. When the width crosses the sw600dp threshold we
     * re-inflate the matching layout and re-attach the current tab, preserving
     * all state.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val nowWide = resources.getBoolean(R.bool.is_wide)
        if (nowWide != isWide) {
            isWide = nowWide
            rebindLayout()
        }
    }

    private fun rebindLayout() {
        val editing = binding.urlBar.hasFocus()
        val pendingText = binding.urlBar.text?.toString()

        // Detach the live WebView so it isn't destroyed with the old view tree.
        (currentTab.webView.parent as? ViewGroup)?.removeView(currentTab.webView)

        tabStripAdapter = null
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        setupUi()
        selectTab(currentIndex)   // re-attaches the WebView and refreshes the bars
        updateDownloadStatus()

        if (editing) {
            binding.urlBar.setText(pendingText)
            binding.urlBar.requestFocus()
        }
    }

    // ---------------------------------------------------------------- Tabs

    @SuppressLint("SetJavaScriptEnabled")
    private fun createTab(url: String?, incognito: Boolean = false): Tab {
        val web = WebView(this)
        // The profile must be set before the WebView is used for anything.
        if (incognito && incognitoProfileSupported) {
            runCatching { WebViewCompat.setProfile(web, INCOGNITO_PROFILE) }
        }
        web.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        val tab = Tab(web)
        tab.incognito = incognito
        configureWebView(web, tab)
        if (incognito && !incognitoProfileSupported) web.settings.cacheMode = WebSettings.LOAD_NO_CACHE
        if (!url.isNullOrBlank()) {
            tab.url = url
            web.loadUrl(url)
        }
        return tab
    }

    private fun addTabAndSelect(tab: Tab) {
        tabs.add(tab)
        selectTab(tabs.size - 1)
    }

    /** A blank tab that shows the start page until it navigates somewhere. */
    /** Show the start page in the current tab; the page stays underneath for Back. */
    private fun goHome() {
        if (currentTab.showingStart) return
        capturePreview(currentTab)
        currentTab.showingStart = true
        closeFindBar()
        hideSuggestions()
        binding.urlBar.setText("")
        updateStartPage()
        updateNavButtons()
        showBar()
    }

    /** If the start page covers a loaded page, go back to that page. */
    private fun leaveStartPage(): Boolean {
        val tab = currentTab
        if (!tab.showingStart || tab.url.isBlank()) return false
        tab.showingStart = false
        if (!binding.urlBar.hasFocus()) binding.urlBar.setText(tab.url)
        updateStartPage()
        updateNavButtons()
        return true
    }

    private fun openNewTab(incognito: Boolean = false) {
        addTabAndSelect(createTab(null, incognito).also { it.showingStart = true })
        if (incognito && !incognitoProfileSupported && !sharedCookieWarned) {
            sharedCookieWarned = true
            snack(null, getString(R.string.incognito_shared_cookies))
        }
    }

    /** Once no incognito tab is left, delete its profile: cookies, storage and cache. */
    private fun wipeIncognitoIfDone() {
        if (!incognitoProfileSupported) return
        if (tabs.any { it.incognito } || pendingClosed.any { it.incognito }) return
        runCatching { ProfileStore.getInstance().deleteProfile(INCOGNITO_PROFILE) }
    }

    /** Dark bar and address pill for incognito tabs, theme colors otherwise. */
    private fun applyChromeLook() {
        val inc = currentTab.incognito
        val on = if (inc) ContextCompat.getColor(this, R.color.incognito_on)
        else MaterialColors.getColor(binding.urlBar, com.google.android.material.R.attr.colorOnSurface)
        val onVar = if (inc) ContextCompat.getColor(this, R.color.incognito_on_variant)
        else MaterialColors.getColor(binding.urlBar, com.google.android.material.R.attr.colorOnSurfaceVariant)
        val onVarList = android.content.res.ColorStateList.valueOf(onVar)

        binding.urlPill.setBackgroundResource(if (inc) R.drawable.bg_urlbar_incognito else R.drawable.bg_urlbar)
        binding.findBar.setBackgroundResource(if (inc) R.drawable.bg_urlbar_incognito else R.drawable.bg_urlbar)
        binding.urlBar.setTextColor(on)
        binding.urlBar.setHintTextColor(onVar)
        binding.findInput.setTextColor(on)
        binding.findInput.setHintTextColor(onVar)
        binding.findCount.setTextColor(onVar)
        updateUrlBarIcon()
        listOf(binding.urlLeadingIcon, binding.findPrev, binding.findNext, binding.findClose)
            .forEach { androidx.core.widget.ImageViewCompat.setImageTintList(it, onVarList) }

        // On phones the nav buttons sit on the bar itself, so they follow it too.
        binding.bottomBar?.let { bar ->
            bar.setBackgroundResource(if (inc) R.drawable.bg_bottom_toolbar_incognito else R.drawable.bg_bottom_toolbar)
            listOf(binding.btnBack, binding.btnForward, binding.btnHome, binding.btnMenu, binding.btnDownloads.dlIcon)
                .forEach { androidx.core.widget.ImageViewCompat.setImageTintList(it, onVarList) }
            binding.tabCount.setTextColor(onVar)
            // Recolor only the outline: tinting a stroke-only shape also fills it,
            // which hid the count behind a solid square.
            (binding.tabCount.background?.mutate() as? android.graphics.drawable.GradientDrawable)
                ?.setStroke(dp(2), onVar)
        }
    }

    private fun updateStartPage() {
        val page = binding.startPage
        val show = currentTab.showingStart
        page.root.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val inc = currentTab.incognito
        page.startHero.setBackgroundResource(if (inc) R.drawable.bg_hero_incognito else R.drawable.bg_hero)
        page.startHeroIcon.setImageResource(if (inc) R.drawable.ic_incognito else R.drawable.ic_download)
        page.startHeroTitle.setText(if (inc) R.string.incognito else R.string.app_name)
        page.startHeroSubtitle.visibility = if (inc) View.VISIBLE else View.GONE
        val items = SpeedDial.tiles(this, if (isWide) 36 else 24)
        page.startEmpty.visibility = View.GONE
        page.startTiles.layoutManager =
            androidx.recyclerview.widget.GridLayoutManager(this, if (isWide) 6 else 4)
        page.startTiles.adapter = StartTileAdapter(
            items,
            onOpen = { tile -> navigate(tile.url) },
            onLongPress = { tile, anchor -> showTileMenu(tile, anchor) },
            onAdd = { showSiteDialog(null) }
        )
        page.startTiles.scheduleLayoutAnimation()
    }

    private fun showTileMenu(tile: SpeedDial.Tile, anchor: View) {
        val menu = androidx.appcompat.widget.PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, R.string.edit)
        menu.menu.add(0, 2, 1, R.string.remove)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showSiteDialog(tile)
                2 -> {
                    val index = SpeedDial.unpin(this, tile.url)
                    updateStartPage()
                    snack(null, getString(R.string.site_removed), R.string.undo) {
                        SpeedDial.pin(this, tile.title, tile.url, index)
                        updateStartPage()
                    }
                }
            }
            true
        }
        menu.show()
    }

    /** Add a site to the speed dial, or edit an existing tile (which pins it). */
    private fun showSiteDialog(tile: SpeedDial.Tile?) {
        val content = layoutInflater.inflate(R.layout.dialog_site, null)
        val name = content.findViewById<android.widget.EditText>(R.id.siteName)
        val address = content.findViewById<android.widget.EditText>(R.id.siteUrl)
        tile?.let { name.setText(it.title); address.setText(it.url) }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (tile == null) R.string.add_site else R.string.edit_site)
            .setView(content)
            .setPositiveButton(R.string.save) { _, _ ->
                val raw = address.text.toString().trim()
                if (raw.isEmpty()) return@setPositiveButton
                val url = if (raw.startsWith("http://") || raw.startsWith("https://")) raw else "https://$raw"
                val title = name.text.toString().trim()
                if (tile != null && tile.pinned) SpeedDial.update(this, tile.url, title.ifBlank { SpeedDial.host(url) }, url)
                else SpeedDial.pin(this, title, url)
                updateStartPage()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        exitFullscreen()
        tabs.firstOrNull { it.webView.parent === binding.webContainer }?.let { capturePreview(it) }
        currentIndex = index
        currentTab.pendingUrl?.let { url ->
            currentTab.pendingUrl = null
            currentTab.webView.loadUrl(url)
        }
        val web = currentTab.webView
        (web.parent as? ViewGroup)?.removeView(web)
        binding.webContainer.removeAllViews()
        binding.webContainer.addView(web)

        if (!binding.urlBar.hasFocus()) binding.urlBar.setText(currentTab.url)
        updateBadge()
        updateNavButtons()
        updateTabCount()
        updateUrlBarIcon()
        updateStartPage()
        applyChromeLook()
        closeFindBar()
        scrollAccum = 0
        showBar()
    }

    /** Snapshot the visible part of a tab's page at reduced size for the tab grid. */
    private fun capturePreview(tab: Tab) {
        if (tab.showingStart) { tab.preview = null; return }
        val web = tab.webView
        if (web.width <= 0 || web.height <= 0 || !web.isAttachedToWindow) return
        val scale = 0.4f
        val w = (web.width * scale).toInt().coerceAtLeast(1)
        val h = (web.height * scale).toInt().coerceAtLeast(1)
        val bmp = runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565) }.getOrNull() ?: return
        runCatching {
            val canvas = android.graphics.Canvas(bmp)
            canvas.scale(scale, scale)
            canvas.translate(-web.scrollX.toFloat(), -web.scrollY.toFloat())
            web.draw(canvas)
            tab.preview = bmp
        }
    }

    /**
     * Decide what a pop-up probe (a new window kept off-screen) does once its
     * first real URL is known. Returns true if the probe was handled (blocked).
     */
    private fun resolveProbe(tab: Tab, url: String?): Boolean {
        val probe = tab.popupProbe ?: return false
        if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return false
        val host = hostOf(url)
        val sameSite = host != null && host == probe.openerHost
        val toTappedLink = probe.tappedHref != null &&
            (url == probe.tappedHref || (host != null && host == hostOf(probe.tappedHref)))
        // A link to another site must also have been a real, visible link
        // (not a transparent overlay covering the page); wait for the page's verdict.
        if (toTappedLink && !sameSite && !AdBlocker.isAdHost(url) && probe.tapVerdict == null) {
            probe.pendingUrl = url
            return false
        }
        tab.popupProbe = null
        val allowed = !AdBlocker.isAdHost(url) && when {
            toTappedLink -> sameSite || probe.tapVerdict != "overlay"
            probe.tappedImageLink -> sameSite && probe.tapVerdict != "overlay"
            else -> false
        }
        if (allowed) {
            binding.root.post { addTabAndSelect(tab) }
            return false
        }
        tab.webView.stopLoading()
        binding.root.post { tab.webView.destroy() }
        if (!AdBlocker.isAdHost(url)) {
            snack(null, getString(R.string.popup_blocked), R.string.open) {
                addTabAndSelect(createTab(url, tab.incognito))
            }
        }
        return true
    }

    private fun hostOf(url: String): String? =
        runCatching { Uri.parse(url).host }.getOrNull()?.lowercase()?.removePrefix("www.")

    /**
     * Close a tab with an Undo snackbar. The WebView is only destroyed once the
     * snackbar goes away without Undo, so restoring keeps the page and history.
     */
    private fun closeTab(index: Int, snackHost: View? = null, onRestored: () -> Unit = {}) {
        if (index !in tabs.indices) return
        val wasCurrent = index == currentIndex
        val tab = tabs.removeAt(index)
        (tab.webView.parent as? ViewGroup)?.removeView(tab.webView)
        pendingClosed.add(tab)

        if (tabs.isEmpty()) {
            openNewTab()
        } else {
            val target = if (index < currentIndex) currentIndex - 1
            else currentIndex.coerceAtMost(tabs.size - 1)
            selectTab(target)
        }

        snack(
            snackHost, getString(R.string.tab_closed), R.string.undo,
            onEnd = { undone ->
                if (pendingClosed.remove(tab) && !undone) {
                    tab.webView.destroy()
                    if (tab.incognito) wipeIncognitoIfDone()
                }
            }
        ) {
            val at = index.coerceAtMost(tabs.size)
            if (!wasCurrent && at <= currentIndex) currentIndex++
            tabs.add(at, tab)
            if (wasCurrent) selectTab(at) else updateTabCount()
            onRestored()
        }
    }

    /**
     * Show a snackbar on [host] (a sheet's content, so it appears above the
     * sheet) or on the main screen, kept clear of the floating bottom bar.
     */
    private fun snack(
        host: View?,
        text: CharSequence,
        actionRes: Int = 0,
        onEnd: ((undone: Boolean) -> Unit)? = null,
        action: (() -> Unit)? = null
    ) {
        val bar = Snackbar.make(host ?: binding.root, text, Snackbar.LENGTH_LONG)
        if (host == null) binding.bottomBar?.let { if (!barHidden) bar.anchorView = it }
        if (actionRes != 0 && action != null) bar.setAction(actionRes) { action() }
        if (onEnd != null) {
            bar.addCallback(object : Snackbar.Callback() {
                override fun onDismissed(transientBottomBar: Snackbar?, event: Int) {
                    onEnd(event == DISMISS_EVENT_ACTION)
                }
            })
        }
        bar.show()
    }

    private fun updateTabCount() {
        binding.tabCount.text = tabs.size.toString()
        tabStripAdapter?.notifyDataSetChanged()
        binding.tabStrip?.let { strip -> strip.post { strip.scrollToPosition(currentIndex) } }
    }

    /** Open a URL in a new tab without leaving the current one. */
    private fun openInBackgroundTab(url: String) {
        val tab = createTab(url, currentTab.incognito)
        tabs.add(tab)
        updateTabCount()
        snack(null, getString(R.string.opened_in_new_tab), R.string.switch_to_tab) {
            val i = tabs.indexOf(tab)
            if (i >= 0) selectTab(i)
        }
    }

    /**
     * Long-press menu for a link and/or an image. [link] is null for a plain
     * image; [image] is null for a text link.
     */
    /**
     * Make a scrolling bottom sheet open fully expanded at its top: focus stays
     * on the scroll view (not a row it would scroll to). Returns a function that
     * re-anchors to the top after late content changes, until the user scrolls.
     */
    private fun openAtTop(sheet: BottomSheetDialog, scroller: View): () -> Unit {
        (scroller as? ViewGroup)?.let {
            it.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
            it.isFocusableInTouchMode = true
            it.requestFocus()
        }
        var userScrolled = false
        scroller.setOnTouchListener { _, e ->
            if (e.actionMasked == MotionEvent.ACTION_MOVE) userScrolled = true
            false
        }
        val scrollTop = {
            if (!userScrolled) scroller.post {
                if (scroller is RecyclerView) scroller.scrollToPosition(0) else scroller.scrollTo(0, 0)
            }
        }
        sheet.behavior.skipCollapsed = true
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        sheet.setOnShowListener { scrollTop() }
        return { scrollTop() }
    }

    private fun showLinkMenu(link: String?, image: String?) {
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.sheet_link, null)
        sheet.setContentView(content)
        val scrollTop = openAtTop(sheet, content)
        fun row(id: Int) = content.findViewById<View>(id)
        fun action(id: Int, block: () -> Unit) = row(id).setOnClickListener { sheet.dismiss(); block() }

        // Header: thumbnail for images, the link (or image) address, and the link text when known.
        val title = content.findViewById<TextView>(R.id.linkTitle)
        content.findViewById<TextView>(R.id.linkUrl).text = link ?: image
        val thumb = content.findViewById<android.widget.ImageView>(R.id.linkThumb)
        if (image != null && isFetchable(image)) {
            content.findViewById<View>(R.id.linkIcon).visibility = View.GONE
            thumb.visibility = View.VISIBLE
            loadImageThumb(image) { bmp -> if (bmp != null) { thumb.setImageBitmap(bmp); scrollTop() } }
        }

        // ---- Link actions
        val isWeb = link != null && isFetchable(link)
        row(R.id.linkSection).visibility = if (link != null) View.VISIBLE else View.GONE
        // javascript:, mailto:, #... links can't be loaded in a tab or downloaded.
        listOf(R.id.linkOpenNewTab, R.id.linkOpenSwitch, R.id.linkOpenIncognito, R.id.linkPreview,
            R.id.linkDivider1, R.id.linkDownload, R.id.linkShare, R.id.linkBookmark)
            .forEach { row(it).visibility = if (isWeb) View.VISIBLE else View.GONE }
        row(R.id.linkOpenIncognito).visibility =
            if (isWeb && !currentTab.incognito) View.VISIBLE else View.GONE
        row(R.id.linkCopyText).visibility = View.GONE
        var linkText: String? = null
        if (link != null) {
            linkTextAtTouchPoint(currentTab.webView, currentTab) { text ->
                linkText = text
                if (text != null && sheet.isShowing) {
                    title.text = text
                    title.visibility = View.VISIBLE
                    row(R.id.linkCopyText).visibility = View.VISIBLE
                    scrollTop()
                }
            }
            action(R.id.linkOpenNewTab) { openInBackgroundTab(link) }
            action(R.id.linkOpenSwitch) { addTabAndSelect(createTab(link, currentTab.incognito)) }
            action(R.id.linkOpenIncognito) { addTabAndSelect(createTab(link, incognito = true)) }
            action(R.id.linkPreview) { showPreview(link) }
            action(R.id.linkDownload) { downloadLink(link) }
            action(R.id.linkCopy) { copyText(link, R.string.link_copied) }
            action(R.id.linkCopyText) { linkText?.let { copyText(it, R.string.text_copied) } }
            action(R.id.linkShare) { shareText(link, linkText) }
            action(R.id.linkBookmark) {
                Bookmarks.add(this, linkText ?: SpeedDial.host(link), link)
                snack(null, getString(R.string.bookmark_added))
            }
        }

        // ---- Image actions (data:/blob: images have no address to open or fetch)
        if (image != null && isFetchable(image)) {
            row(R.id.imageSection).visibility = View.VISIBLE
            row(R.id.imageDivider).visibility = if (link != null) View.VISIBLE else View.GONE
            action(R.id.imageOpen) { openInBackgroundTab(image) }
            action(R.id.imageDownload) { downloadImage(image) }
            action(R.id.imageCopy) { copyText(image, R.string.link_copied) }
            action(R.id.imageShare) { shareImage(image) }
        }
        sheet.show()
    }

    /** Small preview of a page image for the menu header (decoded at reduced size). */
    private fun loadImageThumb(url: String, onResult: (Bitmap?) -> Unit) {
        val referer = currentTab.url
        val ua = currentUa
        Thread {
            val bmp = runCatching {
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 8000
                conn.readTimeout = 8000
                conn.setRequestProperty("User-Agent", ua)
                if (referer.isNotBlank()) conn.setRequestProperty("Referer", referer)
                try {
                    val bytes = conn.inputStream.use { it.readBytes() }
                    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 160 && bounds.outHeight / (sample * 2) >= 160) sample *= 2
                    android.graphics.BitmapFactory.decodeByteArray(
                        bytes, 0, bytes.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
                    )
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            runOnUiThread { onResult(bmp) }
        }.start()
    }

    private fun isFetchable(url: String) =
        url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun copyText(text: String, toast: Int) {
        val clip = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
        clip.setPrimaryClip(ClipData.newPlainText("text", text))
        snack(null, getString(toast))
    }

    private fun shareText(url: String, subject: String?) {
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, url)
        subject?.let { send.putExtra(Intent.EXTRA_SUBJECT, it) }
        startActivity(Intent.createChooser(send, getString(R.string.share_link)))
    }

    /**
     * A link to a file downloads directly; a link to a page is scanned in the
     * background for videos, the same way as sharing it to "Download video".
     */
    private fun downloadLink(url: String) {
        val name = URLUtil.guessFileName(url, null, null)
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext in DIRECT_DOWNLOAD_EXTS) {
            DownloadHelper.enqueue(this, MediaItem(url, ext, name, isStream = ext == "m3u8"), currentTab.url, currentUa)
        } else {
            startActivity(
                Intent(this, ShareDownloadActivity::class.java)
                    .setAction(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, url)
            )
        }
    }

    private fun imageName(url: String): Pair<String, String> {
        val guessed = URLUtil.guessFileName(url, null, "image/*")
        val ext = guessed.substringAfterLast('.', "").lowercase()
            .takeIf { it in IMAGE_EXTS } ?: "jpg"
        val base = guessed.substringBeforeLast('.').ifBlank { "image" }
        return "$base.$ext" to ext
    }

    private fun downloadImage(url: String) {
        val (name, ext) = imageName(url)
        DownloadHelper.enqueue(this, MediaItem(url, ext, name, isStream = false), currentTab.url, currentUa, name)
    }

    /** Fetch the image into the app cache and hand the file to the share sheet. */
    private fun shareImage(url: String) {
        val (name, ext) = imageName(url)
        val referer = currentTab.url
        val ua = currentUa
        Thread {
            val file = runCatching {
                val dir = java.io.File(cacheDir, "shared").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val out = java.io.File(dir, name)
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 15_000
                conn.setRequestProperty("User-Agent", ua)
                if (referer.isNotBlank()) conn.setRequestProperty("Referer", referer)
                CookieManager.getInstance().getCookie(url)?.let { conn.setRequestProperty("Cookie", it) }
                try {
                    if (conn.responseCode !in 200..299) null
                    else { conn.inputStream.use { input -> out.outputStream().use { input.copyTo(it) } }; out }
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            runOnUiThread {
                if (file == null || isFinishing) {
                    snack(null, getString(R.string.image_share_failed))
                    return@runOnUiThread
                }
                val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.updates", file)
                val send = Intent(Intent.ACTION_SEND)
                    .setType(if (ext == "jpg") "image/jpeg" else "image/$ext")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(send, getString(R.string.share_image)))
            }
        }.start()
    }

    /** Chrome-style "Preview page": the link in a sheet over the current page. */
    @SuppressLint("SetJavaScriptEnabled")
    private fun showPreview(url: String) {
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.sheet_preview, null)
        sheet.setContentView(content)
        val holder = content.findViewById<FrameLayout>(R.id.previewHolder)
        holder.layoutParams.height = (resources.displayMetrics.heightPixels * 0.72f).toInt()
        val titleView = content.findViewById<TextView>(R.id.previewTitle)
        val hostView = content.findViewById<TextView>(R.id.previewHost)
        val progress = content.findViewById<View>(R.id.previewProgress)
        hostView.text = SpeedDial.host(url)

        val incognito = currentTab.incognito
        val web = WebView(this)
        // Like incognito tabs, a preview opened from one must not touch normal cookies.
        if (incognito && incognitoProfileSupported) {
            runCatching { WebViewCompat.setProfile(web, INCOGNITO_PROFILE) }
        }
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = currentUa
            textZoom = this@MainActivity.textZoom
        }
        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val u = request?.url?.toString() ?: return null
                return if (adBlockEnabled && AdBlocker.shouldBlock(u, request.isForMainFrame)) AdBlocker.blockedResponse(u) else null
            }
            override fun onPageStarted(view: WebView?, u: String?, favicon: Bitmap?) {
                progress.visibility = View.VISIBLE
                u?.let { hostView.text = SpeedDial.host(it) }
            }
            override fun onPageFinished(view: WebView?, u: String?) {
                progress.visibility = View.GONE
                titleView.text = view?.title.orEmpty()
            }
        }
        holder.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        web.loadUrl(url)

        content.findViewById<View>(R.id.previewClose).setOnClickListener { sheet.dismiss() }
        content.findViewById<View>(R.id.previewOpen).setOnClickListener {
            val target = web.url ?: url
            sheet.dismiss()
            addTabAndSelect(createTab(target, incognito))
        }
        // The page scrolls inside the sheet, so the sheet itself must not be dragged.
        sheet.behavior.isDraggable = false
        sheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
        sheet.behavior.skipCollapsed = true
        sheet.setOnDismissListener {
            (web.parent as? ViewGroup)?.removeView(web)
            web.destroy()
        }
        sheet.show()
    }

    /** Refresh the on-top tab strip (e.g. after a title or URL changes). */
    private fun refreshTabStrip() {
        tabStripAdapter?.notifyDataSetChanged()
    }

    @SuppressLint("SetJavaScriptEnabled", "ClickableViewAccessibility")
    private fun configureWebView(web: WebView, tab: Tab) {
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            setSupportMultipleWindows(true)
            javaScriptCanOpenWindowsAutomatically = true
            userAgentString = if (desktopMode) DESKTOP_UA else mobileUa
            textZoom = this@MainActivity.textZoom
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(JsBridge(tab), "VDBridge")
        web.setOnScrollChangeListener { _, _, y, _, oldY -> onPageScrolled(tab, y, oldY) }

        web.setFindListener { active, count, done ->
            if (tab === currentTab && done) {
                binding.findCount.text = if (count == 0) "0/0" else "${active + 1}/$count"
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val target = request?.url?.toString() ?: return false
                if (tab.isProbe() && request.isForMainFrame) {
                    if (resolveProbe(tab, target)) return true
                    if (tab.isProbe()) return false
                }
                if (!adBlockEnabled) return false
                if (AdBlocker.isAdHost(target)) {
                    Toast.makeText(this@MainActivity, R.string.ad_blocked_redirect, Toast.LENGTH_SHORT).show()
                    return true
                }
                // "Tab-under": right after a pop-up, the page sends itself to another site.
                if (request.isForMainFrame && !request.hasGesture() && !request.isRedirect &&
                    System.currentTimeMillis() < tab.redirectGuardUntil &&
                    hostOf(target) != hostOf(tab.url)
                ) {
                    Toast.makeText(this@MainActivity, R.string.ad_blocked_redirect, Toast.LENGTH_SHORT).show()
                    return true
                }
                return false
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (tab.isProbe()) {
                    // Still undecided (e.g. about:blank) or just blocked: no UI updates.
                    if (resolveProbe(tab, url) || tab.isProbe()) return
                }
                if (adBlockEnabled) {
                    view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
                    view?.evaluateJavascript(AdBlocker.TAP_GUARD_JS, null)
                }
                if (tab === currentTab) closeFindBar()
                val hadPage = tab.url.isNotBlank()
                tab.sniffer.clear()
                tab.url = url ?: ""
                tab.favicon = null
                // A blank new tab's first page replaces the start page. After Home, the
                // page underneath may still navigate on its own; that must not close it
                // (user navigation goes through navigate(), which clears the flag itself).
                if (tab.showingStart && !hadPage) {
                    tab.showingStart = false
                    if (tab === currentTab) updateStartPage()
                }
                if (tab === currentTab) {
                    showBar()
                    if (!binding.urlBar.hasFocus() && !tab.showingStart) binding.urlBar.setText(url)
                    updateBadge()
                    updateUrlBarIcon()
                }
                refreshTabStrip()
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                tab.url = url ?: tab.url
                if (adBlockEnabled) {
                    view?.evaluateJavascript(AdBlocker.COSMETIC_JS, null)
                    view?.evaluateJavascript(AdBlocker.TAP_GUARD_JS, null)
                }
                if (tab.isProbe()) return
                injectScanner(view)
                if (tab === currentTab) {
                    updateNavButtons()
                    updateUrlBarIcon()
                }
                refreshTabStrip()
                if (!tab.incognito) {
                    BrowsingHistory.record(this@MainActivity, view?.title ?: tab.title, tab.url)
                }
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                // Runs on a background thread.
                val reqUrl = request?.url?.toString() ?: return null
                if (adBlockEnabled && AdBlocker.shouldBlock(reqUrl, request.isForMainFrame)) {
                    return AdBlocker.blockedResponse(reqUrl)
                }
                val found = tab.sniffer.consider(reqUrl)
                if (found != null) {
                    fetchSize(found, tab)
                    if (tab === currentTab) runOnUiThread { updateBadge() }
                }
                return null
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (tab !== currentTab) return
                binding.progressBar.progress = newProgress
                binding.progressBar.visibility =
                    if (newProgress in 1..99) View.VISIBLE else View.GONE
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                if (!title.isNullOrBlank()) {
                    tab.title = title
                    refreshTabStrip()
                }
            }

            override fun onReceivedIcon(view: WebView?, icon: Bitmap?) {
                if (icon != null) {
                    tab.favicon = icon
                    refreshTabStrip()
                }
            }

            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                enterFullscreen(view, callback, tab)
            }

            override fun onHideCustomView() {
                exitFullscreen()
            }

            override fun onCreateWindow(
                view: WebView?,
                isDialog: Boolean,
                isUserGesture: Boolean,
                resultMsg: Message?
            ): Boolean {
                // Pop-ups the user didn't trigger are ads: block them.
                if (adBlockEnabled && !isUserGesture) return false
                val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
                val newTab = createTab(null, tab.incognito)
                if (adBlockEnabled) {
                    // Keep it off-screen until its destination shows whether the
                    // user asked for it (a tapped link) or a script opened an ad.
                    val hit = view?.hitTestResult
                    val href = hit?.extra?.takeIf {
                        hit.type == WebView.HitTestResult.SRC_ANCHOR_TYPE &&
                            (it.startsWith("http://") || it.startsWith("https://"))
                    }
                    val probe = PopupProbe(
                        tappedHref = href,
                        tappedImageLink = hit?.type == WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE,
                        openerHost = hostOf(tab.url)
                    )
                    newTab.popupProbe = probe
                    // Pop-unders often send this page to an ad right after opening the window.
                    tab.redirectGuardUntil = System.currentTimeMillis() + 4000
                    view?.evaluateJavascript(AdBlocker.LAST_TAP_JS) { result ->
                        val verdict = runCatching { org.json.JSONTokener(result).nextValue() as? String }
                            .getOrNull() ?: "unknown"
                        probe.tapVerdict = verdict
                        val pending = probe.pendingUrl
                        if (pending != null && newTab.popupProbe === probe) resolveProbe(newTab, pending)
                    }
                    binding.root.postDelayed({
                        if (newTab.isProbe()) {
                            newTab.popupProbe = null
                            newTab.webView.destroy()
                        }
                    }, 10_000)
                } else {
                    addTabAndSelect(newTab)
                }
                transport.webView = newTab.webView
                resultMsg.sendToTarget()
                return true
            }
        }

        // Remember where the finger went down, for resolving image links below.
        web.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                tab.lastTouchX = event.x
                tab.lastTouchY = event.y
            }
            false
        }

        // Long-press a link to open it in a new tab or copy it.
        web.setOnLongClickListener {
            val hit = web.hitTestResult
            val extra = hit.extra
            when (hit.type) {
                // extra is the href of the link under this exact press.
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    unlessPreview(web, tab) { if (!extra.isNullOrBlank()) showLinkMenu(extra, null) }
                    true
                }
                // extra is the image's src; the link around it must be looked up.
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    unlessPreview(web, tab) { resolveImageLink(web, tab, extra) }
                    true
                }
                // A plain image (not inside a link).
                WebView.HitTestResult.IMAGE_TYPE -> {
                    unlessPreview(web, tab) { if (!extra.isNullOrBlank()) showLinkMenu(null, extra) }
                    true
                }
                else -> false
            }
        }

        web.setDownloadListener { dlUrl, userAgent, contentDisposition, mimeType, _ ->
            val name = URLUtil.guessFileName(dlUrl, contentDisposition, mimeType)
            val type = name.substringAfterLast('.', "bin")
            DownloadHelper.enqueue(
                this,
                MediaItem(dlUrl, type, name, isStream = false),
                tab.url,
                userAgent ?: web.settings.userAgentString
            )
        }
    }

    // ----------------------------------------------------------------- UI

    private fun setupUi() {
        binding.urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigate(binding.urlBar.text.toString())
                true
            } else false
        }
        barHidden = false
        scrollAccum = 0
        binding.bottomBar?.clipToOutline = true
        binding.urlBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) {
                showBar()
                localSuggestionSource = null   // re-read history/bookmarks for this edit
            } else {
                hideSuggestions()
            }
        }
        setupSuggestions()
        binding.btnBack.setOnClickListener {
            when {
                leaveStartPage() -> Unit
                currentTab.webView.canGoBack() -> currentTab.webView.goBack()
            }
        }
        binding.btnHome.setOnClickListener { goHome() }
        binding.btnForward.setOnClickListener {
            if (currentTab.webView.canGoForward()) currentTab.webView.goForward()
        }
        binding.btnTabs.setOnClickListener { showTabSwitcher() }
        binding.btnBack.setOnLongClickListener { gestureHold.also { if (it) showTabHistory() } }
        binding.btnForward.setOnLongClickListener { gestureHold.also { if (it) showTabHistory() } }
        binding.btnTabs.setOnLongClickListener { gestureHold.also { if (it) showTabActions(binding.btnTabs) } }
        binding.urlBar.setOnLongClickListener {
            val use = gestureHold && !binding.urlBar.hasFocus()
            if (use) showAddressActions()
            use
        }
        binding.btnMenu.setOnClickListener { showOverflowMenu() }
        binding.btnDownloads.root.setOnClickListener { showMediaSheet() }
        binding.btnDownloads.root.setOnLongClickListener { openDownloadsPage(); true }
        setupFindBar()
        binding.startPage.startSearch.setOnClickListener {
            binding.urlBar.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                .showSoftInput(binding.urlBar, InputMethodManager.SHOW_IMPLICIT)
        }

        // Large screens (sw600dp) show a desktop-style tab strip on top.
        binding.tabStrip?.let { strip ->
            strip.layoutManager =
                LinearLayoutManager(this, LinearLayoutManager.HORIZONTAL, false)
            tabStripAdapter = TabStripAdapter(
                tabs = tabs,
                currentIndex = { currentIndex },
                onSelect = { i -> selectTab(i) },
                onClose = { i -> closeTab(i) }
            )
            strip.adapter = tabStripAdapter
        }
        binding.btnNewTabStrip?.setOnClickListener {
            openNewTab()
        }

        binding.swipeRefresh.setOnRefreshListener {
            currentTab.webView.reload()
            binding.swipeRefresh.isRefreshing = false
        }
        // Only allow pull-to-refresh when the page is scrolled to the top.
        binding.swipeRefresh.setOnChildScrollUpCallback { _, _ ->
            currentTab.webView.scrollY > 0
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    fullscreenView != null -> exitFullscreen()
                    binding.findBar.visibility == View.VISIBLE -> closeFindBar()
                    leaveStartPage() -> Unit
                    currentTab.webView.canGoBack() -> currentTab.webView.goBack()
                    tabs.size > 1 -> closeTab(currentIndex)
                    else -> finish()
                }
            }
        })
    }

    /** Address bar icon: incognito, a lock for secure pages, otherwise search. */
    private fun updateUrlBarIcon() {
        binding.urlLeadingIcon.setImageResource(
            when {
                currentTab.incognito -> R.drawable.ic_incognito
                currentTab.url.startsWith("https://") -> R.drawable.ic_lock
                else -> R.drawable.ic_search
            }
        )
    }

    // --------------------------------------------- Address-bar suggestions

    private val suggestHandler = Handler(Looper.getMainLooper())
    private var suggestRunnable: Runnable? = null
    private var latestSuggestQuery = ""
    private var localSuggestionSource: List<Suggestion>? = null
    private lateinit var suggestionAdapter: SuggestionAdapter

    private fun setupSuggestions() {
        suggestionAdapter = SuggestionAdapter(
            onPick = { s -> navigate(s.target) },
            onFill = { text ->
                binding.urlBar.setText(text)
                binding.urlBar.setSelection(text.length)
            }
        )
        // On phones the list grows upward from the bar, best match closest to it.
        binding.suggestionList.layoutManager =
            LinearLayoutManager(this, LinearLayoutManager.VERTICAL, binding.bottomBar != null)
        binding.suggestionList.adapter = suggestionAdapter
        binding.urlBar.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: android.text.Editable?) {
                if (!binding.urlBar.hasFocus()) return
                scheduleSuggestions(e?.toString().orEmpty().trim())
            }
        })
    }

    private fun scheduleSuggestions(query: String) {
        suggestRunnable?.let { suggestHandler.removeCallbacks(it) }
        latestSuggestQuery = query
        if (query.isEmpty() || query == currentTab.url) { hideSuggestions(); return }
        val r = Runnable { loadSuggestions(query) }
        suggestRunnable = r
        suggestHandler.postDelayed(r, 150)
    }

    private fun loadSuggestions(query: String) {
        val source = localSuggestionSource ?: buildLocalSuggestionSource().also { localSuggestionSource = it }
        val local = source.asSequence()
            .filter { it.title.contains(query, true) || it.target.contains(query, true) }
            .distinctBy { it.target }
            .take(4)
            .toList()
        showSuggestions(local)
        if (currentTab.incognito) return   // don't send incognito typing to the search engine
        SearchSuggest.fetch(searchEngine, query) { remote ->
            if (query != latestSuggestQuery || !binding.urlBar.hasFocus()) return@fetch
            showSuggestions(local + remote.take(5).map { Suggestion(Suggestion.Kind.SEARCH, it, it) })
        }
    }

    private fun buildLocalSuggestionSource(): List<Suggestion> =
        Bookmarks.all(this).map { Suggestion(Suggestion.Kind.BOOKMARK, it.title.ifBlank { it.url }, it.url) } +
            BrowsingHistory.all(this).map { Suggestion(Suggestion.Kind.HISTORY, it.title.ifBlank { it.url }, it.url) }

    private fun showSuggestions(list: List<Suggestion>) {
        if (list.isEmpty() || !binding.urlBar.hasFocus()) { hideSuggestions(); return }
        suggestionAdapter.submit(list)
        binding.suggestionPanel.visibility = View.VISIBLE
        // Keep the card inside the space between the screen top and the bar.
        binding.suggestionPanel.post {
            val parent = binding.suggestionPanel.parent as? View ?: return@post
            val lp = binding.suggestionPanel.layoutParams as ViewGroup.MarginLayoutParams
            val room = parent.height - lp.topMargin - lp.bottomMargin - dp(16)
            val rv = binding.suggestionList
            rv.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
            rv.measure(
                View.MeasureSpec.makeMeasureSpec(binding.suggestionPanel.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            if (room > 0 && rv.measuredHeight > room) rv.layoutParams.height = room
            rv.requestLayout()
        }
    }

    private fun hideSuggestions() {
        suggestRunnable?.let { suggestHandler.removeCallbacks(it) }
        binding.suggestionPanel.visibility = View.GONE
    }

    private fun navigate(input: String) {
        val raw = input.trim()
        if (raw.isEmpty()) return
        if (currentTab.showingStart) {
            currentTab.showingStart = false
            updateStartPage()
        }
        currentTab.webView.loadUrl(resolveInput(raw))
        hideKeyboard()
        binding.urlBar.clearFocus()
    }

    /** Turn raw address-bar (or shared) text into a loadable URL: as-is if it's
     *  already a URL, schemed if it looks like a bare domain, else a search. */
    private fun resolveInput(raw: String): String {
        val looksLikeUrl = raw.contains(".") && !raw.contains(" ")
        return when {
            raw.startsWith("http://") || raw.startsWith("https://") -> raw
            looksLikeUrl -> "https://$raw"
            else -> searchUrl(raw)
        }
    }

    /** The URL to open for a launch/share intent, or null if it carries none. */
    private fun resolveInitialUrl(intent: Intent?): String? {
        intent ?: return null
        intent.dataString?.let { return it }
        if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            val text = intent.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
            if (text.isEmpty()) return null
            // A share can carry a bare link or a sentence with a link buried in it
            // ("check this out: https://..."); pull just the URL out when present,
            // otherwise treat the whole text as a search query.
            return resolveInput(extractUrl(text) ?: text)
        }
        return null
    }

    private fun searchUrl(query: String): String {
        val q = android.net.Uri.encode(query)
        return when (searchEngine) {
            "bing" -> "https://www.bing.com/search?q=$q"
            "ddg" -> "https://duckduckgo.com/?q=$q"
            else -> "https://www.google.com/search?q=$q"
        }
    }

    /** Scan the rendered DOM for <video>/<source> elements after the page settles. */
    private fun injectScanner(view: WebView?) {
        view?.evaluateJavascript(MediaScanJs.SCRIPT, null)
        view?.evaluateJavascript(MediaScanJs.HOVER_JS, null)
    }

    // ----------------------------------------------------------- full screen

    private fun enterFullscreen(view: View?, callback: WebChromeClient.CustomViewCallback?, tab: Tab) {
        if (view == null) return
        if (fullscreenView != null) {
            callback?.onCustomViewHidden()
            return
        }
        fullscreenView = view
        fullscreenCallback = callback
        val decor = window.decorView as FrameLayout
        view.setBackgroundColor(Color.BLACK)
        (view.parent as? ViewGroup)?.removeView(view)
        val full = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        if (gestureVideo) {
            val layer = VideoGestureLayer(this, window) { seconds -> seekVideo(tab, seconds) }
            layer.addView(view, full)
            layer.attachPill()
            decor.addView(layer, FrameLayout.LayoutParams(full))
            videoGestures = layer
        } else {
            decor.addView(view, full)
        }
        WindowInsetsControllerCompat(window, decor).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Wide videos go landscape, like Chrome.
        val js = "(function(){var f=document.fullscreenElement||document.webkitFullscreenElement;" +
            "var v=f?(f.tagName==='VIDEO'?f:f.querySelector('video')):null;" +
            "if(!v){var a=document.querySelectorAll('video');for(var i=0;i<a.length;i++){if(!a[i].paused){v=a[i];break;}}}" +
            "return v&&v.videoWidth?(v.videoWidth/v.videoHeight):0;})()"
        tab.webView.evaluateJavascript(js) { result ->
            if (fullscreenView !== view) return@evaluateJavascript
            val ratio = result?.toDoubleOrNull() ?: 0.0
            requestedOrientation = if (ratio == 0.0 || ratio > 1.0) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR
            }
        }
    }

    /** Skip the page's playing video by [seconds]. */
    private fun seekVideo(tab: Tab, seconds: Int) {
        val js = "(function(){var f=document.fullscreenElement||document.webkitFullscreenElement;" +
            "var v=f?(f.tagName==='VIDEO'?f:f.querySelector('video')):null;" +
            "if(!v){var a=document.querySelectorAll('video');for(var i=0;i<a.length;i++){if(!a[i].paused){v=a[i];break;}}" +
            "if(!v&&a.length)v=a[0];}" +
            "if(v){var t=v.currentTime+($seconds);if(v.duration)t=Math.min(t,v.duration-0.1);v.currentTime=Math.max(0,t);}})()"
        tab.webView.evaluateJavascript(js, null)
    }

    private fun exitFullscreen() {
        val view = fullscreenView ?: return
        fullscreenView = null
        (view.parent as? ViewGroup)?.removeView(view)
        videoGestures?.let { layer ->
            layer.reset()
            (layer.parent as? ViewGroup)?.removeView(layer)
        }
        videoGestures = null
        WindowInsetsControllerCompat(window, window.decorView).show(WindowInsetsCompat.Type.systemBars())
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        val cb = fullscreenCallback
        fullscreenCallback = null
        cb?.onCustomViewHidden()
    }

    /** Videos detected on the current page, as a bottom sheet. */
    private fun showMediaSheet() {
        // Pre-filter by the minimum-size option so items don't pop in/out.
        val items = currentTab.sniffer.snapshotPassing(minSizeBytes).toMutableList()
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.sheet_downloads, null)
        sheet.setContentView(content)

        val recycler = content.findViewById<RecyclerView>(R.id.mediaList)
        val scrollTop = openAtTop(sheet, recycler)
        val empty = content.findViewById<View>(R.id.emptyView)
        val loading = content.findViewById<View>(R.id.mediaLoading)
        content.findViewById<TextView>(R.id.sheetTitle).text = getString(R.string.detected_media_title)
        content.findViewById<TextView>(R.id.mediaCount).apply {
            text = items.size.toString()
            visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        }
        content.findViewById<View>(R.id.mediaAllDownloads).setOnClickListener {
            sheet.dismiss()
            openDownloadsPage()
        }

        if (items.isEmpty()) {
            recycler.visibility = View.GONE
            empty.visibility = View.VISIBLE
        } else {
            recycler.visibility = View.VISIBLE
            empty.visibility = View.GONE
            recycler.layoutManager = LinearLayoutManager(this)
            val pageUrl = currentTab.url
            val ua = currentUa
            lateinit var adapter: MediaAdapter
            adapter = MediaAdapter(
                items,
                onClick = { item ->
                    sheet.dismiss()
                    showRenameDialog(item, pageUrl, ua)
                },
                onNeedThumb = { item ->
                    ThumbnailLoader.load(item.url, pageUrl, ua) { bmp ->
                        if (bmp != null) runOnUiThread {
                            item.thumbnail = bmp
                            adapter.updateThumb(item)
                        }
                    }
                }
            )
            recycler.adapter = adapter

            // Show a spinner while sizes are still resolving, refreshing as they land.
            val handler = Handler(Looper.getMainLooper())
            val poll = object : Runnable {
                override fun run() {
                    adapter.notifyDataSetChanged()
                    scrollTop()
                    if (currentTab.sniffer.hasPendingSizes()) {
                        loading.visibility = View.VISIBLE
                        handler.postDelayed(this, 400)
                    } else {
                        loading.visibility = View.GONE
                    }
                }
            }
            handler.post(poll)
            sheet.setOnDismissListener { handler.removeCallbacks(poll) }
        }
        sheet.show()
    }

    /** Let the user rename the file, then start the download. */
    private fun showRenameDialog(item: MediaItem, pageUrl: String?, ua: String?) {
        val content = layoutInflater.inflate(R.layout.dialog_rename, null)
        val input = content.findViewById<android.widget.EditText>(R.id.renameInput)
        input.setText(DownloadHelper.defaultName(item))

        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.rename_title)
            .setView(content)
            .setPositiveButton(R.string.download_action) { _, _ ->
                if (item.isStream) {
                    snack(null, getString(R.string.stream_note))
                }
                DownloadHelper.enqueue(this, item, pageUrl, ua, input.text.toString())
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    // -------------------------------------------------------------- gestures

    private var swipeTracking = false
    private var swipeClaim = 0          // 0 none, 1 horizontal, 2 up
    private var swipeDownX = 0f
    private var swipeDownY = 0f

    /** The view that responds to toolbar swipes: the bottom bar, or the address pill. */
    private fun swipeTarget(): View = binding.bottomBar ?: binding.urlPill

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (handleToolbarSwipe(ev)) return true
        return super.dispatchTouchEvent(ev)
    }

    private fun handleToolbarSwipe(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                swipeClaim = 0
                swipeTracking = false
                if (!gestureSwipe || fullscreenView != null || binding.urlBar.hasFocus()) return false
                val target = swipeTarget()
                if (target.visibility != View.VISIBLE) return false
                val r = android.graphics.Rect()
                if (!target.getGlobalVisibleRect(r)) return false
                if (r.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    swipeTracking = true
                    swipeDownX = ev.rawX
                    swipeDownY = ev.rawY
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (!swipeTracking) return false
                val dx = ev.rawX - swipeDownX
                val dy = ev.rawY - swipeDownY
                if (swipeClaim == 0) {
                    val slop = dp(24)
                    swipeClaim = when {
                        abs(dx) > slop && abs(dx) > abs(dy) * 1.5f && tabs.size > 1 -> 1
                        binding.bottomBar != null && -dy > slop && abs(dy) > abs(dx) * 1.5f -> 2
                        else -> 0
                    }
                    if (swipeClaim != 0) {
                        // Stop the button/field under the finger from acting on this touch.
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        super.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                if (swipeClaim == 1) binding.webContainer.translationX = dx * 0.25f
                return swipeClaim != 0
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!swipeTracking) return false
                swipeTracking = false
                val claim = swipeClaim
                swipeClaim = 0
                if (claim == 0) return false
                val dx = ev.rawX - swipeDownX
                val dy = ev.rawY - swipeDownY
                val done = ev.actionMasked == MotionEvent.ACTION_UP
                if (claim == 1) {
                    val step = if (dx < 0) 1 else -1
                    val next = currentIndex + step
                    if (done && abs(dx) > dp(64) && next in tabs.indices) {
                        selectTab(next)
                        binding.webContainer.translationX = -step * binding.webContainer.width * 0.3f
                        binding.webContainer.alpha = 0.4f
                    }
                    binding.webContainer.animate().translationX(0f).alpha(1f).setDuration(180).start()
                } else if (claim == 2 && done && -dy > dp(48)) {
                    showTabSwitcher()
                }
                return true
            }
        }
        return false
    }

    /** Long-press Back/Forward: this tab's history, newest first. */
    private fun showTabHistory() {
        val web = currentTab.webView
        val list = web.copyBackForwardList()
        if (list.size <= 1) return
        val sheet = BottomSheetDialog(this)
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(16))
        }
        container.addView(TextView(this).apply {
            text = getString(R.string.tab_history)
            setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
            setPadding(dp(24), dp(12), dp(24), dp(8))
        })
        val current = list.currentIndex
        for (i in list.size - 1 downTo 0) {
            val item = list.getItemAtIndex(i)
            val row = layoutInflater.inflate(R.layout.item_history_page, container, false)
            row.findViewById<TextView>(R.id.pageHistoryTitle).apply {
                text = item.title?.takeIf { it.isNotBlank() } ?: item.url
                if (i == current) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            row.findViewById<TextView>(R.id.pageHistorySubtitle).text =
                Uri.parse(item.url).host ?: item.url
            item.favicon?.let { row.findViewById<android.widget.ImageView>(R.id.pageHistoryFavicon).setImageBitmap(it) }
            row.findViewById<View>(R.id.pageHistoryDelete).visibility = View.GONE
            if (i == current) {
                row.setBackgroundColor(
                    com.google.android.material.color.MaterialColors.getColor(
                        row, com.google.android.material.R.attr.colorSecondaryContainer
                    )
                )
            }
            row.setOnClickListener {
                sheet.dismiss()
                leaveStartPage()
                if (i != current) web.goBackOrForward(i - current)
            }
            container.addView(row)
        }
        sheet.setContentView(androidx.core.widget.NestedScrollView(this).apply { addView(container) })
        sheet.show()
    }

    /** Long-press the tabs button: quick tab actions. */
    private fun showTabActions(anchor: View) {
        val menu = androidx.appcompat.widget.PopupMenu(this, anchor)
        menu.menu.add(0, 1, 0, R.string.menu_new_tab)
        menu.menu.add(0, 2, 1, R.string.new_incognito_tab)
        menu.menu.add(0, 3, 2, R.string.close_tab)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> openNewTab(false)
                2 -> openNewTab(true)
                3 -> closeTab(currentIndex)
            }
            true
        }
        menu.show()
    }

    /** Long-press the address bar (while not editing): copy or paste-and-go. */
    private fun showAddressActions() {
        val clip = (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)
            ?.toString()?.trim().orEmpty()
        val url = currentTab.url.takeIf { !currentTab.showingStart && it.isNotBlank() }
        if (url == null && pasted.isEmpty()) return
        val menu = androidx.appcompat.widget.PopupMenu(this, binding.urlPill)
        if (url != null) menu.menu.add(0, 1, 0, R.string.copy_link)
        if (pasted.isNotEmpty()) menu.menu.add(0, 2, 1, R.string.paste_and_go)
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> url?.let { u -> copyText(u, R.string.link_copied) }
                2 -> navigate(pasted)
            }
            true
        }
        menu.show()
    }

    private fun showTabSwitcher() {
        val sheet = android.app.Dialog(this, R.style.Theme_VideoDownloader_FullScreenDialog)
        val content = layoutInflater.inflate(R.layout.sheet_tabs, null)
        sheet.setContentView(content)
        content.findViewById<View>(R.id.btnTabsClose).setOnClickListener { sheet.dismiss() }

        capturePreview(currentTab)

        val recycler = content.findViewById<RecyclerView>(R.id.tabList)
        val header = content.findViewById<TextView>(R.id.tabsTitle)
        val back = content.findViewById<View>(R.id.btnGroupBack)
        val rename = content.findViewById<View>(R.id.btnGroupRename)
        val ungroup = content.findViewById<View>(R.id.btnGroupUngroup)
        val newIncognito = content.findViewById<View>(R.id.btnNewIncognito)
        recycler.layoutManager = androidx.recyclerview.widget.GridLayoutManager(this, if (isWide) 4 else 2)

        // null = all tabs (groups collapsed into one card); otherwise one group's tabs.
        var viewingGroup: String? = null
        lateinit var adapter: TabAdapter

        fun refresh() {
            val group = TabGroups.get(this, viewingGroup)?.takeIf { g -> tabs.any { it.groupId == g.id } }
            if (group == null) viewingGroup = null
            header.text = if (group != null) "${group.name} (${tabs.count { it.groupId == group.id }})"
            else getString(R.string.tabs_title, tabs.size)
            header.setTextColor(
                group?.color ?: MaterialColors.getColor(header, com.google.android.material.R.attr.colorOnSurface)
            )
            val inGroup = if (group != null) View.VISIBLE else View.GONE
            back.visibility = inGroup
            rename.visibility = inGroup
            ungroup.visibility = inGroup
            newIncognito.visibility = if (group == null) View.VISIBLE else View.GONE
            adapter.refresh()
        }
        fun close(i: Int) {
            closeTab(i, content) { refresh() }
            refresh()
        }
        adapter = TabAdapter(
            tabs = tabs,
            entries = { tabEntries(viewingGroup) },
            currentIndex = { currentIndex },
            onSelect = { i -> selectTab(i); sheet.dismiss() },
            onClose = { i -> close(i) },
            onLongPress = { i, anchor -> showTabCardMenu(i, anchor) { refresh() } },
            onOpenGroup = { id -> viewingGroup = id; refresh() }
        )
        recycler.adapter = adapter
        refresh()

        back.setOnClickListener { viewingGroup = null; refresh() }
        rename.setOnClickListener {
            val id = viewingGroup ?: return@setOnClickListener
            showGroupNameDialog(TabGroups.get(this, id), withColors = false) { name, _ ->
                TabGroups.rename(this, id, name)
                refresh()
                refreshTabStrip()
            }
        }
        ungroup.setOnClickListener {
            val id = viewingGroup ?: return@setOnClickListener
            tabs.filter { it.groupId == id }.forEach { it.groupId = null }
            viewingGroup = null
            refresh()
            updateTabCount()
        }

        // Swipe a tab card sideways to close it; it fades out as it slides.
        androidx.recyclerview.widget.ItemTouchHelper(object :
            androidx.recyclerview.widget.ItemTouchHelper.SimpleCallback(
                0,
                androidx.recyclerview.widget.ItemTouchHelper.LEFT or
                    androidx.recyclerview.widget.ItemTouchHelper.RIGHT
            ) {
            override fun onMove(
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ) = false

            override fun getSwipeDirs(rv: RecyclerView, vh: RecyclerView.ViewHolder): Int =
                if (adapter.entryAt(vh.bindingAdapterPosition) is TabEntry.Single) super.getSwipeDirs(rv, vh) else 0

            override fun onSwiped(vh: RecyclerView.ViewHolder, direction: Int) {
                val entry = adapter.entryAt(vh.bindingAdapterPosition)
                if (entry is TabEntry.Single) close(entry.index) else refresh()
            }

            override fun onChildDraw(
                c: android.graphics.Canvas,
                rv: RecyclerView,
                vh: RecyclerView.ViewHolder,
                dX: Float,
                dY: Float,
                actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                val w = vh.itemView.width.coerceAtLeast(1)
                vh.itemView.alpha = 1f - (kotlin.math.abs(dX) / w).coerceIn(0f, 1f)
                super.onChildDraw(c, rv, vh, dX, dY, actionState, isCurrentlyActive)
            }

            override fun clearView(rv: RecyclerView, vh: RecyclerView.ViewHolder) {
                super.clearView(rv, vh)
                vh.itemView.alpha = 1f
            }
        }).attachToRecyclerView(recycler)

        newIncognito.setOnClickListener {
            openNewTab(incognito = true)
            sheet.dismiss()
        }
        content.findViewById<View>(R.id.btnNewTab).setOnClickListener {
            val group = viewingGroup
            openNewTab()
            if (group != null) moveTabToGroup(tabs.size - 1, group)
            sheet.dismiss()
        }
        sheet.show()
    }

    // ---------------------------------------------------------- Tab groups

    /** Grid entries: one group's tabs, or every tab with each group collapsed into one card. */
    private fun tabEntries(groupId: String?): List<TabEntry> {
        if (groupId != null) {
            return tabs.indices.filter { tabs[it].groupId == groupId }.map { TabEntry.Single(it) }
        }
        val out = ArrayList<TabEntry>()
        val seen = HashSet<String>()
        tabs.forEachIndexed { i, tab ->
            val group = TabGroups.get(this, tab.groupId)
            when {
                group == null -> out.add(TabEntry.Single(i))
                seen.add(group.id) ->
                    out.add(TabEntry.Group(group, tabs.indices.filter { tabs[it].groupId == group.id }))
            }
        }
        return out
    }

    /** Put a tab in a group (kept next to the group's other tabs), or take it out (null). */
    private fun moveTabToGroup(index: Int, groupId: String?) {
        if (index !in tabs.indices) return
        val current = currentTab
        val tab = tabs[index]
        tab.groupId = groupId
        if (groupId != null) {
            tabs.removeAt(index)
            val last = tabs.indexOfLast { it.groupId == groupId }
            tabs.add(if (last >= 0) last + 1 else index.coerceAtMost(tabs.size), tab)
        }
        currentIndex = tabs.indexOf(current).coerceAtLeast(0)
        updateTabCount()
    }

    private fun showTabCardMenu(index: Int, anchor: View, onChanged: () -> Unit) {
        val tab = tabs.getOrNull(index) ?: return
        if (tab.incognito) return
        val menu = androidx.appcompat.widget.PopupMenu(this, anchor)
        val groups = TabGroups.all(this).filter { it.id != tab.groupId && tabs.any { t -> t.groupId == it.id } }
        menu.menu.add(0, 1, 0, R.string.add_to_new_group)
        groups.forEachIndexed { i, g -> menu.menu.add(0, 100 + i, 1 + i, getString(R.string.move_to_group, g.name)) }
        if (tab.groupId != null) menu.menu.add(0, 2, 99, R.string.remove_from_group)
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showGroupNameDialog(null, withColors = true) { name, color ->
                    val g = TabGroups.create(this, name, color)
                    moveTabToGroup(tabs.indexOf(tab), g.id)
                    onChanged()
                }
                2 -> { moveTabToGroup(tabs.indexOf(tab), null); onChanged() }
                else -> groups.getOrNull(item.itemId - 100)?.let {
                    moveTabToGroup(tabs.indexOf(tab), it.id)
                    onChanged()
                }
            }
            true
        }
        menu.show()
    }

    /** Name (and, for a new group, color) picker. */
    private fun showGroupNameDialog(
        existing: TabGroups.Group?,
        withColors: Boolean,
        onDone: (String, Int) -> Unit
    ) {
        val content = layoutInflater.inflate(R.layout.dialog_rename, null) as android.widget.LinearLayout
        content.findViewById<com.google.android.material.textfield.TextInputLayout>(R.id.renameLayout)
            .hint = getString(R.string.group_name)
        val input = content.findViewById<android.widget.EditText>(R.id.renameInput)
        val used = TabGroups.all(this).size
        input.setText(existing?.name ?: "${getString(R.string.default_group_name)} ${used + 1}")

        var color = existing?.color ?: TabGroups.COLORS[used % TabGroups.COLORS.size]
        if (withColors) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                setPadding(0, dp(16), 0, dp(4))
            }
            val ring = MaterialColors.getColor(content, com.google.android.material.R.attr.colorOnSurface)
            val swatches = TabGroups.COLORS.map { c ->
                View(this).apply {
                    layoutParams = android.widget.LinearLayout.LayoutParams(dp(36), dp(36)).apply { marginEnd = dp(12) }
                    contentDescription = null
                }
            }
            fun paint() = swatches.forEachIndexed { i, v ->
                v.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(TabGroups.COLORS[i])
                    if (TabGroups.COLORS[i] == color) setStroke(dp(3), ring)
                }
            }
            swatches.forEachIndexed { i, v ->
                v.setOnClickListener { color = TabGroups.COLORS[i]; paint() }
                row.addView(v)
            }
            paint()
            content.addView(row)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (existing == null) R.string.new_group else R.string.rename_group)
            .setView(content)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim().ifBlank { getString(R.string.default_group_name) }
                onDone(name, color)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showOverflowMenu() {
        val sheet = BottomSheetDialog(this)
        val content = layoutInflater.inflate(R.layout.sheet_menu, null)
        sheet.setContentView(content)
        openAtTop(sheet, content)

        val hasPage = !currentTab.showingStart && currentTab.url.isNotBlank()
        content.findViewById<android.widget.ImageView>(R.id.menuBookmark).setImageResource(
            if (Bookmarks.isBookmarked(this, currentTab.url)) R.drawable.ic_star else R.drawable.ic_star_border
        )
        content.findViewById<View>(R.id.menuForward).apply {
            isEnabled = currentTab.webView.canGoForward()
            alpha = if (isEnabled) 1f else 0.38f
        }
        listOf(R.id.menuBookmark, R.id.menuShare, R.id.menuRefresh).forEach { id ->
            content.findViewById<View>(id).apply { isEnabled = hasPage; alpha = if (hasPage) 1f else 0.38f }
        }
        content.findViewById<View>(R.id.menuFind).visibility = if (hasPage) View.VISIBLE else View.GONE
        val inDial = SpeedDial.pinned(this).any { it.url == currentTab.url }
        content.findViewById<View>(R.id.menuAddToDial).visibility =
            if (hasPage && !inDial) View.VISIBLE else View.GONE
        content.findViewById<android.widget.CheckBox>(R.id.menuDesktopCheck).isChecked = desktopMode

        fun action(id: Int, block: () -> Unit) {
            content.findViewById<View>(id).setOnClickListener { sheet.dismiss(); block() }
        }
        action(R.id.menuForward) { currentTab.webView.goForward() }
        action(R.id.menuBookmark) { toggleBookmark() }
        action(R.id.menuShare) { sharePage() }
        action(R.id.menuRefresh) { currentTab.webView.reload() }
        action(R.id.menuNewTab) { openNewTab() }
        action(R.id.menuNewIncognito) { openNewTab(incognito = true) }
        action(R.id.menuLibrary) { openLibrary() }
        action(R.id.menuFind) { openFindBar() }
        action(R.id.menuAddToDial) {
            SpeedDial.pin(this, currentTab.title, currentTab.url)
            snack(null, getString(R.string.added_to_speed_dial))
        }
        action(R.id.menuDesktop) {
            desktopMode = !desktopMode
            prefs().edit().putBoolean("desktop", desktopMode).apply()
            applyDesktopMode()
        }
        action(R.id.menuSettings) { startActivity(Intent(this, SettingsActivity::class.java)) }
        sheet.show()
    }

    /** Library returns the URL of a bookmark or history entry the user opened. */
    private val libraryLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            result.data?.getStringExtra(LibraryActivity.EXTRA_URL)?.let { navigate(it) }
        }

    private fun openLibrary(section: LibraryActivity.Section = LibraryActivity.Section.BOOKMARKS) {
        libraryLauncher.launch(LibraryActivity.intent(this, section))
    }

    private fun openDownloadsPage() = openLibrary(LibraryActivity.Section.DOWNLOADS)

    // ------------------------------------------------ Share / find / zoom

    private fun sharePage() {
        val url = currentTab.url
        if (url.isBlank()) return
        val send = Intent(Intent.ACTION_SEND)
            .setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, currentTab.title)
            .putExtra(Intent.EXTRA_TEXT, url)
        startActivity(Intent.createChooser(send, getString(R.string.share_page)))
    }

    private fun setupFindBar() {
        binding.findInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                if (binding.findBar.visibility != View.VISIBLE) return
                val q = s?.toString().orEmpty()
                if (q.isEmpty()) {
                    currentTab.webView.clearMatches()
                    binding.findCount.text = ""
                } else {
                    currentTab.webView.findAllAsync(q)
                }
            }
        })
        binding.findInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                currentTab.webView.findNext(true); true
            } else false
        }
        binding.findPrev.setOnClickListener { currentTab.webView.findNext(false) }
        binding.findNext.setOnClickListener { currentTab.webView.findNext(true) }
        binding.findClose.setOnClickListener { closeFindBar() }
    }

    private fun openFindBar() {
        showBar()
        binding.urlPill.visibility = View.GONE
        binding.findBar.visibility = View.VISIBLE
        binding.findCount.text = ""
        binding.findInput.setText("")
        binding.findInput.requestFocus()
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .showSoftInput(binding.findInput, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun closeFindBar() {
        if (binding.findBar.visibility != View.VISIBLE) return
        binding.findBar.visibility = View.GONE
        binding.urlPill.visibility = View.VISIBLE
        tabs.forEach { it.webView.clearMatches() }
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(binding.findInput.windowToken, 0)
    }

    private fun toggleBookmark() {
        val url = currentTab.url
        if (url.isBlank()) return
        val all = Bookmarks.all(this)
        val pos = all.indexOfFirst { it.url == url }
        if (pos >= 0) {
            val item = all[pos]
            Bookmarks.remove(this, url)
            snack(null, getString(R.string.bookmark_removed), R.string.undo) {
                Bookmarks.insert(this, pos, item)
                updateUrlBarIcon()
            }
        } else {
            Bookmarks.add(this, currentTab.title, url)
            snack(null, getString(R.string.bookmark_added))
        }
    }

    private fun prefs() = getSharedPreferences("settings", MODE_PRIVATE)

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    /** Re-read the settings (they may have changed on the Settings page) and apply them. */
    private fun applySettings() {
        val p = prefs()
        adBlockEnabled = p.getBoolean("adblock", true)
        gestureSwipe = p.getBoolean("gesture_toolbar_swipe", true)
        gestureHold = p.getBoolean("gesture_long_press", true)
        gestureVideo = p.getBoolean("gesture_video", true)
        minSizeBytes = p.getLong("min_size", 0L)
        searchEngine = p.getString("search_engine", "google") ?: "google"
        val zoom = p.getInt("text_zoom", 100)
        if (zoom != textZoom) {
            textZoom = zoom
            tabs.forEach { it.webView.settings.textZoom = zoom }
        }
        val desktop = p.getBoolean("desktop", false)
        if (desktop != desktopMode) {
            desktopMode = desktop
            if (tabs.isNotEmpty()) applyDesktopMode()
        }
    }

    private fun applyDesktopMode() {
        currentUa = if (desktopMode) DESKTOP_UA else mobileUa
        tabs.forEach { it.webView.settings.userAgentString = currentUa }
        currentTab.webView.reload()
    }

    private fun updateBadge() {
        val count = currentTab.sniffer.countPassing(minSizeBytes)
        val grew = badgeTab === currentTab && count > badgeCount
        badgeTab = currentTab
        badgeCount = count
        binding.btnDownloads.downloadBadge.apply {
            visibility = if (count > 0) View.VISIBLE else View.GONE
            text = if (count > 99) "99+" else count.toString()
            if (grew) {
                scaleX = 0.5f
                scaleY = 0.5f
                animate().scaleX(1f).scaleY(1f).setDuration(320)
                    .setInterpolator(android.view.animation.OvershootInterpolator(3f)).start()
            }
        }
    }

    // ------------------------------------------------- Bottom bar auto-hide

    private fun onPageScrolled(tab: Tab, y: Int, oldY: Int) {
        if (tab !== currentTab || binding.bottomBar == null) return
        if (y <= 0) { scrollAccum = 0; showBar(); return }
        val dy = y - oldY
        if ((dy > 0) != (scrollAccum > 0)) scrollAccum = 0
        scrollAccum += dy
        if (scrollAccum > dp(24)) hideBar() else if (scrollAccum < -dp(24)) showBar()
    }

    private fun hideBar() {
        val bar = binding.bottomBar ?: return
        if (barHidden || binding.urlBar.hasFocus() || binding.findBar.visibility == View.VISIBLE) return
        barHidden = true
        val margin = (bar.layoutParams as ViewGroup.MarginLayoutParams).bottomMargin
        bar.animate().translationY((bar.height + margin + dp(12)).toFloat())
            .setDuration(220).setInterpolator(barInterpolator).start()
    }

    private fun showBar() {
        val bar = binding.bottomBar ?: return
        if (!barHidden) return
        barHidden = false
        bar.animate().translationY(0f).setDuration(220).setInterpolator(barInterpolator).start()
    }

    /** Resolve a detected item's size in the background (drives the badge + filter). */
    private fun fetchSize(item: MediaItem, tab: Tab) {
        MediaSizer.fetch(item, tab.sniffer, tab.url, currentUa) {
            runOnUiThread { if (tab === currentTab) updateBadge() }
        }
    }

    private fun updateNavButtons() {
        val canBack = currentTab.webView.canGoBack() || (currentTab.showingStart && currentTab.url.isNotBlank())
        binding.btnBack.alpha = if (canBack) 1f else 0.38f
        binding.btnForward.alpha = if (currentTab.webView.canGoForward()) 1f else 0.38f
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(binding.urlBar.windowToken, 0)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        resolveInitialUrl(intent)?.let { addTabAndSelect(createTab(it)) }
    }

    override fun onResume() {
        super.onResume()
        applySettings()
        if (tabs.isNotEmpty()) {
            updateStartPage()
            updateUrlBarIcon()
            updateBadge()
        }
        statusHandler.post(statusUpdater)
        // Back from the "install unknown apps" setting: continue the update.
        Updater.resumePendingInstall(this)
    }

    override fun onPause() {
        super.onPause()
        saveSession()
        statusHandler.removeCallbacks(statusUpdater)
        CookieManager.getInstance().flush()
    }

    /** Reflect active downloads (count + progress) in the address bar. */
    private fun updateDownloadStatus() {
        val count = Downloads.inProgressCount()
        if (count > 0) {
            val ring = binding.btnDownloads.dlProgress
            val determinate = Downloads.allInProgressHaveKnownTotal()
            if (ring.visibility != View.VISIBLE) {
                // Material's indicator throws if switched to indeterminate while
                // visible, so this must be decided before it first becomes visible.
                ring.isIndeterminate = !determinate
                ring.visibility = View.VISIBLE
            }
            if (determinate) {
                // Switching to determinate while visible is always safe.
                if (ring.isIndeterminate) ring.isIndeterminate = false
                ring.setProgressCompat(Downloads.totalProgressPercent().coerceIn(0, 100), true)
            }
        } else if (binding.btnDownloads.dlProgress.visibility != View.GONE) {
            binding.btnDownloads.dlProgress.visibility = View.GONE
        }
    }

    override fun onDestroy() {
        exitFullscreen()
        pendingClosed.forEach { it.webView.destroy() }
        pendingClosed.clear()
        tabs.forEach { it.webView.destroy() }
        tabs.clear()
        wipeIncognitoIfDone()
        super.onDestroy()
    }

    /** Bridge that injected page JavaScript uses to report media URLs back to the app. */
    inner class JsBridge(private val tab: Tab) {
        @JavascriptInterface
        fun onMediaFound(url: String) {
            val found = tab.sniffer.consider(url)
            if (found != null) {
                fetchSize(found, tab)
                if (tab === currentTab) runOnUiThread { updateBadge() }
            }
        }
    }

    companion object {
        private const val INCOGNITO_PROFILE = "incognito"
        private val IMAGE_EXTS = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "svg", "avif", "heic")
        /** Link targets saved directly by "Download link" (anything else is scanned for videos). */
        private val DIRECT_DOWNLOAD_EXTS = IMAGE_EXTS + setOf(
            "mp4", "m4v", "webm", "mkv", "mov", "3gp", "avi", "flv", "ts", "m3u8",
            "mp3", "m4a", "aac", "ogg", "opus", "wav", "flac",
            "pdf", "zip", "rar", "7z", "apk", "txt", "epub", "doc", "docx", "xls", "xlsx", "ppt", "pptx"
        )
        private const val UPDATE_CHECK_INTERVAL_MS = 24L * 60 * 60 * 1000
        const val DESKTOP_UA =
            "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36"
    }
}
