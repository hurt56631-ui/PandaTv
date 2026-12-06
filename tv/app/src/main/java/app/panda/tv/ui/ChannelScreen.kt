package app.panda.tv.ui

import android.content.Context
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Copy
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class ChannelScreen(ctx: Context, nav: Navigator, val type: MediaType, restoredPage: ChannelPageState? = null, saved: android.os.Bundle? = null) : Screen(ctx, nav) {
    override val activeTab: String = type.wire

    private val m = Theme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val root = FrameLayout(ctx)
    private val page = Theme.headerFirstColumn(ctx).apply {
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        clipChildren = true
    }
    private val headerWrap = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Theme.surfaceTint(125))
        clipChildren = false
        clipToPadding = false
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    private val barRow = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
    }
    private val contentBox = FrameLayout(ctx).apply {
        clipChildren = true
        clipToPadding = true
    }
    private val grid = Theme.verticalGrid(ctx, contentBox).apply {
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 10))
        Theme.bindGridHeaderNavigation(this, columns = 6, onReachEnd = ::onGridEnd) { filterBtn }
    }
    private val pageFooter = PosterPageFooter(ctx, grid) { loadMore(retry = true) }

    private var query = restoredPage?.query ?: ChannelQuery(saved?.getString("sort") ?: "hot",
        saved?.getString("genre"), saved?.getString("region"), saved?.getString("year"))
    private var restorePosition = saved?.getInt("position", -1) ?: -1

    override fun saveRoute() = super.saveRoute().apply {
        putString("sort", query.sort)
        putString("genre", query.genre)
        putString("region", query.region)
        putString("year", query.year)
        putInt("position", grid.selectedPosition)
    }
    private val items = ArrayList<MediaItem>()
    private var nextCursor: String? = null
    private var loading = false
    private var initialLoaded = false
    private var destroyed = false
    private var loadJob: Job? = null
    private var focusResultsOnLoad = false

    private val sortButtons = LinkedHashMap<String, LinearLayout>()
    private lateinit var filterBtn: LinearLayout
    private lateinit var clearBtn: LinearLayout

    private var filterPanel: ChannelFilterPanel? = null
    private val gridAdapter = GridAdapter()

    private val artworkSurface = FocusArtworkSurface(ctx, nav, root)
    override val view: View get() = artworkSurface

    init {
        buildFilterBar()
        grid.adapter = gridAdapter
        contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        headerWrap.addView(barRow)
        page.addView(headerWrap)
        page.addView(contentBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        page.addView(pageFooter)
        root.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        refreshLabels()
        if (restoredPage?.loaded == true) {
            items.addAll(restoredPage.items)
            nextCursor = restoredPage.nextCursor
            initialLoaded = true
            showItems()
            if (items.isNotEmpty()) {
                grid.selectedPosition = restoredPage.selectedPosition.coerceIn(items.indices)
                restoredPage.layoutState?.let { grid.layoutManager?.onRestoreInstanceState(it) }
                restoredPage.focusPosition?.let { rememberGridFocus(grid, it) }
            }
            if (restoredPage.pageFailed) pageFooter.show(Copy.Channel.LOAD_MORE_FAILED, retryable = true)
            restoredPage.controlFocus?.let { key -> controlForKey(key)?.let { rememberControlFocus(it) } }
            android.util.Log.i("PandaTV", "[navigation] restore type=${type.wire} selected=${restoredPage.selectedPosition} focus=${restoredPage.focusPosition} control=${restoredPage.controlFocus}")
        } else reload()
    }

    fun savePageState(): ChannelPageState {
        val saved = ChannelPageState(
            query = query,
            items = items.toList(),
            nextCursor = nextCursor,
            loaded = initialLoaded,
            layoutState = grid.layoutManager?.onSaveInstanceState(),
            selectedPosition = grid.selectedPosition,
            focusPosition = rememberedGridPosition(grid),
            controlFocus = rememberedControlKey(),
            pageFailed = pageFooter.failed,
        )
        android.util.Log.i("PandaTV", "[navigation] save type=${type.wire} selected=${saved.selectedPosition} focus=${saved.focusPosition} control=${saved.controlFocus}")
        return saved
    }

    private fun rememberedControlKey(): String? {
        val target = rememberedContentTarget() ?: return null
        sortButtons.entries.firstOrNull { it.value === target }?.let { return "sort:${it.key}" }
        return when (target) {
            filterBtn -> "filter"
            clearBtn -> "clear"
            pageFooter.retry -> "page-retry"
            else -> null
        }
    }

    private fun controlForKey(key: String): View? = if (key.startsWith("sort:")) sortButtons[key.removePrefix("sort:")] else when (key) {
        "filter", "genre", "region", "year" -> filterBtn
        "clear" -> clearBtn
        "page-retry" -> pageFooter.retry
        else -> null
    }

    override fun onBackPressed(): Boolean {
        if (filterPanel?.visibility != View.VISIBLE) return false
        closeFilter()
        return true
    }

    override fun onHidden() {
        if (filterPanel?.visibility == View.VISIBLE) closeFilter(restoreFocus = false)
    }

    override fun onDestroy() {
        destroyed = true
        loadJob?.cancel()
        scope.cancel()
    }

    override fun allowsRailNavigation(): Boolean = filterPanel?.visibility != View.VISIBLE

    fun focusFilter(): Boolean = filterBtn.requestFocus()

    private fun openFilter() {
        val panel = filterPanel ?: ChannelFilterPanel(ctx, nav.app.douban.filters(type), ::applyFilters) { closeFilter() }
            .also {
                filterPanel = it
                root.addView(it, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
        page.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        page.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        panel.open(query)
    }

    private fun closeFilter(restoreFocus: Boolean = true) {
        filterPanel?.visibility = View.GONE
        page.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        page.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        if (restoreFocus) focusFilter()
    }

    private fun buildFilterBar() {
        val upToTopBar = View.OnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                nav.focusTopBar()
                true
            } else false
        }

        barRow.addView(Theme.label(ctx, Copy.Nav.of(type), sp = 20f, color = Theme.PAPER_100, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = Theme.dp(ctx, 16)
            }
        })
        filterBtn = Theme.pillButton(ctx, "筛选", padH = 16, padV = 7, sp = 13f, maxTextWidthDp = 270).apply {
            setOnKeyListener { button, code, event ->
                if (event.action == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_DOWN) {
                    grid.isShown && grid.requestFocus()
                } else upToTopBar.onKey(button, code, event)
            }
            setOnClickListener { openFilter() }
        }
        barRow.addView(filterBtn)
        barRow.addView(View(ctx).apply {
            setBackgroundColor(Theme.LINE_2)
            layoutParams = LinearLayout.LayoutParams(Theme.dp(ctx, 1), Theme.dp(ctx, 18)).apply {
                leftMargin = Theme.dp(ctx, 14)
                rightMargin = Theme.dp(ctx, 14)
            }
        })
        for ((key, label) in listOf("hot" to Copy.Channel.SORT_HOT, "new" to Copy.Channel.SORT_NEW, "score" to Copy.Channel.SORT_SCORE)) {
            val btn = Theme.pillButton(ctx, label, padH = 14, padV = 6, sp = 13f).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    rightMargin = Theme.dp(ctx, 7)
                }
                setOnKeyListener(upToTopBar)
                setOnClickListener {
                    if (query.sort != key) {
                        query = query.copy(sort = key)
                        refreshLabels()
                        reload()
                    }
                }
            }
            sortButtons[key] = btn
            barRow.addView(btn)
        }

        barRow.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        clearBtn = Theme.pillButton(ctx, Copy.Action.CLEAR_FILTERS, padH = 13, padV = 6, sp = 13f).apply {
            setOnKeyListener(upToTopBar)
            setOnClickListener { applyFilters(query.copy(genre = null, region = null, year = null)) }
        }
        barRow.addView(clearBtn)
    }

    private fun applyFilters(next: ChannelQuery) {
        closeFilter()
        if (next == query) {
            if (grid.isShown) grid.requestFocus()
            return
        }
        query = next
        refreshLabels()
        reload(focusResults = true)
    }

    private fun setBtnLabel(btn: LinearLayout, text: String, selected: Boolean) {
        val tv = (0 until btn.childCount).firstNotNullOfOrNull { btn.getChildAt(it) as? TextView } ?: return
        tv.text = text
        Theme.setPillSelected(btn, selected)
    }

    private fun refreshLabels() {
        for ((k, btn) in sortButtons) {
            val label = when (k) {
                "new" -> Copy.Channel.SORT_NEW
                "score" -> Copy.Channel.SORT_SCORE
                else -> Copy.Channel.SORT_HOT
            }
            setBtnLabel(btn, label, query.sort == k)
        }
        val values = listOfNotNull(query.genre, query.region, query.year)
        setBtnLabel(filterBtn, (listOf("筛选") + values).joinToString(" · "), values.isNotEmpty())
        clearBtn.visibility = if (values.isNotEmpty()) View.VISIBLE else View.GONE
    }

    private fun reload(focusResults: Boolean = false) {
        loadJob?.cancel()
        focusResultsOnLoad = focusResults
        loading = false
        initialLoaded = false
        pageFooter.show()
        items.clear()
        nextCursor = null
        gridAdapter.notifyDataSetChanged()
        contentBox.removeAllViews()
        contentBox.addView(posterPageLoading(ctx, grid))
        loadPage(initial = true)
    }

    private fun showItems() {
        val focusResults = focusResultsOnLoad
        focusResultsOnLoad = false
        contentBox.removeAllViews()
        if (items.isEmpty()) {
            contentBox.addView(Theme.emptyOrErrorBox(ctx, Copy.Channel.EMPTY))
        } else {
            grid.scrollToPosition(0)
            grid.selectedPosition = 0
            contentBox.addView(grid, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            gridAdapter.notifyDataSetChanged()
            if (focusResults) grid.post {
                if (grid.isShown && filterBtn.hasFocus()) grid.requestFocus()
            }
        }
    }

    private fun onGridEnd(position: Int, isNewPress: Boolean) {
        if (nextCursor == null) pageFooter.show(Copy.Channel.END)
        else pageFooter.onGridEnd(position, isNewPress) { loadMore() }
    }

    private fun loadMore(retry: Boolean = false) {
        if (destroyed || !grid.isAttachedToWindow || loading || nextCursor == null || (pageFooter.failed && !retry)) return
        loadPage(initial = false)
    }

    private fun loadPage(initial: Boolean) {
        loading = true
        if (!initial) pageFooter.show(Copy.Channel.LOADING_MORE)
        loadJob = scope.launch {
            try {
                val data = nav.app.douban
                val mediaType = type
                val requestQuery = query
                val cursor = if (initial) null else nextCursor
                val page = awaitScreenRequest(scope, timeoutMs = 30_000L) { data.channel(mediaType, requestQuery, cursor) }
                if (destroyed) return@launch
                val seen = items.map { it.id }.toHashSet()
                val added = page.items.filter { seen.add(it.id) }
                val startPos = items.size
                items.addAll(added)
                nextCursor = page.next
                loading = false
                if (initial) {
                    initialLoaded = true
                    showItems()
                } else {
                    pageFooter.show()
                    if (added.isNotEmpty()) gridAdapter.notifyItemRangeInserted(startPos, added.size)
                }
                if (restorePosition >= 0) {
                    if (restorePosition >= items.size && nextCursor != null && page.next != cursor) loadPage(initial = false)
                    else {
                        if (items.isNotEmpty()) grid.selectedPosition = restorePosition.coerceIn(items.indices)
                        restorePosition = -1
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (t: Throwable) {
                android.util.Log.w("PandaTV", "[channel] initial=$initial count=${items.size}: ${t.message}")
                loading = false
                if (!destroyed) {
                    if (initial) {
                        contentBox.removeAllViews()
                        contentBox.addView(Theme.emptyOrErrorBox(ctx, Copy.errorText(t), Copy.Action.RETRY) { reload() })
                    } else {
                        pageFooter.show(Copy.Channel.LOAD_MORE_FAILED, retryable = true)
                    }
                }
            }
        }
    }

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        init {
            setHasStableIds(true)
        }

        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(MediaCardView(ctx, wide = false))

        override fun onBindViewHolder(holder: VH, position: Int) {
            // A cached page may resume immediately on Main.immediate. Posting
            // keeps its adapter notification outside RecyclerView's bind/layout.
            if (position >= items.size - 12) grid.post {
                if (position >= items.size - 12) loadMore()
            }
            val item = items[position]
            holder.card.bind(nav.app, item)
            holder.card.setOnClickListener { nav.openDetail(item.id) }
        }

        inner class VH(val card: MediaCardView) : RecyclerView.ViewHolder(card)
    }
}
