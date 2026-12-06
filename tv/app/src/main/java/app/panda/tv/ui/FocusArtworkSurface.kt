package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.ImageView
import app.panda.tv.model.MediaItem
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/** A shared, lifecycle-bound background for every browsing grid. */
class FocusArtworkSurface(ctx: Context, private val nav: Navigator, content: View,
    private val onSelection: (MediaItem?) -> Unit = {}) : FrameLayout(ctx) {
    private val artwork = FixedSizeImageView(ctx).apply {
        scaleType = ImageView.ScaleType.CENTER_CROP
        visibility = View.INVISIBLE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val shade = View(ctx).apply {
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(Theme.surfaceTint(52), Theme.surfaceTint(86), Theme.surfaceTint(172)))
        visibility = View.INVISIBLE
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null
    private var staging: FixedSizeImageView? = null
    private var observer: ViewTreeObserver? = null
    private var selectedId: String? = null
    private var selectedCard: MediaCardView? = null
    private val listener = ViewTreeObserver.OnGlobalFocusChangeListener { _, next ->
        // Preserve the current image while the navigation overlay has focus.
        if (next != null && contains(next)) update(next)
    }

    init {
        setBackgroundColor(Theme.INK_950)
        addView(artwork, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(shade, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        content.setBackgroundColor(Color.TRANSPARENT)
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun contains(view: View): Boolean {
        var parent: View? = view
        while (parent != null) {
            if (parent === this) return true
            parent = parent.parent as? View
        }
        return false
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        observer = viewTreeObserver.also { it.addOnGlobalFocusChangeListener(listener) }
        post { if (isAttachedToWindow) findFocus()?.let { update(it) } }
    }

    override fun onDetachedFromWindow() {
        observer?.takeIf { it.isAlive }?.removeOnGlobalFocusChangeListener(listener)
        observer = null
        clear()
        super.onDetachedFromWindow()
    }

    private fun clear() {
        job?.cancel()
        job = null
        staging?.let { nav.app.images.clear(it) }
        staging = null
        selectedId = null
        selectedCard = null
        nav.app.images.clear(artwork)
        artwork.visibility = View.INVISIBLE
        shade.visibility = View.INVISIBLE
        onSelection(null)
    }

    private fun update(focus: View) {
        var v: View? = focus
        while (v != null && v !== this && v !is MediaCardView) v = v.parent as? View
        val card = v as? MediaCardView
        val item = card?.artworkItem
        if (card == null || item == null) {
            if (selectedId != null) clear()
            return
        }
        if (selectedId == item.id && selectedCard === card) return
        clear()
        selectedId = item.id
        selectedCard = card
        onSelection(item)
        job = scope.launch {
            delay(260L)
            val stage = FixedSizeImageView(context)
            staging = stage
            val width = if (TvMotion.isConstrained(context)) 1280 else 1920
            fun current() = isAttachedToWindow && card.hasFocus() && card.artworkItem?.id == item.id && selectedCard === card
            suspend fun display(url: String?): Boolean {
                if (url.isNullOrBlank() || !current()) return false
                nav.app.images.clear(stage)
                val ok = withTimeoutOrNull(12_000L) {
                    suspendCancellableCoroutine<Boolean> { c ->
                        nav.app.images.load(stage, url, width, width * 9 / 16, priority = true) { loaded ->
                            if (c.isActive) c.resume(loaded)
                        }
                    }
                } == true
                ensureActive()
                val d = stage.drawable ?: return false
                val w = d.intrinsicWidth
                val h = d.intrinsicHeight
                if (!ok || !current() || w < 1000 || h < 560 || w.toFloat() / h !in 1.5f..2.4f) return false
                artwork.setImageDrawable(d)
                artwork.alpha = 1f
                artwork.visibility = View.VISIBLE
                shade.visibility = View.VISIBLE
                return true
            }
            try {
                // First display cached metadata immediately. A portrait never becomes a background.
                display(item.backdrop)
                if (current()) {
                    val douban = nav.app.douban.landscapeGallery(item).firstOrNull()
                    if (douban != item.backdrop) display(douban)
                    if (current() && nav.app.artwork.enabled()) {
                        val tmdb = nav.app.artwork.backdrop(item)
                        if (tmdb != douban && tmdb != item.backdrop) display(tmdb)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { /* Leave the current valid frame, or neutral surface. */ }
            finally {
                nav.app.images.clear(stage)
                if (staging === stage) staging = null
            }
        }
    }

    companion object {
        fun refreshAncestor(card: MediaCardView) {
            if (!card.hasFocus()) return
            var v = card.parent as? View
            while (v != null) {
                if (v is FocusArtworkSurface) { v.update(card); return }
                v = v.parent as? View
            }
        }
    }
}
