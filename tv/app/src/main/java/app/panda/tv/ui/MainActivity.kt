package app.panda.tv.ui

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.PandaTvApp
import app.panda.tv.data.DoubanCollections
import app.panda.tv.data.DoubanCollection
import app.panda.tv.model.MediaItem
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaType
import app.panda.tv.model.Rules
import app.panda.tv.model.StateAction
import app.panda.tv.model.UserState
import app.panda.tv.tvbox.TvBoxRemoteEvent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class MainActivity : Activity(), Navigator {
    override lateinit var app: PandaTvApp
        private set

    private lateinit var rootLayout: FrameLayout
    private lateinit var mainCol: FrameLayout
    private lateinit var topBarWrap: LinearLayout
    private lateinit var contentFrame: FrameLayout
    private lateinit var toastView: TextView
    private var modalOverlay: View? = null

    private val navPills = LinkedHashMap<String, TextView>()
    private lateinit var navDock: LinearLayout
    private var livePill: TextView? = null
    private var liveStoreListener: (() -> Unit)? = null
    private val launchers = HashMap<String, View>()
    private val stack = ArrayList<Screen>()
    private val rootCache = LinkedHashMap<String, Screen>(4, .75f, true)
    private val channelPages = HashMap<MediaType, ChannelPageState>()
    private var resumeRootContent = false
    private var railOpen = false
    private var railReturnFocus: View? = null
    private var rememberFocusChanges = true
    private var focusObserver: ViewTreeObserver? = null
    private val focusMemory = ViewTreeObserver.OnGlobalFocusChangeListener { _, focused ->
        if (rememberFocusChanges) stack.lastOrNull()?.rememberContentFocus(focused)
        if (Theme.isArctic && railOpen && focused != null && isDescendant(focused, contentFrame)) {
            setRailOpen(false)
        }
    }
    private val focusAttachment = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) = bindFocusMemory()
        override fun onViewDetachedFromWindow(view: View) = unbindFocusMemory()
    }
    private val handler = Handler(Looper.getMainLooper())
    private var toastHideRunnable: Runnable? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var playerCheckJob: Job? = null
    private var playerCheckOverlay: View? = null
    private var playerCheckTarget: Triple<String, Int?, String?>? = null
    private var playerCheckGeneration = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        app = application as PandaTvApp
        Theme.loadAppearance(this)

        rootLayout = FrameLayout(this).apply {
            setBackgroundColor(Theme.INK_950)
        }
        // The desktop shell overlays chrome on its scrolling viewport. Only Home
        // bleeds underneath the bar; other screens reserve the normal header space.
        mainCol = FrameLayout(this).apply {
            clipChildren = true
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        topBarWrap = buildTopBar()
        contentFrame = FrameLayout(this).apply {
            clipChildren = true
            clipToPadding = true
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        mainCol.addView(contentFrame)
        mainCol.addView(topBarWrap, if (Theme.isArctic)
            FrameLayout.LayoutParams(Theme.railWidth(this), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
        else FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        rootLayout.addView(mainCol)

        toastView = Theme.label(this, sp = 14f, color = Theme.PAPER_100, bold = true, maxLines = 2).apply {
            visibility = View.GONE
            maxWidth = Theme.dp(this@MainActivity, 560)
            setPadding(Theme.dp(this@MainActivity, 20), Theme.dp(this@MainActivity, 10), Theme.dp(this@MainActivity, 20), Theme.dp(this@MainActivity, 10))
            background = Theme.box(Theme.GLASS_STRONG, Theme.BAMBOO_LINE, radiusDp = 999, strokeDp = 1, ctx = this@MainActivity)
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = Theme.dp(this@MainActivity, 36)
            }
        }
        rootLayout.addView(toastView)
        rootLayout.addOnAttachStateChangeListener(focusAttachment)
        setContentView(rootLayout)
        if (rootLayout.isAttachedToWindow) bindFocusMemory()

        rootLayout.viewTreeObserver.addOnGlobalLayoutListener { stack.lastOrNull()?.restoreRouteFocus() }
        app.tvBox.onRemoteEvent = { event ->
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (event) {
                    is TvBoxRemoteEvent.RoutePushed -> {
                        val result = event.result
                        when {
                            result.hasRoute && result.hasLive -> toast("已导入「${result.route?.name}」：${result.channelCount} 个直播频道")
                            result.hasLive -> toast("已导入「${result.liveSource?.name}」：${result.channelCount} 个频道")
                            else -> toast("已启用自定义线路：${result.route?.name}")
                        }
                    }
                    is TvBoxRemoteEvent.RouteActivated -> toast("已切换自定义播放线路")
                    is TvBoxRemoteEvent.BuiltInActivated -> toast("已切回内置默认播放线路")
                    is TvBoxRemoteEvent.RouteDeleted -> toast("已删除自定义线路")
                    is TvBoxRemoteEvent.LiveSourcePushed -> toast("已导入「${event.source.name}」：${event.source.channelCount} 个频道")
                    is TvBoxRemoteEvent.LiveSourceActivated -> toast("已切换直播源")
                    is TvBoxRemoteEvent.LiveSourceDeleted -> toast("已删除直播源")
                    is TvBoxRemoteEvent.CloudUpdated -> toast("${event.account.provider.displayName}凭证已同步")
                    is TvBoxRemoteEvent.CloudRemoved -> toast("已退出 ${event.provider.displayName}")
                    is TvBoxRemoteEvent.SearchPushed -> {
                        toast("收到搜索推送：${event.query}")
                        openSearch(event.query)
                    }
                }
            }
        }
        if (app.userStore.recovery().needed) openRecovery()
        else if (!restoreNavigation(savedInstanceState?.getBundle("navigation"))) openHome()
        liveStoreListener = app.tvBox.liveStore.subscribe {
            runOnUiThread { if (!isFinishing && !isDestroyed) refreshLiveTab() }
        }
        refreshLiveTab()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        val pages = Bundle()
        stack.forEachIndexed { index, screen ->
            val route = screen.saveRoute()
            route.putString("focus", screen.saveFocusKey())
            pages.putBundle(index.toString(), route)
        }
        pages.putInt("size", stack.size)
        val chrome = (launchers + navPills).entries.firstOrNull { it.value === currentFocus }?.key
        pages.putString("chrome", chrome)
        outState.putBundle("navigation", pages)
    }

    private fun restoreNavigation(pages: Bundle?): Boolean {
        if (pages == null) return false
        for (i in 0 until pages.getInt("size")) {
            val route = pages.getBundle(i.toString()) ?: break
            val key = route.getString("page") ?: break
            val type = MediaType.fromWire(key)
            when {
                i == 0 && type != null -> replaceRoot(key) { ChannelScreen(this, this, type, saved = route) }
                i == 0 && key == "home" -> replaceRoot(key) { HomeScreen(this, this, route) }
                i == 0 && key == "me" -> replaceRoot(key) { MeScreen(this, this, route.getString("tab")) }
                i == 0 && key == "live" -> {
                    if (app.tvBox.liveStore.get().sources.none { it.channelCount > 0 }) return false
                    replaceRoot("live") { LiveScreen(this, this, route) }
                }
                i == 0 -> return false
                key == "collection" -> {
                    val collectionId = route.getString("id") ?: break
                    val user = route.getBoolean("user")
                    if (!DoubanCollections.valid(collectionId, user)) break
                    openCollection(DoubanCollection(collectionId, route.getString("title") ?: "豆瓣片单", user))
                }
                key == "detail" -> pushScreen(DetailScreen(this, this, route.getString("id") ?: break, route))
                key == "person" -> openPerson(route.getString("id") ?: break, route.getString("name"), route.getString("photo"))
                key == "search" -> pushScreen(SearchScreen(this, this, route))
                key == "settings" -> openSettings()
                key == "tvbox" -> openTvBoxConfig()
                key == "cloud" -> openCloudDrives()
                key == "player" -> {
                    openPlayer(route.getString("id") ?: break, route.getInt("episode", 1), route.getString("episodeKey"), route)
                    break
                }
                key == "liveplayer" -> {
                    if (app.tvBox.liveStore.get().sources.none { it.channelCount > 0 }) break
                    pushScreen(LivePlayerScreen(this, this, route.getString("channelId"), route))
                    break
                }
                else -> break
            }
            stack.lastOrNull()?.pendingFocus = route.getString("focus")
        }
        val chrome = pages.getString("chrome")
        if (chrome != null) {
            stack.lastOrNull()?.pendingFocus = null
            if (!Theme.isArctic) (launchers[chrome] ?: navPills[chrome])?.post { (launchers[chrome] ?: navPills[chrome])?.requestFocus() }
            else stack.lastOrNull()?.view?.post { stack.lastOrNull()?.let { focusScreenContent(it) } }
        }
        return stack.isNotEmpty()
    }

    override fun onPause() {
        super.onPause()
        cancelPlayerCheck()
        stack.lastOrNull()?.onHidden()
        app.flushAll()
    }

    override fun onResume() {
        super.onResume()
        stack.lastOrNull()?.onShown()
    }

    override fun onDestroy() {
        super.onDestroy()
        app.tvBox.onRemoteEvent = null
        liveStoreListener?.invoke()
        liveStoreListener = null
        cancelPlayerCheck()
        scope.cancel()
        toastHideRunnable?.let { handler.removeCallbacks(it) }
        unbindFocusMemory()
        rootLayout.removeOnAttachStateChangeListener(focusAttachment)
        for (s in stack.asReversed()) s.onDestroy()
        stack.clear()
        rootCache.values.forEach { it.onDestroy() }
        rootCache.clear()
        channelPages.clear()
    }

    private fun bindFocusMemory() {
        val observer = rootLayout.viewTreeObserver
        if (focusObserver === observer) return
        unbindFocusMemory()
        observer.addOnGlobalFocusChangeListener(focusMemory)
        focusObserver = observer
    }

    private fun unbindFocusMemory() {
        focusObserver?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(focusMemory)
        focusObserver = null
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) stack.lastOrNull()?.pendingFocus = null
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount > 0 &&
            (event.keyCode == KeyEvent.KEYCODE_DPAD_CENTER || event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)
        ) return true
        if (playerCheckOverlay != null || modalOverlay != null) return super.dispatchKeyEvent(event)
        if (Theme.isArctic && event.action == KeyEvent.ACTION_DOWN && handleRailKey(event)) return true
        if (stack.lastOrNull()?.dispatchRemoteKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (playerCheckTarget != null) {
            cancelPlayerCheck()
            return
        }
        if (modalOverlay != null) {
            closeModal()
            return
        }
        val top = stack.lastOrNull()
        if (Theme.isArctic && railOpen) { returnFromRail(); return }
        if (top != null && top.onBackPressed()) return
        if (top is RecoveryScreen) {
            @Suppress("DEPRECATION")
            super.onBackPressed()
            return
        }
        if (stack.size > 1) {
            back()
            return
        }
        if (top !is HomeScreen) {
            openHome()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun buildTopBar(): LinearLayout {
        val m = Theme.metrics(this)
        val rail = Theme.isArctic
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrapContent = ViewGroup.LayoutParams.WRAP_CONTENT
        fun railItem(): LinearLayout.LayoutParams =
            LinearLayout.LayoutParams(match, Theme.dp(this, 32)).apply { bottomMargin = Theme.dp(this@MainActivity, 2) }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            if (rail) setPadding(Theme.dp(this@MainActivity, 5), Theme.dp(this@MainActivity, 16),
                Theme.dp(this@MainActivity, 5), Theme.dp(this@MainActivity, 16))
            else setPadding(0, (m.safeV - Theme.dp(this@MainActivity, 11)).coerceAtLeast(0), 0, 0)
            layoutParams = LinearLayout.LayoutParams(match, if (rail) match else wrapContent)
        }
        val bar = LinearLayout(this).apply {
            orientation = if (rail) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (rail) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            if (rail) setPadding(Theme.dp(this@MainActivity, 3), Theme.dp(this@MainActivity, 10),
                Theme.dp(this@MainActivity, 3), Theme.dp(this@MainActivity, 8))
            else setPadding(m.pageH, Theme.dp(this@MainActivity, 11), m.pageH, Theme.dp(this@MainActivity, 9))
            layoutParams = LinearLayout.LayoutParams(match, if (rail) match else Theme.dp(this@MainActivity, 64))
            if (rail) background = Theme.box(Theme.surfaceTint(190), Theme.LINE_2, radiusDp = 16, ctx = this@MainActivity)
        }

        val logo = PandaLogoView(this).apply {
            val sz = Theme.dp(this@MainActivity, 27)
            layoutParams = LinearLayout.LayoutParams(sz, sz).apply {
                if (rail) bottomMargin = Theme.dp(this@MainActivity, 11)
                else rightMargin = Theme.dp(this@MainActivity, 9)
            }
        }
        val brand = Theme.label(this, Copy.App.NAME, sp = 18.5f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 20)
            }
        }
        bar.addView(logo)
        if (!rail) bar.addView(brand)

        // Arctic uses a vertical remote-friendly dock; Panda retains the horizontal dock.
        navDock = LinearLayout(this).apply {
            orientation = if (rail) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = if (rail) Gravity.CENTER_HORIZONTAL else Gravity.CENTER_VERTICAL
            clipChildren = false
            clipToPadding = false
            val pad = Theme.dp(this@MainActivity, 4)
            setPadding(pad, pad, pad, pad)
            background = if (rail) null else Theme.box(Theme.INK_900, Theme.LINE, radiusDp = 999, ctx = this@MainActivity)
            layoutParams = LinearLayout.LayoutParams(if (rail) match else wrapContent, wrapContent)
        }

        fun addTab(key: String, label: String, last: Boolean = false, onClick: () -> Unit) {
            val pill = Theme.navPill(this, label).apply {
                layoutParams = if (rail) railItem() else LinearLayout.LayoutParams(wrapContent, wrapContent).apply {
                    if (!last) rightMargin = Theme.dp(this@MainActivity, 2)
                }
                if (rail) setPadding(0, 0, 0, 0)
                setOnClickListener { onClick() }
                setOnKeyListener { _, code, event ->
                    val screen = stack.lastOrNull()
                    val enter = if (rail) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_DOWN
                    if (event.action != KeyEvent.ACTION_DOWN || code != enter ||
                        stack.size != 1 || screen?.activeTab != key
                    ) return@setOnKeyListener false
                    if (screen is HomeScreen) {
                        resumeRootContent = false
                        return@setOnKeyListener screen.focusHeroFromBar()
                    }
                    if (resumeRootContent) {
                        resumeRootContent = false
                        if (screen.restoreContentFocus()) return@setOnKeyListener true
                    }
                    (screen as? ChannelScreen)?.focusFilter() == true
                }
            }
            navPills[key] = pill
            navDock.addView(pill)
        }

        addTab("home", Copy.Nav.HOME) { openHome() }
        addTab("tv", Copy.Nav.TV) { openChannel(MediaType.TV) }
        addTab("movie", Copy.Nav.MOVIE) { openChannel(MediaType.MOVIE) }
        addTab("variety", Copy.Nav.VARIETY) { openChannel(MediaType.VARIETY) }
        addTab("anime", Copy.Nav.ANIME) { openChannel(MediaType.ANIME) }
        addTab("doc", Copy.Nav.DOC) { openChannel(MediaType.DOC) }
        addTab("me", Copy.Nav.ME, last = true) { openMe() }
        bar.addView(navDock)

        bar.addView(View(this).apply {
            layoutParams = if (rail) LinearLayout.LayoutParams(1, 0, 1f) else LinearLayout.LayoutParams(0, 1, 1f)
        })

        val tvBoxBtn = Theme.pillButton(this, "线路", icon = TvIcon.LINE, padH = 12, padV = 7, sp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 8)
            }
            setOnClickListener { openTvBoxConfig() }
        }
        val searchBtn = Theme.pillButton(this, Copy.Search.LABEL, icon = TvIcon.SEARCH, padH = 13, padV = 7, sp = 13f).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 8)
            }
            setOnClickListener { openSearch() }
        }
        val settingsBtn = Theme.pillButton(this, Copy.Nav.SETTINGS, icon = TvIcon.SETTINGS, padH = 13, padV = 7, sp = 13f).apply {
            setOnClickListener { openSettings() }
        }
        if (rail) {
            for (btn in listOf(tvBoxBtn, searchBtn, settingsBtn)) {
                btn.layoutParams = railItem()
                btn.setPadding(Theme.dp(this, 3), 0, Theme.dp(this, 3), 0)
                for (i in 0 until btn.childCount) {
                    (btn.getChildAt(i) as? TextView)?.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Theme.sp(this, 11.5f).toFloat())
                }
            }
        }
        bar.addView(tvBoxBtn)
        bar.addView(searchBtn)
        bar.addView(settingsBtn)
        launchers["tvbox"] = tvBoxBtn
        launchers["search"] = searchBtn
        launchers["settings"] = settingsBtn
        wrap.addView(bar)
        return wrap
    }

    private fun animateScreenIn(v: View, rise: Boolean) {
        Theme.reveal(v, if (rise) Theme.dp(this, 4) else 0)
    }

    private fun replaceRoot(key: String, create: () -> Screen) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        cancelPlayerCheck()
        val hadPrior = stack.isNotEmpty()
        if (stack.size == 1 && stack[0].activeTab == key) return
        val cached = rootCache.remove(key)
        stack.lastOrNull()?.onHidden()
        val previousRoot = stack.firstOrNull()
        for (index in stack.lastIndex downTo 1) stack[index].onDestroy()
        stack.clear()
        contentFrame.removeAllViews()
        previousRoot?.activeTab?.let { rootCache[it] = previousRoot }
        while (rootCache.size > 2) {
            val entry = rootCache.entries.firstOrNull { it.value is ChannelScreen } ?: rootCache.entries.first()
            val evicted = entry.value
            rootCache.remove(entry.key)
            if (evicted is ChannelScreen) channelPages[evicted.type] = evicted.savePageState()
            evicted.onDestroy()
        }
        val screen = cached ?: create()
        rememberFocusChanges = false
        try {
            stack.add(screen)
            contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            syncChrome(screen)
            screen.onShown()
            resumeRootContent = cached != null || screen.hasContentFocusMemory()
            if (Theme.isArctic) screen.view.post {
                if (stack.lastOrNull() === screen && !railOpen) focusScreenContent(screen)
            } else if (hadPrior || screen is HomeScreen) navPills[screen.activeTab]?.requestFocus()
        } finally {
            rememberFocusChanges = true
        }
    }

    private fun pushScreen(screen: Screen) {
        cancelPlayerCheck()
        stack.lastOrNull()?.let { prev ->
            prev.lastFocused = currentFocus
            prev.rememberContentFocus(currentFocus)
            prev.onHidden()
        }
        stack.add(screen)
        contentFrame.removeAllViews()
        contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        syncChrome(screen)
        if (screen !is PlayerScreen) animateScreenIn(screen.view, rise = true)
        screen.onShown()
    }

    private fun syncChrome(screen: Screen) {
        if (Theme.isArctic) {
            setRailOpen(false)
            railReturnFocus = null
        } else topBarWrap.visibility = if (screen.showTopBar) View.VISIBLE else View.GONE
        val m = Theme.metrics(this)
        val barHeight = Theme.dp(this, 64) + (m.safeV - Theme.dp(this, 11)).coerceAtLeast(0)
        val margin = if (!Theme.isArctic && screen.showTopBar && screen !is HomeScreen) barHeight else 0
        val railMargin = 0 // Overlay rail never reserves screen space.
        val lp = contentFrame.layoutParams as FrameLayout.LayoutParams
        if (lp.topMargin != margin || lp.leftMargin != railMargin) {
            lp.topMargin = margin
            lp.leftMargin = railMargin
            contentFrame.layoutParams = lp
        }
        setChromeFloating(screen is HomeScreen)
        for ((k, v) in navPills) {
            v.isSelected = (k == screen.activeTab)
        }
    }

    private var floatingChrome = false

    private fun setChromeFloating(floating: Boolean) {
        floatingChrome = floating
        topBarWrap.setBackgroundColor(android.graphics.Color.TRANSPARENT)
        navDock.background = if (Theme.isArctic) null else Theme.box(if (floating) Theme.surfaceTint(150) else Theme.INK_900,
            Theme.LINE, radiusDp = 999, ctx = this)
    }

    override fun setHomeHeroVisible(visible: Boolean) {
        if (stack.lastOrNull() is HomeScreen) setChromeFloating(true)
    }

    override fun openHome() {
        replaceRoot("home") { HomeScreen(this, this) }
        // Explicit Home navigation always returns to the featured artwork.
        (stack.lastOrNull() as? HomeScreen)?.resetToHero()
        resumeRootContent = false
    }

    override fun openChannel(type: MediaType) {
        replaceRoot(type.wire) { ChannelScreen(this, this, type, channelPages.remove(type)) }
    }

    override fun openMe() {
        replaceRoot("me") { MeScreen(this, this) }
    }

    override fun openLive() {
        if (app.tvBox.liveStore.get().sources.none { it.channelCount > 0 }) {
            toast("请先导入直播源")
            return
        }
        replaceRoot("live") { LiveScreen(this, this) }
    }

    override fun openLivePlayer(channelId: String?) {
        if (app.tvBox.liveStore.get().sources.none { it.channelCount > 0 }) {
            toast("请先导入直播源")
            return
        }
        pushScreen(LivePlayerScreen(this, this, channelId))
    }

    /** The live tab only exists while the user has at least one imported live source. */
    private fun refreshLiveTab() {
        val hasLive = app.tvBox.liveStore.get().sources.any { it.channelCount > 0 }
        val existing = livePill
        if (hasLive && existing == null) {
            val pill = Theme.navPill(this, Copy.Nav.LIVE).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(this@MainActivity, 2)
                }
                if (Theme.isArctic) {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Theme.dp(this@MainActivity, 32)).apply {
                        bottomMargin = Theme.dp(this@MainActivity, 2)
                    }
                    setPadding(0, 0, 0, 0)
                }
                setOnClickListener { openLive() }
            }
            val meIndex = navDock.indexOfChild(navPills["me"])
            navDock.addView(pill, if (meIndex >= 0) meIndex else navDock.childCount)
            navPills["live"] = pill
            livePill = pill
            stack.lastOrNull()?.let { screen ->
                if (!Theme.isArctic) syncChrome(screen)
                else for ((key, tab) in navPills) tab.isSelected = key == screen.activeTab
            }
        } else if (!hasLive && existing != null) {
            navDock.removeView(existing)
            navPills.remove("live")
            livePill = null
            if (stack.lastOrNull() is LiveScreen || stack.lastOrNull() is LivePlayerScreen) openHome()
        }
    }

    override fun openSearch(initialQuery: String?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (initialQuery.isNullOrBlank() && stack.lastOrNull() is SearchScreen) return
        pushScreen(SearchScreen(this, this, initialQuery = initialQuery))
    }

    override fun openSettings() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is SettingsScreen) return
        pushScreen(SettingsScreen(this, this))
    }

    override fun openTvBoxConfig() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is TvBoxConfigScreen) return
        pushScreen(TvBoxConfigScreen(this, this))
    }

    override fun openCloudDrives() {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        if (stack.lastOrNull() is CloudDriveScreen) return
        pushScreen(CloudDriveScreen(this, this))
    }

    override fun openCollection(spec: DoubanCollection, initial: List<MediaItem>) {
        pushScreen(CollectionScreen(this, this, spec, initial))
    }

    override fun openDetail(id: String) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        pushScreen(DetailScreen(this, this, id))
    }

    override fun openPerson(id: String, nameHint: String?, photoHint: String?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        pushScreen(PersonScreen(this, this, id, nameHint, photoHint))
    }

    override fun openPlayer(id: String, episode: Int?, episodeKey: String?) = openPlayer(id, episode, episodeKey, null)

    private fun openPlayer(id: String, episode: Int?, episodeKey: String?, restored: Bundle?) {
        if (app.userStore.recovery().needed) { openRecovery(); return }
        val targetRequest = Triple(id, episode, episodeKey)
        if (playerCheckTarget == targetRequest) return
        val origin = stack.lastOrNull() ?: return
        cancelPlayerCheck()
        val generation = playerCheckGeneration
        playerCheckTarget = targetRequest
        val originFocus = currentFocus
        val cancel = Theme.pillButton(this, Copy.Action.CANCEL).apply {
            setOnClickListener { cancelPlayerCheck() }
        }
        val overlay = Theme.loadingBox(this, Copy.Extra.CHECKING_SOURCES).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
            isFocusable = false
            val card = getChildAt(0) as LinearLayout
            card.addView(cancel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(this@MainActivity, 15)
            })
            tag = originFocus
        }
        playerCheckOverlay = overlay
        mainCol.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        rootLayout.addView(overlay, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        cancel.requestFocus()
        playerCheckJob = scope.launch {
            try {
                val metadata = awaitScreenRequest(scope, timeoutMs = 22_000L) { app.douban.subject(id) }
                val history = app.userStore.get().history.firstOrNull { it.id == id }
                val preferred = episode ?: history?.episode?.coerceIn(1, 10000) ?: 1
                val key = if (episode == null) history?.episodeKey else episodeKey
                val resume = episode == null || restored != null
                val item = app.playback.prepareItem(metadata, preferred, app.douban.workHints(id), resume = resume, episodeKey = key)
                val target = if (resume || key != null) Rules.episodeToPlay(item, preferred, key) else preferred
                coroutineContext.ensureActive()
                if (generation != playerCheckGeneration || stack.lastOrNull() !== origin) return@launch
                clearPlayerCheck()
                val playerState = restored?.takeIf { if (key != null) item.episodeKey(target) == key else target == preferred && item.episodeKey(target) == null }
                pushScreen(PlayerScreen(this@MainActivity, this@MainActivity, item, target, playerState).apply { pendingFocus = playerState?.getString("focus") })
            } catch (timeout: TimeoutCancellationException) {
                if (generation == playerCheckGeneration) toast(Copy.Extra.TIMEOUT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                if (generation == playerCheckGeneration) {
                    toast(if (error.message == Copy.Extra.SOURCE_UNAVAILABLE) Copy.Extra.NO_SOURCE_YET else Copy.errorText(error))
                }
            } finally {
                if (generation == playerCheckGeneration) clearPlayerCheck()
            }
        }
    }

    private fun clearPlayerCheck() {
        playerCheckOverlay?.let {
            mainCol.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
            rootLayout.removeView(it)
            val origin = it.tag as? View
            if (origin?.isAttachedToWindow != true || !origin.isShown || !origin.requestFocus()) {
                if (stack.lastOrNull()?.restoreContentFocus() != true) focusTopBar()
            }
        }
        playerCheckOverlay = null
        playerCheckTarget = null
        playerCheckJob = null
    }

    private fun cancelPlayerCheck() {
        playerCheckGeneration++
        playerCheckJob?.cancel()
        clearPlayerCheck()
    }

    override fun back() {
        cancelPlayerCheck()
        if (stack.size <= 1) {
            openHome()
            return
        }
        rememberFocusChanges = false
        var focusRestoreQueued = false
        try {
            val popped = stack.removeAt(stack.lastIndex)
            popped.onHidden()
            popped.onDestroy()
            contentFrame.removeAllViews()
            val prev = stack.last()
            prev.view.animate().cancel()
            prev.view.alpha = 1f
            prev.view.translationY = 0f
            contentFrame.addView(prev.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            syncChrome(prev)
            prev.onShown()
            focusRestoreQueued = prev.view.post {
                try {
                    if (stack.lastOrNull() !== prev) return@post
                    val target = prev.lastFocused
                    if (target != null && (target in launchers.values || target in navPills.values) && target.isShown) target.requestFocus()
                    else if (prev.pendingFocus != null) prev.restoreRouteFocus()
                    else if (!prev.restoreContentFocus() && prev.view.findFocus() == null) {
                        if (Theme.isArctic) focusScreenContent(prev) else focusTopBar()
                    }
                } finally {
                    rememberFocusChanges = true
                }
            }
        } finally {
            if (!focusRestoreQueued) rememberFocusChanges = true
        }
    }

    override fun toast(text: String) {
        toastHideRunnable?.let { handler.removeCallbacks(it) }
        toastView.text = text
        toastView.visibility = View.VISIBLE
        toastView.animate().cancel()
        toastView.alpha = 0f
        toastView.animate().alpha(1f).setDuration(110L).setInterpolator(Theme.decelerate).start()
        val r = Runnable { toastView.visibility = View.GONE }
        toastHideRunnable = r
        handler.postDelayed(r, 2400L)
    }

    override fun saveUser(action: (UserState) -> StateAction, onSaved: (UserState) -> Unit) {
        app.userWriter.dispatch(action) { result ->
            if (isFinishing || isDestroyed) return@dispatch
            result.fold(onSuccess = onSaved, onFailure = { toast(Copy.Extra.SAVE_ERROR) })
        }
    }

    private fun openRecovery() {
        if (stack.lastOrNull() is RecoveryScreen) return
        cancelPlayerCheck()
        stack.lastOrNull()?.onHidden()
        stack.asReversed().forEach { it.onDestroy() }
        stack.clear()
        rootCache.values.forEach { it.onDestroy() }
        rootCache.clear()
        contentFrame.removeAllViews()
        val screen = RecoveryScreen(this, this) {
            stack.forEach { it.onDestroy() }
            stack.clear()
            contentFrame.removeAllViews()
            openHome()
        }
        stack.add(screen)
        contentFrame.addView(screen.view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        syncChrome(screen)
        screen.onShown()
    }

    override fun confirm(title: String, confirmText: String, destructive: Boolean, onConfirm: () -> Unit) {
        closeModal()
        val m = Theme.metrics(this)
        val returnFocus = currentFocus
        val scrim = FrameLayout(this).apply {
            setBackgroundColor(Theme.SCRIM)
            isClickable = true
            isFocusable = false
        }
        val cardW = minOf(Theme.dp(this, 440), m.innerW)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Theme.dp(this@MainActivity, 28), Theme.dp(this@MainActivity, 26), Theme.dp(this@MainActivity, 28), Theme.dp(this@MainActivity, 24))
            background = Theme.box(Theme.GLASS_STRONG, Theme.LINE_2, radiusDp = 18, ctx = this@MainActivity)
            layoutParams = FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        card.addView(Theme.label(this, title, sp = 17.5f, color = Theme.PAPER_100, bold = true, maxLines = 3).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(this@MainActivity, 22)
            }
        })
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            clipChildren = false
        }
        val cancelBtn = Theme.pillButton(this, Copy.Action.CANCEL).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(this@MainActivity, 12)
            }
            setOnClickListener {
                closeModal()
                returnFocus?.requestFocus()
            }
        }
        val okBtn = Theme.pillButton(this, confirmText, primary = !destructive, danger = destructive).apply {
            setOnClickListener {
                closeModal()
                onConfirm()
                returnFocus?.requestFocus()
            }
        }
        row.addView(cancelBtn)
        row.addView(okBtn)
        card.addView(row)
        scrim.addView(card)
        scrim.tag = returnFocus
        modalOverlay = scrim
        mainCol.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        rootLayout.addView(scrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        card.alpha = 0f
        card.scaleX = 0.96f
        card.scaleY = 0.96f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(120L).setInterpolator(Theme.decelerate).start()
        cancelBtn.requestFocus()
    }

    private fun isDescendant(view: View, ancestor: View): Boolean {
        var parent: View? = view
        while (parent != null) {
            if (parent === ancestor) return true
            parent = parent.parent as? View
        }
        return false
    }

    private fun setRailOpen(open: Boolean) {
        if (!Theme.isArctic || !::topBarWrap.isInitialized) return
        railOpen = open
        topBarWrap.visibility = if (open) View.VISIBLE else View.GONE
        topBarWrap.descendantFocusability = if (open) ViewGroup.FOCUS_AFTER_DESCENDANTS else ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (open) topBarWrap.bringToFront()
    }

    private fun focusScreenContent(screen: Screen): Boolean {
        if (screen.restoreContentFocus()) return true
        if (screen is HomeScreen) return screen.focusHeroFromBar()
        if (screen is ChannelScreen && screen.focusFilter()) return true
        return screen.view.requestFocus(View.FOCUS_RIGHT)
    }

    private fun openRail(): Boolean {
        val screen = stack.lastOrNull() ?: return false
        if (!screen.showTopBar || !screen.allowsRailNavigation()) return false
        if (railOpen) return true
        railReturnFocus = currentFocus?.takeIf { isDescendant(it, screen.view) }
        screen.rememberContentFocus(railReturnFocus)
        setRailOpen(true)
        val key = screen.chromeFocusKey
        if ((launchers[key] ?: navPills[key] ?: navPills["home"])?.requestFocus() != true) {
            setRailOpen(false)
            return false
        }
        return true
    }

    private fun returnFromRail(): Boolean {
        val screen = stack.lastOrNull() ?: return false
        val target = railReturnFocus
        railReturnFocus = null
        if (target != null && target.isAttachedToWindow && target.isShown && isDescendant(target, screen.view) && target.requestFocus()) {
            setRailOpen(false)
        } else {
            setRailOpen(false)
            focusScreenContent(screen)
        }
        return true
    }

    private fun handleRailKey(event: KeyEvent): Boolean {
        val screen = stack.lastOrNull() ?: return false
        if (!screen.showTopBar || !screen.allowsRailNavigation()) return false
        if (railOpen) {
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) return returnFromRail()
            // Let Activity.onBackPressed handle Back once, on key release.
            // Prevent vertical focus from wandering from the first/last menu item into content.
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP || event.keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                val focus = currentFocus ?: return true
                val direction = if (event.keyCode == KeyEvent.KEYCODE_DPAD_UP) View.FOCUS_UP else View.FOCUS_DOWN
                android.view.FocusFinder.getInstance().findNextFocus(topBarWrap, focus, direction)?.requestFocus(direction)
                return true
            }
            if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) return true
            return false
        }
        if (event.keyCode == KeyEvent.KEYCODE_MENU) return openRail()
        if (event.keyCode != KeyEvent.KEYCODE_DPAD_LEFT) return false
        val focus = currentFocus ?: return openRail()
        var node: View? = focus
        while (node != null && node !== screen.view) {
            if (node is androidx.leanback.widget.BaseGridView) {
                val holder = node.findContainingViewHolder(focus)
                if (holder != null) {
                    val position = holder.bindingAdapterPosition
                    if (position < 0) return false
                    if (node is androidx.leanback.widget.HorizontalGridView) {
                        return if (position == 0) openRail() else false
                    }
                    if (node is androidx.leanback.widget.VerticalGridView && holder.itemView is MediaCardView) {
                        // Actual first-column bounds work for both 4- and 6-column grids.
                        return if (holder.itemView.left <= node.paddingLeft + Theme.dp(this, 12)) openRail() else false
                    }
                }
            }
            node = node.parent as? View
        }
        val group = screen.view as? ViewGroup ?: return false
        val next = android.view.FocusFinder.getInstance().findNextFocus(group, focus, View.FOCUS_LEFT)
        return if (next == null || next === focus) openRail() else false
    }

    override fun focusTopBar() {
        if (Theme.isArctic) { openRail(); return }
        if (!topBarWrap.isShown) return
        val key = stack.lastOrNull()?.chromeFocusKey
        (launchers[key] ?: navPills[key] ?: navPills["home"])?.requestFocus()
    }

    private fun closeModal() {
        val m = modalOverlay ?: return
        modalOverlay = null
        mainCol.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        rootLayout.removeView(m)
        (m.tag as? View)?.requestFocus()
    }
}
