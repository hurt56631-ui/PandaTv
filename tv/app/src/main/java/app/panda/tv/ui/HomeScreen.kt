package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.view.FocusFinder
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.R
import app.panda.tv.data.DailyCollection
import app.panda.tv.data.DoubanCollection
import app.panda.tv.model.Copy
import app.panda.tv.model.HistoryEntry
import app.panda.tv.model.HomeFeed
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.RankBoard
import app.panda.tv.model.Rules
import app.panda.tv.model.Shelf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

class HomeScreen(ctx: Context, nav: Navigator, saved: android.os.Bundle? = null) : Screen(ctx, nav) {
    override val activeTab: String = "home"

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val container = FrameLayout(ctx).apply {
        clipChildren = true
        clipToPadding = true
        setBackgroundColor(Theme.INK_950)
    }
    private var browsePreview: MediaItem? = null
    private val posterPool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(0, 18) }
    private val widePool = RecyclerView.RecycledViewPool().apply { setMaxRecycledViews(1, 12) }

    private val homeList = Theme.homeVerticalList(ctx, container).apply {
        setVerticalSpacing(Theme.dp(ctx, 20))
        setPadding(0, 0, 0, Theme.dp(ctx, 44))
        val barHeight = Theme.dp(ctx, 64) + (m.safeV - Theme.dp(ctx, 11)).coerceAtLeast(0)
        Theme.alignLowEdge(this, barHeight)
        addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateHeroChrome()
            }

            override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
                if (newState == RecyclerView.SCROLL_STATE_DRAGGING) anchorHero = false
            }
        })
        setOnKeyInterceptListener { event ->
            val direction = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
                KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
                else -> return@setOnKeyInterceptListener false
            }
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyInterceptListener false
            val focused = findFocus() ?: return@setOnKeyInterceptListener false
            val holder = findContainingViewHolder(focused)
            if (holder !is RankViewHolder) return@setOnKeyInterceptListener false
            // At a board's horizontal edge, global geometric focus can choose
            // a top-bar button instead of staying in the visible rank row.
            FocusFinder.getInstance().findNextFocus(holder.itemView as ViewGroup, focused, direction)?.requestFocus(direction)
            true
        }
        setOnUnhandledKeyListener { event ->
            if (event.action == KeyEvent.ACTION_DOWN && event.keyCode == KeyEvent.KEYCODE_DPAD_UP && selectedPosition == 0) {
                nav.focusTopBar()
                true
            } else false
        }
    }

    private val homeAdapter = HomeAdapter()
    private var feed: HomeFeed? = null
    private var heroIndex = saved?.getInt("hero") ?: 0
    private var heroId = saved?.getString("heroId")
    private var restoreShelf = saved?.getString("shelf")
    private var lastShelf: String? = null
    private var anchorHero = saved == null

    fun heroAtTop(): Boolean {
        val row = homeList.findViewHolderForAdapterPosition(0)?.itemView
        return feed?.hero?.isNotEmpty() == true && (row == null && homeList.selectedPosition <= 0 ||
            row != null && row.top >= -Theme.dp(ctx, 6))
    }

    private fun updateHeroChrome() {
        if (visible && !destroyed) {
            nav.setHomeHeroVisible(heroAtTop())
        }
    }

    fun resetToHero() {
        anchorHero = true
        restoreShelf = null
        pendingFocus = null
        lastShelf = null
        if (!visible || destroyed) return
        if (homeAdapter.itemCount > 0) {
            homeList.selectedPosition = 0
            homeList.scrollToPosition(0)
        }
        if (Theme.isArctic) focusHeroFromBar() else nav.focusTopBar()
        homeList.post { updateHeroChrome() }
    }

    fun focusHeroFromBar(): Boolean {
        if (homeAdapter.itemCount == 0) return true
        anchorHero = false
        homeList.selectedPosition = 0
        homeList.scrollToPosition(0)
        homeList.post {
            if (visible && !destroyed) {
                val target = activeHeroHolder?.primaryButton
                if (target != null && target.isShown) target.requestFocus()
                else homeList.requestFocus()
            }
        }
        return true
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && homeList.hasFocus()) {
            anchorHero = false
            lastHeroKeyAt = android.os.SystemClock.uptimeMillis()
        }
        return false
    }

    override fun saveRoute() = super.saveRoute().apply {
        putString("shelf", restoreShelf ?: if (visible) homeAdapter.keyAt(homeList.selectedPosition) else lastShelf)
        putInt("hero", heroIndex)
        putString("heroId", heroId)
    }
    private var loadJob: Job? = null
    private var heroAutoJob: Job? = null
    private var artworkJob: Job? = null
    private var collectionsJob: Job? = null
    private var collections: List<DailyCollection> = emptyList()
    private var collectionsLoading = false
    private val enhancedArtwork = HashMap<String, String>()
    private var lastHeroKeyAt = 0L
    private var artworkGeneration = 0
    private var artworkIds: List<String> = emptyList()
    private var visible = false
    private var destroyed = false
    private var activeHeroHolder: HeroViewHolder? = null

    private val artworkSurface = FocusArtworkSurface(ctx, nav, container) { selected ->
        browsePreview = selected
        activeHeroHolder?.showBrowsingPreview(selected)
    }
    override val view: View get() = artworkSurface

    init {
        homeList.adapter = homeAdapter
        load()
    }

    override fun onShown() {
        visible = true
        updateHeroChrome()
        startHeroAutoCycle()
        enhanceArtwork()
        refreshCollections()
    }

    override fun onHidden() {
        if (visible) lastShelf = homeAdapter.keyAt(homeList.selectedPosition) ?: lastShelf
        visible = false
        heroAutoJob?.cancel()
        artworkJob?.cancel()
        collectionsJob?.cancel()
    }

    override fun onDestroy() {
        destroyed = true
        visible = false
        heroAutoJob?.cancel()
        loadJob?.cancel()
        scope.cancel()
    }

    private fun startHeroAutoCycle() {
        heroAutoJob?.cancel()
        heroAutoJob = scope.launch {
            while (!destroyed && visible) {
                delay(5_000L)
                val holder = activeHeroHolder
                if (visible && holder != null && holder.itemView.isAttachedToWindow &&
                    holder.itemView.hasWindowFocus() && (holder.itemView.hasFocus() || !homeList.hasFocus()) && browsePreview == null && homeList.scrollState == RecyclerView.SCROLL_STATE_IDLE &&
                    android.os.SystemClock.uptimeMillis() - lastHeroKeyAt >= 5_000L
                ) {
                    if (heroAtTop()) holder.advanceReadyHero()
                }
            }
        }
    }

    private fun load() {
        loadJob?.cancel()
        showLoading()
        loadJob = scope.launch {
            try {
                val initial = nav.app.douban.home { updated ->
                    scope.launch {
                        if (!destroyed) {
                            feed = updated
                            showFeed()
                        }
                    }
                }
                if (destroyed) return@launch
                feed = initial
                showFeed()
            } catch (t: Throwable) {
                if (!destroyed && feed == null) {
                    container.removeAllViews()
                    val errBox = Theme.emptyOrErrorBox(ctx, Copy.errorText(t), Copy.Action.RETRY, focusRetry = true) { load() }
                    container.addView(errBox)
                }
            }
        }
    }

    private fun refreshCollections(force: Boolean = false) {
        if (collectionsJob?.isActive == true) return
        collectionsLoading = true
        if (homeList.parent != null) syncBlocks()
        collectionsJob = scope.launch {
            try {
                val rows = nav.app.douban.dailyCollections(force = force) { cached ->
                    scope.launch {
                        if (visible && !destroyed) { collections = cached; if (homeList.parent == null && cached.isNotEmpty()) showFeed() else syncBlocks() }
                    }
                }
                if (visible && !destroyed) { collections = rows; if (homeList.parent == null && rows.isNotEmpty()) showFeed() else syncBlocks() }
            } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (_: Exception) { /* Keep cached rows. */ }
            finally {
                collectionsLoading = false
                if (visible && !destroyed) syncBlocks()
            }
        }
    }

    private fun showLoading() {
        container.removeAllViews()
        container.addView(Theme.loadingBox(ctx))
    }

    private fun showFeed() {
        val firstMount = homeList.parent == null
        val hadHero = homeAdapter.keyAt(0) == "hero"
        if (firstMount) {
            container.removeAllViews()
            container.addView(homeList, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        syncBlocks()
        if (anchorHero && pendingFocus == null && restoreShelf == null && homeAdapter.itemCount > 0 &&
            (firstMount || !hadHero && feed?.hero?.isNotEmpty() == true || homeList.selectedPosition > 0)
        ) {
            homeList.selectedPosition = 0
            homeList.scrollToPosition(0)
            if (visible && (firstMount || homeList.hasFocus())) {
                if (Theme.isArctic) focusHeroFromBar() else nav.focusTopBar()
            }
        }
        homeList.post { updateHeroChrome() }
        enhanceArtwork()
    }

    private fun enhanceArtwork() {
        if (!visible || destroyed) return
        val items = feed?.hero.orEmpty()
        if (items.isEmpty()) return
        val ids = items.map { it.id }
        if (artworkJob?.isActive == true && artworkIds == ids) return
        artworkIds = ids
        artworkJob?.cancel()
        val generation = ++artworkGeneration
        artworkJob = scope.launch {
            for (item in items) {
                val url = enhancedArtwork[item.id] ?: (if (nav.app.artwork.enabled()) nav.app.artwork.backdrop(item) else null)
                    ?: (if (item.backdrop == null) nav.app.douban.landscapeGallery(item).firstOrNull() else null)
                    ?: continue
                if (generation != artworkGeneration || destroyed || !visible) return@launch
                enhancedArtwork[item.id] = url
                activeHeroHolder?.upgradeArtwork(item.id, url)
            }
        }
    }

    private fun syncBlocks() {
        val current = feed ?: HomeFeed(emptyList(), emptyList())
        val next = ArrayList<HomeBlock>()
        val barHeight = Theme.dp(ctx, 64) + (m.safeV - Theme.dp(ctx, 11)).coerceAtLeast(0)
        val padTop = if (current.hero.isEmpty() && !Theme.isArctic) barHeight else 0
        if (homeList.paddingTop != padTop) homeList.setPadding(0, padTop, 0, Theme.dp(ctx, 44))
        if (current.hero.isNotEmpty()) {
            next.add(HomeBlock.Hero(current.hero))
        }
        // Home is a collection discovery page. Categories and history remain in navigation.
        for (collection in collections) {
            if (collection.items.isNotEmpty()) next.add(HomeBlock.Collection(collection))
        }
        if (collections.size < 6) next.add(HomeBlock.CollectionStatus(collectionsLoading, collections.size))
        homeAdapter.submit(next)
        restoreShelf?.let { key ->
            val index = next.indexOfFirst { it.key == key }
            if (index >= 0) {
                lastShelf = key
                restoreShelf = null
                homeList.selectedPosition = index
            }
        }
    }

    private sealed interface HomeBlock {
        val key: String
        val viewType: Int
        fun sameContent(other: HomeBlock): Boolean

        data class Hero(val items: List<MediaItem>) : HomeBlock {
            override val key: String = "hero"
            override val viewType: Int = TYPE_HERO
            override fun sameContent(other: HomeBlock): Boolean = other is Hero && other.items == items
        }

        data class Continue(val pairs: List<Pair<MediaItem, HistoryEntry>>, val sig: String) : HomeBlock {
            override val key: String = "continue"
            override val viewType: Int = TYPE_SHELF_WIDE
            override fun sameContent(other: HomeBlock): Boolean = other is Continue && other.sig == sig
        }

        data class Row(val shelf: Shelf.RowShelf) : HomeBlock {
            override val key: String = shelf.shelfId
            override val viewType: Int = if (shelf.kind == "wide") TYPE_SHELF_WIDE else TYPE_SHELF_POSTER
            override fun sameContent(other: HomeBlock): Boolean = other is Row && other.shelf.items == shelf.items && other.shelf.title == shelf.title
        }

        data class Collection(val collection: DailyCollection) : HomeBlock {
            override val key: String = "collection-" + collection.spec.key
            override val viewType: Int = TYPE_SHELF_POSTER
            override fun sameContent(other: HomeBlock): Boolean = other is Collection && other.collection == collection
        }

        data class CollectionStatus(val loading: Boolean, val count: Int) : HomeBlock {
            override val key: String = "collections-status"
            override val viewType: Int = TYPE_COLLECTION_STATUS
            override fun sameContent(other: HomeBlock): Boolean = this == other
        }

        data class Rank(val boards: List<RankBoard>) : HomeBlock {
            override val key: String = "rank"
            override val viewType: Int = TYPE_RANK
            override fun sameContent(other: HomeBlock): Boolean = other is Rank && other.boards == boards
        }
    }

    private inner class HomeAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private var blocks: List<HomeBlock> = emptyList()

        init {
            setHasStableIds(true)
        }

        fun keyAt(index: Int) = blocks.getOrNull(index)?.key

        fun submit(next: List<HomeBlock>) {
            val previous = blocks
            val changes = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
                override fun getOldListSize() = previous.size
                override fun getNewListSize() = next.size
                override fun areItemsTheSame(old: Int, new: Int) = previous[old].key == next[new].key
                override fun areContentsTheSame(old: Int, new: Int) = previous[old].sameContent(next[new])
                override fun getChangePayload(old: Int, new: Int): Any = PAYLOAD_UPDATE
            })
            blocks = next
            changes.dispatchUpdatesTo(this)
        }

        override fun getItemCount(): Int = blocks.size

        override fun getItemId(position: Int): Long = blocks[position].key.hashCode().toLong()

        override fun getItemViewType(position: Int): Int = blocks[position].viewType

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return when (viewType) {
                TYPE_HERO -> HeroViewHolder()
                TYPE_SHELF_WIDE -> ShelfViewHolder(wide = true)
                TYPE_SHELF_POSTER -> ShelfViewHolder(wide = false)
                TYPE_COLLECTION_STATUS -> CollectionStatusHolder()
                else -> RankViewHolder()
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            bindBlock(holder, blocks[position])
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            bindBlock(holder, blocks[position])
        }

        private fun bindBlock(holder: RecyclerView.ViewHolder, block: HomeBlock) {
            when {
                holder is HeroViewHolder && block is HomeBlock.Hero -> holder.bind(block.items)
                holder is ShelfViewHolder && block is HomeBlock.Continue -> holder.bindContinue(block.pairs)
                holder is ShelfViewHolder && block is HomeBlock.Row -> holder.bindShelf(block.shelf)
                holder is ShelfViewHolder && block is HomeBlock.Collection -> holder.bindCollection(block.collection)
                holder is RankViewHolder && block is HomeBlock.Rank -> holder.bind(block.boards)
                holder is CollectionStatusHolder && block is HomeBlock.CollectionStatus -> holder.bind(block)
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            if (holder is HeroViewHolder) {
                activeHeroHolder = holder
                holder.showBrowsingPreview(browsePreview)
                holder.resumeArtwork()
                homeList.post { updateHeroChrome() }
            }
        }

        override fun onViewDetachedFromWindow(holder: RecyclerView.ViewHolder) {
            if (holder === activeHeroHolder) {
                activeHeroHolder = null
                homeList.post { updateHeroChrome() }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is HeroViewHolder) holder.releaseImages()
            super.onViewRecycled(holder)
        }
    }

    private inner class CollectionStatusHolder : RecyclerView.ViewHolder(LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 18))
        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }) {
        private val status = Theme.label(ctx, sp = 16f, color = Theme.PAPER_100, maxLines = 2)
        private val retry = Theme.pillButton(ctx, "重新获取豆瓣片单").apply {
            setOnClickListener { refreshCollections(force = true) }
        }
        init {
            (itemView as LinearLayout).addView(status)
            (itemView as LinearLayout).addView(retry, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 10)
            })
        }
        fun bind(block: HomeBlock.CollectionStatus) {
            status.text = if (block.loading) "正在获取豆瓣片单…" else if (block.count == 0) "暂时没有可用豆瓣片单" else "已加载 ${block.count} 组豆瓣片单，部分暂不可用"
            retry.visibility = if (block.loading) View.GONE else View.VISIBLE
        }
    }

    private inner class HeroViewHolder : RecyclerView.ViewHolder(buildHeroOuter()) {
        private val outer = itemView as HeroWrapperView
        private val card = FrameLayout(ctx)
        private val backdropLayer = FrameLayout(ctx)
        private val heroImages = LinkedHashMap<String, FixedSizeImageView>()
        private val readyImages = HashSet<String>()
        private val heroUrls = HashMap<String, String?>()
        private var visibleImage: FixedSizeImageView? = null
        private val heroScrims = ArrayList<View>()
        private var previewItem: MediaItem? = null
        private val titleTv = Theme.artworkLabel(ctx, sp = 40f, bold = true, maxLines = 2)
        private val scoreTv = Theme.label(ctx, sp = 13.5f, color = Theme.AMBER_400, bold = true)
        private val metaTv = Theme.artworkLabel(ctx, sp = 13.5f, maxLines = 1)
        private val synTv = Theme.artworkLabel(ctx, sp = 15f, maxLines = 2).apply {
            setLineSpacing(Theme.dp(ctx, 3).toFloat(), 1f)
        }
        val primaryButton = Theme.cinemaPlayButton(ctx, Copy.Action.PLAY)
        private val detailBtn = Theme.pillButton(ctx, Copy.Action.DETAIL, padH = 18, padV = 9, sp = 14f)
        private val dots = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        private var currentItems: List<MediaItem> = emptyList()
        private val failedImages = HashSet<String>()
        private val upgradeImages = HashMap<String, FixedSizeImageView>()
        private val topEscape = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                if (homeList.selectedPosition != 0 || outer.top < -Theme.dp(ctx, 4)) {
                    homeList.setSelectedPositionSmooth(0)
                } else {
                    nav.focusTopBar()
                }
                true
            } else false
        }

        init {
            val h = (m.screenH * 0.74f).toInt().coerceAtLeast(Theme.dp(ctx, 300))
            outer.primaryFocusTarget = primaryButton
            card.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
            card.setBackgroundColor(Theme.INK_950)
            card.clipChildren = false
            card.clipToPadding = false
            card.addView(backdropLayer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

            // Like desktop: edge-to-edge artwork, left text scrim and a seamless bottom fade.
            // Fade into the active page color instead of forcing a black rectangle in light mode.
            val sideScrim = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.LEFT_RIGHT,
                    intArrayOf(Theme.surfaceTint(112),
                        Theme.surfaceTint(55),
                        Theme.surfaceTint(12), Theme.surfaceTint(0), Theme.surfaceTint(0),
                        Theme.surfaceTint(0), Theme.surfaceTint(0)),
                )
            }
            val bottomScrim = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.BOTTOM_TOP,
                    intArrayOf(Theme.INK_950, Theme.surfaceTint(155),
                        Theme.surfaceTint(70), Theme.surfaceTint(12), Theme.surfaceTint(0)),
                )
            }
            val topScrim = View(ctx).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Theme.surfaceTint(55),
                        Theme.surfaceTint(10), Theme.surfaceTint(0)),
                )
            }
            card.addView(sideScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            card.addView(bottomScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (h * 0.46f).toInt(), Gravity.BOTTOM))
            card.addView(topScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, (h * 0.27f).toInt(), Gravity.TOP))
            heroScrims.addAll(listOf(sideScrim, bottomScrim, topScrim))

            val maxTextW = (m.innerW * 0.54f).toInt()
            val col = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.BOTTOM
                clipChildren = false
                clipToPadding = false
                setPadding(m.pageH, Theme.dp(ctx, 90), m.pageH, Theme.dp(ctx, 30))
            }
            col.addView(titleTv, LinearLayout.LayoutParams(maxTextW, ViewGroup.LayoutParams.WRAP_CONTENT))

            val metaRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(maxTextW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 7)
                }
            }
            scoreTv.apply {
                setPadding(Theme.dp(ctx, 7), Theme.dp(ctx, 2), Theme.dp(ctx, 7), Theme.dp(ctx, 2))
                background = Theme.box(0x33F4BD62, 0, radiusDp = 6, ctx = ctx)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(ctx, 10)
                }
            }
            metaRow.addView(scoreTv)
            metaRow.addView(metaTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(metaRow)

            synTv.layoutParams = LinearLayout.LayoutParams(maxTextW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 8)
            }
            col.addView(synTv)

            val btnRow = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = Theme.dp(ctx, 18)
                }
            }
            primaryButton.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 12)
            }
            detailBtn.layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 10)
            }

            primaryButton.setOnKeyListener(topEscape)
            detailBtn.setOnKeyListener(topEscape)
            btnRow.addView(primaryButton)
            btnRow.addView(detailBtn)
            col.addView(btnRow)
            col.addView(dots, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, Theme.dp(ctx, 18)).apply {
                topMargin = Theme.dp(ctx, 10)
            })
            card.addView(col, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            outer.addView(card)
        }

        fun bind(feedItems: List<MediaItem>) {
            val items = feedItems.take(10)
            val changed = items != currentItems
            val previewsChanged = items.map { it.id to it.backdrop } != currentItems.map { it.id to it.backdrop }
            currentItems = items
            if (items.isEmpty()) return
            heroIndex = if (heroId == null) heroIndex.coerceIn(items.indices)
                else items.indexOfFirst { it.id == heroId }.coerceAtLeast(0)
            if (previewsChanged) {
                failedImages.clear()
                preloadHeroImages()
            }
            dots.visibility = if (items.size > 1 && previewItem == null) View.VISIBLE else View.GONE
            if (changed || titleTv.text.isEmpty()) {
                renderCurrent(animate = false)
            }
        }

        fun resumeArtwork() {
            preloadHeroImages()
            currentItems.forEach { item -> enhancedArtwork[item.id]?.let { upgradeArtwork(item.id, it) } }
        }

        fun releaseImages() {
            clearHeroImages()
            failedImages.clear()
            currentItems = emptyList()
        }

        private fun clearHeroImages() {
            heroImages.values.forEach { nav.app.images.clear(it) }
            upgradeImages.values.forEach { nav.app.images.clear(it) }
            upgradeImages.clear()
            backdropLayer.removeAllViews()
            heroImages.clear()
            readyImages.clear()
            heroUrls.clear()
            visibleImage = null
        }

        /** Keep at most the selected image and two upcoming frames decoded. */
        private fun preloadHeroImages() {
            if (currentItems.isEmpty()) return
            val n = currentItems.size
            fun url(item: MediaItem): String? = enhancedArtwork[item.id] ?: item.backdrop
            val selected = currentItems[heroIndex.coerceIn(currentItems.indices)]
            val upcoming = (1 until n).map { currentItems[(heroIndex + it) % n] }
                .filter { url(it) != null && it.id !in failedImages }.take(2)
            val desired = (listOf(selected) + upcoming).associate { it.id to url(it) }
            for (id in upgradeImages.keys.toList()) {
                if (!desired.containsKey(id)) upgradeImages.remove(id)?.let { nav.app.images.clear(it) }
            }
            for (id in heroImages.keys.toList()) {
                if (!desired.containsKey(id) || (desired[id] != heroUrls[id] && id !in readyImages)) {
                    val old = heroImages.remove(id) ?: continue
                    if (visibleImage === old) visibleImage = null
                    nav.app.images.clear(old)
                    backdropLayer.removeView(old)
                    heroUrls.remove(id)
                    readyImages.remove(id)
                }
            }
            val width = if (TvMotion.isConstrained(ctx)) 1280 else 1920
            for ((id, url) in desired) {
                if (url == null || id in failedImages || heroImages.containsKey(id)) continue
                val image = FixedSizeImageView(ctx).apply {
                    scaleType = ImageView.ScaleType.CENTER_CROP
                    imageAlpha = 255
                    visibility = View.INVISIBLE
                }
                heroImages[id] = image
                heroUrls[id] = url
                backdropLayer.addView(image, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                nav.app.images.load(image, url, width, width * 9 / 16, priority = true) { ok ->
                    if (heroImages[id] !== image) return@load
                    image.animate().cancel()
                    image.alpha = 1f
                    val d = image.drawable
                    if (ok && d != null && d.intrinsicWidth >= 1000 && d.intrinsicHeight >= 560 &&
                        d.intrinsicWidth.toFloat() / d.intrinsicHeight in 1.5f..2.4f) {
                        readyImages.add(id)
                        if (heroId == id) showHeroImage(id, animate = false)
                    } else {
                        failedImages.add(id)
                        heroImages.remove(id)
                        heroUrls.remove(id)
                        readyImages.remove(id)
                        nav.app.images.clear(image)
                        backdropLayer.removeView(image)
                        // Try a later candidate instead of restarting the same failed photo.
                        outer.post { if (outer.isAttachedToWindow && !destroyed) preloadHeroImages() }
                    }
                }
            }
        }

        fun upgradeArtwork(id: String, url: String) {
            enhancedArtwork[id] = url
            if (heroUrls[id] != url) failedImages.remove(id)
            val previous = heroImages[id]
            if (previous == null || id !in readyImages) {
                preloadHeroImages()
                return
            }
            if (heroUrls[id] == url || upgradeImages.containsKey(id)) return
            // Replace only after the new file is decoded and validated.
            val replacement = FixedSizeImageView(ctx).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                visibility = View.INVISIBLE
            }
            upgradeImages[id] = replacement
            val width = if (TvMotion.isConstrained(ctx)) 1280 else 1920
            nav.app.images.load(replacement, url, width, width * 9 / 16, priority = true) { ok ->
                if (upgradeImages[id] !== replacement) return@load
                upgradeImages.remove(id)
                val d = replacement.drawable
                if (!ok || d == null || d.intrinsicWidth < 1000 || d.intrinsicHeight < 560 ||
                    d.intrinsicWidth.toFloat() / d.intrinsicHeight !in 1.5f..2.4f ||
                    heroImages[id] !== previous || destroyed) {
                    nav.app.images.clear(replacement)
                    return@load
                }
                replacement.animate().cancel()
                replacement.alpha = 1f
                backdropLayer.addView(replacement, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                heroImages[id] = replacement
                heroUrls[id] = url
                if (visibleImage === previous) visibleImage = null
                nav.app.images.clear(previous)
                backdropLayer.removeView(previous)
                if (heroId == id) showHeroImage(id, animate = false)
            }
        }

        private fun showHeroImage(id: String, animate: Boolean) {
            val target = heroImages[id]?.takeIf { id in readyImages }
            val previous = visibleImage
            if (target === previous && target != null) return
            heroImages.values.forEach { image ->
                image.animate().cancel()
                image.alpha = 1f
                image.visibility = if (image === target) View.VISIBLE else View.INVISIBLE
            }
            visibleImage = target
            target?.bringToFront()
        }

        fun advanceReadyHero() {
            if (currentItems.size < 2) return
            // Never show the next title with the previous picture. Slow/unavailable
            // artwork is skipped until it has actually loaded.
            for (step in 1 until currentItems.size) {
                val next = (heroIndex + step) % currentItems.size
                if (currentItems[next].id in readyImages) {
                    heroIndex = next
                    renderCurrent(animate = true)
                    preloadHeroImages()
                    return
                }
            }
            preloadHeroImages()
        }

        fun showBrowsingPreview(item: MediaItem?) {
            if (previewItem?.id == item?.id && previewItem == item) return
            previewItem = item
            card.setBackgroundColor(if (item == null) Theme.INK_950 else Color.TRANSPARENT)
            backdropLayer.visibility = if (item == null) View.VISIBLE else View.INVISIBLE
            heroScrims.forEach { it.visibility = if (item == null) View.VISIBLE else View.INVISIBLE }
            renderCurrent(animate = false)
        }

        fun renderCurrent(animate: Boolean) {
            if (currentItems.isEmpty()) return
            val featured = currentItems[heroIndex.coerceIn(0, currentItems.lastIndex)]
            heroId = featured.id
            val item = previewItem ?: featured
            if (previewItem == null) showHeroImage(featured.id, animate)
            dots.removeAllViews()
            dots.visibility = if (previewItem == null && currentItems.size > 1) View.VISIBLE else View.GONE
            currentItems.forEachIndexed { index, _ ->
                val active = index == heroIndex
                dots.addView(View(ctx).apply {
                    background = Theme.box(if (active) Theme.PAPER_100 else Theme.PAPER_32, radiusDp = 999, ctx = ctx)
                }, LinearLayout.LayoutParams(Theme.dp(ctx, if (active) 14 else 5), Theme.dp(ctx, 5)).apply {
                    rightMargin = Theme.dp(ctx, 5)
                })
            }
            titleTv.text = item.title
            val s = Rules.scoreText(item)
            scoreTv.visibility = if (s != null) View.VISIBLE else View.GONE
            scoreTv.text = s ?: ""
            metaTv.text = Rules.metaParts(item).joinToString(" · ")
            val hasSyn = !item.synopsis.isNullOrEmpty()
            synTv.visibility = if (hasSyn) View.VISIBLE else View.GONE
            synTv.text = item.synopsis ?: ""
            primaryButton.setOnClickListener {
                nav.openPlayer(item.id)
            }
            detailBtn.setOnClickListener { nav.openDetail(item.id) }
            if (animate && TvMotion.enabled(ctx)) {
                titleTv.animate().cancel()
                titleTv.alpha = 0.35f
                titleTv.animate().alpha(1f).setDuration(140L).setInterpolator(Theme.decelerate).start()
            }
        }
    }

    private fun buildHeroOuter(): HeroWrapperView {
        return HeroWrapperView(ctx).apply {
            clipChildren = false
            clipToPadding = false
            setPadding(0, 0, 0, 0)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private class HeroWrapperView(context: Context) : FrameLayout(context) {
        var primaryFocusTarget: View? = null

        override fun onRequestFocusInDescendants(direction: Int, previouslyFocusedRect: Rect?): Boolean {
            val target = primaryFocusTarget
            if (target != null && target.visibility == View.VISIBLE && target.isFocusable) {
                if (target.requestFocus(direction, previouslyFocusedRect)) return true
            }
            return super.onRequestFocusInDescendants(direction, previouslyFocusedRect)
        }
    }

    private inner class ShelfViewHolder(private val wide: Boolean) : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = true
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    ) {
        private val root = itemView as LinearLayout
        private val moreBtn = Theme.pillButton(ctx, Copy.Action.MORE, padH = 13, padV = 5, sp = 12f)
        private val head = Theme.sectionHeader(ctx, "", m.pageH, Theme.dp(ctx, 6), moreBtn)
        private val titleTv = head.getChildAt(1) as TextView
        private val rowGrid = Theme.horizontalGrid(ctx, root).apply {
            setItemSpacing(if (wide) m.wideGapH else m.gridGapH)
            setRecycledViewPool(if (wide) widePool else posterPool)
        }
        private val rowFrame = Theme.framedHorizontalRow(
            ctx,
            rowGrid,
            rowHeightPx = if (wide) m.wideRowH else m.posterRowH,
            padTopPx = m.rowPadV,
            padBottomPx = m.rowPadV,
        )
        private val cardsAdapter = CardRowAdapter(wide)

        init {
            root.addView(head)
            rowGrid.adapter = cardsAdapter
            root.addView(rowFrame)
        }

        fun bindShelf(shelf: Shelf.RowShelf) {
            if (titleTv.text.toString() != shelf.title) titleTv.text = shelf.title
            if (moreBtn.visibility != View.VISIBLE) moreBtn.visibility = View.VISIBLE
            moreBtn.setOnClickListener { nav.openChannel(shelf.moreType) }
            cardsAdapter.setItems(shelf.items, emptyMap())
            val index = shelf.items.indexOfFirst { it.id == pendingFocus }
            if (index >= 0) rowGrid.selectedPosition = index
        }

        fun bindCollection(collection: DailyCollection) {
            titleTv.text = "片单 · " + collection.spec.title
            moreBtn.visibility = View.VISIBLE
            moreBtn.setOnClickListener { showCollection(collection) }
            cardsAdapter.setItems(collection.items, emptyMap())
            val index = collection.items.indexOfFirst { it.id == pendingFocus }
            if (index >= 0) rowGrid.selectedPosition = index
        }

        fun bindContinue(pairs: List<Pair<MediaItem, HistoryEntry>>) {
            if (titleTv.text.toString() != Copy.Home.CONTINUE) titleTv.text = Copy.Home.CONTINUE
            if (moreBtn.visibility != View.GONE) moreBtn.visibility = View.GONE
            val historyMap = pairs.associate { (it, h) -> it.id to h }
            cardsAdapter.setItems(pairs.map { it.first }, history = historyMap)
        }
    }

    private fun showCollection(collection: DailyCollection) {
        nav.openCollection(collection.spec, collection.items)
    }

    private inner class CardRowAdapter(private val wide: Boolean) : RecyclerView.Adapter<CardRowAdapter.VH>() {
        private var items: List<MediaItem> = emptyList()
        private var history: Map<String, HistoryEntry> = emptyMap()

        init {
            setHasStableIds(true)
        }

        fun setItems(newItems: List<MediaItem>, history: Map<String, HistoryEntry>) {
            if (items == newItems && this.history == history) return
            items = newItems
            this.history = history
            notifyDataSetChanged()
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getItemViewType(position: Int): Int = if (wide) 1 else 0

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(MediaCardView(ctx, viewType == 1))

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            val h = history[item.id]
            val sub = if (h != null) Rules.progressText(item, h) else null
            val pct = h?.let { Rules.progressPercent(it) }
            holder.card.bind(nav.app, item, sub, pct)
            holder.card.setOnClickListener {
                if (h != null) nav.openPlayer(item.id) else nav.openDetail(item.id)
            }
        }

        override fun onViewRecycled(holder: VH) {
            super.onViewRecycled(holder)
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }

    private inner class RankViewHolder : RecyclerView.ViewHolder(
        LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            val hm = Theme.metrics(ctx).pageH
            setPadding(hm, 0, hm, 0)
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    ) {
        private val root = itemView as LinearLayout
        private var lastBoards: List<RankBoard> = emptyList()

        fun bind(boards: List<RankBoard>) {
            if (boards == lastBoards) return
            lastBoards = boards
            root.removeAllViews()
            for (i in boards.indices) {
                val b = boards[i]
                val card = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    clipChildren = false
                    clipToPadding = false
                    setPadding(Theme.dp(ctx, 16), Theme.dp(ctx, 16), Theme.dp(ctx, 16), Theme.dp(ctx, 14))
                    background = Theme.box(Theme.INK_900, Theme.LINE, radiusDp = 16, ctx = ctx)
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i < boards.lastIndex) rightMargin = Theme.dp(ctx, 16)
                    }
                }
                val head = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    clipChildren = false
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        bottomMargin = Theme.dp(ctx, 12)
                    }
                }
                head.addView(Theme.label(ctx, b.title, sp = 16.5f, color = Theme.PAPER_100, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                head.addView(Theme.pillButton(ctx, Copy.Action.MORE, padH = 11, padV = 4, sp = 11.5f).apply {
                    setOnClickListener { nav.openChannel(b.moreType) }
                })
                card.addView(head)

                val thumbW = Theme.dp(ctx, 32)
                val thumbH = Theme.dp(ctx, 44)
                b.items.forEachIndexed { rankIdx, item ->
                    val entry = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isClickable = true
                        setPadding(Theme.dp(ctx, 12), Theme.dp(ctx, 8), Theme.dp(ctx, 12), Theme.dp(ctx, 8))
                        background = Theme.focusBox(ctx, Color.TRANSPARENT, Theme.INK_850, normalStroke = 0, radiusDp = 10)
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                            if (rankIdx < b.items.lastIndex) bottomMargin = Theme.dp(ctx, 4)
                        }
                        setOnClickListener { nav.openDetail(item.id) }
                    }
                    Theme.focusScale(entry, 1.02f)

                    val numColor = if (rankIdx < 3) Theme.AMBER_400 else Theme.PAPER_52
                    entry.addView(Theme.label(ctx, "${rankIdx + 1}", sp = 14.5f, color = numColor, bold = true).apply {
                        layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 22), ViewGroup.LayoutParams.WRAP_CONTENT)
                    })

                    val thumbBox = FrameLayout(ctx).apply {
                        layoutParams = LinearLayout.LayoutParams(thumbW, thumbH).apply {
                            rightMargin = Theme.dp(ctx, 10)
                        }
                        background = Theme.box(Theme.INK_850, Theme.LINE, radiusDp = 5, ctx = ctx)
                        clipToOutline = true
                    }
                    val thumbIv = FixedSizeImageView(ctx).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
                    nav.app.images.load(thumbIv, item.poster, thumbW * 2, thumbH * 2)
                    thumbBox.addView(thumbIv, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    entry.addView(thumbBox)

                    val textCol = LinearLayout(ctx).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                            rightMargin = Theme.dp(ctx, 8)
                        }
                    }
                    textCol.addView(Theme.label(ctx, item.title, sp = 13.5f, color = Theme.PAPER_100, bold = true, maxLines = 1))
                    Rules.rankSub(item)?.let { rSub ->
                        textCol.addView(Theme.label(ctx, rSub, sp = 11f, color = Theme.PAPER_52, maxLines = 1).apply {
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                                topMargin = Theme.dp(ctx, 2)
                            }
                        })
                    }
                    entry.addView(textCol)

                    Rules.scoreText(item)?.let { sc ->
                        entry.addView(Theme.label(ctx, sc, sp = 12.5f, color = Theme.AMBER_400, bold = true))
                    }
                    card.addView(entry)
                }
                root.addView(card)
            }
        }
    }

    companion object {
        private const val TYPE_HERO = 0
        private const val TYPE_SHELF_WIDE = 1
        private const val TYPE_SHELF_POSTER = 2
        private const val TYPE_RANK = 3
        private const val TYPE_COLLECTION_STATUS = 4
        private val PAYLOAD_UPDATE = Any()
    }
}
