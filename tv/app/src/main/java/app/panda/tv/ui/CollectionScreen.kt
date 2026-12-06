package app.panda.tv.ui

import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.data.DoubanCollection
import app.panda.tv.model.MediaItem
import kotlinx.coroutines.*

/** Dedicated, paginated collection browser; never substitutes a generic category. */
class CollectionScreen(ctx: Context, nav: Navigator, private val spec: DoubanCollection,
    initial: List<MediaItem> = emptyList()) : Screen(ctx, nav) {
    override val showTopBar = false
    override val chromeFocusKey = "collection"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val items = initial.distinctBy { it.id }.toMutableList()
    private var offset: Int? = 0
    private var loading = false
    private var destroyed = false
    private val m = Theme.metrics(ctx)
    private val root = Theme.headerFirstColumn(ctx)
    private val artworkSurface = FocusArtworkSurface(ctx, nav, root)
    override val view: View get() = artworkSurface
    private val back = Theme.pillButton(ctx, "返回", icon = TvIcon.CHEVRON_LEFT)
    private val more = Theme.pillButton(ctx, "加载更多")
    private val status = Theme.label(ctx, "", sp = 13f, color = Theme.PAPER_70)
    private val grid = Theme.verticalGrid(ctx, root).apply {
        setNumColumns(6)
        setHorizontalSpacing(m.gridGapH)
        setVerticalSpacing(m.gridGapV)
        setPadding(m.pageH, Theme.dp(ctx, 12), m.pageH, Theme.dp(ctx, 12))
    }
    private val adapter = object : RecyclerView.Adapter<CardHolder>() {
        init { setHasStableIds(true) }
        override fun getItemId(position: Int): Long = items[position].id.hashCode().toLong()
        override fun getItemCount() = items.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = CardHolder(MediaCardView(ctx, false))
        override fun onBindViewHolder(holder: CardHolder, position: Int) {
            val item = items[position]
            holder.card.bind(nav.app, item)
            holder.card.setOnClickListener { nav.openDetail(item.id) }
        }
    }
    private class CardHolder(val card: MediaCardView) : RecyclerView.ViewHolder(card)

    init {
        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(m.pageH, m.safeV, m.pageH, Theme.dp(ctx, 8))
        }
        header.addView(back)
        header.addView(Theme.label(ctx, spec.title, sp = 24f, bold = true, color = Theme.PAPER_100, maxLines = 2).apply {
            setPadding(Theme.dp(ctx, 18), 0, 0, 0)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(header)
        grid.adapter = adapter
        Theme.bindGridHeaderNavigation(grid, columns = 6, onReachEnd = { _, _ -> loadMore() }) { back }
        root.addView(grid, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        val footer = LinearLayout(ctx).apply {
            gravity = android.view.Gravity.CENTER
            setPadding(0, Theme.dp(ctx, 4), 0, Theme.dp(ctx, 12))
            addView(status)
            addView(more)
        }
        root.addView(footer)
        back.setOnClickListener { nav.back() }
        more.setOnClickListener { loadMore() }
        back.requestFocus()
        loadMore()
    }

    private fun loadMore() {
        val start = offset ?: return
        if (loading || destroyed) return
        loading = true
        status.text = "正在加载片单…"
        scope.launch {
            try {
                val page = withTimeout(30_000L) { nav.app.douban.collectionPage(spec, start) }
                ensureActive()
                if (destroyed) return@launch
                val seen = items.map { it.id }.toMutableSet()
                val added = page.items.filter { seen.add(it.id) }
                val previous = items.size
                items.addAll(added)
                if (added.isNotEmpty()) adapter.notifyItemRangeInserted(previous, added.size)
                offset = page.nextOffset
                status.text = if (offset == null) "已加载全部可用影视" else "已加载 ${items.size} 部"
                more.visibility = if (offset == null) View.GONE else View.VISIBLE
            } catch (e: TimeoutCancellationException) { status.text = "加载超时，请重试" }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { status.text = "加载失败，请重试" }
            finally { loading = false }
        }
    }

    override fun saveRoute() = super.saveRoute().apply {
        putString("id", spec.id)
        putString("title", spec.title)
        putBoolean("user", spec.userList)
    }

    override fun onDestroy() {
        destroyed = true
        scope.cancel()
    }
}
