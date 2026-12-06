package app.panda.tv.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem as Media3Item
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.recyclerview.widget.RecyclerView
import app.panda.tv.model.Copy
import app.panda.tv.tvbox.LiveChannel
import app.panda.tv.tvbox.ParsedLivePlaylist
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Full-screen live television player with D-pad channel zapping, multi-line failover,
 * behind-live-window recovery and a translucent channel drawer.
 */
@OptIn(UnstableApi::class)
class LivePlayerScreen(
    ctx: Context,
    nav: Navigator,
    private val startChannelId: String? = null,
    private val restored: Bundle? = null,
) : Screen(ctx, nav) {
    override val showTopBar: Boolean = false

    private val m = CinemaTheme.metrics(ctx)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val root = FrameLayout(ctx).apply {
        setBackgroundColor(Color.BLACK)
        keepScreenOn = true
    }
    private val surfaceView = SurfaceView(ctx).apply {
        isFocusable = false
        isFocusableInTouchMode = false
    }
    private val videoShutter = View(ctx).apply { setBackgroundColor(Color.BLACK) }
    private val centerSpinner = ProgressBar(ctx).apply {
        indeterminateTintList = android.content.res.ColorStateList.valueOf(CinemaTheme.BAMBOO_400)
    }
    private val topShade = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, m.safeV + CinemaTheme.dp(ctx, 4), m.pageH, CinemaTheme.dp(ctx, 20))
        background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xE00E0D0B.toInt(), Color.TRANSPARENT))
    }
    private val titleTv = CinemaTheme.label(ctx, "", sp = 21f, color = CinemaTheme.PAPER_100, bold = true, maxLines = 1)
    private val subtitleTv = CinemaTheme.label(ctx, "", sp = 13f, color = CinemaTheme.PAPER_70, maxLines = 1)
    private val channelBtn = CinemaTheme.pillButton(ctx, Copy.Live.CHANNEL_LIST, icon = TvIcon.EPISODES, padH = 14, padV = 7, sp = 13f)
    private val bottomShade = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, CinemaTheme.dp(ctx, 20), m.pageH, m.safeV + CinemaTheme.dp(ctx, 4))
        background = GradientDrawable(GradientDrawable.Orientation.BOTTOM_TOP, intArrayOf(0xEB0E0D0B.toInt(), Color.TRANSPARENT))
    }
    private val hintTv = CinemaTheme.label(ctx, Copy.Live.PLAYER_HINT, sp = 13f, color = CinemaTheme.PAPER_70, maxLines = 1)
    private val osdBox = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = View.GONE
        setPadding(CinemaTheme.dp(ctx, 20), CinemaTheme.dp(ctx, 10), CinemaTheme.dp(ctx, 20), CinemaTheme.dp(ctx, 10))
        background = CinemaTheme.box(CinemaTheme.GLASS_STRONG, CinemaTheme.LINE_2, radiusDp = 999, ctx = ctx)
    }
    private val osdIcon = TvIconView(ctx, TvIcon.PLAY, CinemaTheme.BAMBOO_400).apply {
        val size = CinemaTheme.dp(ctx, 17)
        layoutParams = LinearLayout.LayoutParams(size, size).apply { rightMargin = CinemaTheme.dp(ctx, 8) }
    }
    private val osdTv = CinemaTheme.label(ctx, sp = 15f, color = CinemaTheme.PAPER_100, bold = true, maxLines = 1)
    private val errorBox = FrameLayout(ctx).apply {
        visibility = View.GONE
        setBackgroundColor(0xE00E0D0B.toInt())
    }
    private val drawerScrim = View(ctx).apply {
        visibility = View.GONE
        setBackgroundColor(0x66000000)
        setOnClickListener { closeDrawer() }
    }
    private val drawerPanel = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        visibility = View.GONE
        setBackgroundColor(CinemaTheme.GLASS_STRONG)
        setPadding(CinemaTheme.dp(ctx, 22), m.safeV + CinemaTheme.dp(ctx, 10), CinemaTheme.dp(ctx, 18), m.safeV + CinemaTheme.dp(ctx, 10))
        layoutParams = FrameLayout.LayoutParams(CinemaTheme.dp(ctx, 510), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START)
    }
    private val drawerTitle = CinemaTheme.label(ctx, Copy.Live.CHANNEL_LIST, sp = 18f, color = CinemaTheme.PAPER_100, bold = true)
    private val drawerGroups = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(CinemaTheme.dp(ctx, 4), CinemaTheme.dp(ctx, 10), CinemaTheme.dp(ctx, 4), CinemaTheme.dp(ctx, 12))
    }
    private val drawerGroupButtons = linkedMapOf<String?, TextView>()
    private var drawerGroup: String? = null
    private var drawerChannels: List<LiveChannel> = emptyList()
    private val drawerGrid = CinemaTheme.verticalGrid(ctx).apply {
        setNumColumns(1)
        setVerticalSpacing(CinemaTheme.dp(ctx, 5))
        setPadding(0, CinemaTheme.dp(ctx, 10), CinemaTheme.dp(ctx, 4), CinemaTheme.dp(ctx, 12))
        clipToPadding = false
        clipChildren = false
    }

    private var playlist: ParsedLivePlaylist? = null
    private var channels: List<LiveChannel> = emptyList()
    private var channelIndex = -1
    private var lineIndex = 0
    private var playRequested = true
    private var destroyed = false
    private var drawerOpen = false
    private var overlayVisible = true
    private var playbackGeneration = 0L
    private var exoPlayer: ExoPlayer? = null
    private var osdJob: Job? = null
    private var idleJob: Job? = null
    private var loadJob: Job? = null
    private var lastVideoSize: VideoSize? = null

    override val view: View get() = root

    init {
        buildLayout()
        buildPlayer()
        startPlaylistLoad()
    }

    private fun startPlaylistLoad() {
        loadJob?.cancel()
        loadJob = scope.launch {
            try {
                val loaded = withContext(Dispatchers.IO) {
                    val store = nav.app.tvBox.liveStore
                    val wanted = restored?.getString("sourceId") ?: store.get().activeSourceId
                    nav.app.tvBox.loadLivePlaylist(wanted)
                }
                if (destroyed) return@launch
                if (loaded == null || loaded.channels.isEmpty()) {
                    showError(Copy.Live.SOURCE_UNAVAILABLE)
                    return@launch
                }
                playlist = loaded
                channels = loaded.channels
                errorBox.visibility = View.GONE
                val wantedChannel = startChannelId ?: restored?.getString("channelId")
                val index = channels.indexOfFirst { it.id == wantedChannel }.takeIf { it >= 0 }
                    ?: channels.indexOfFirst { it.id == nav.app.tvBox.liveStore.get().lastChannelId }.takeIf { it >= 0 }
                    ?: 0
                buildDrawer(loaded)
                playChannel(index, 0)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (!destroyed) showError(Copy.Live.SOURCE_UNAVAILABLE)
            }
        }
    }

    override fun saveRoute(): Bundle = super.saveRoute().apply {
        putString("page", "liveplayer")
        putString("channelId", currentChannel()?.id)
        putString("sourceId", nav.app.tvBox.liveStore.get().activeSourceId)
    }

    override fun onShown() {
        if (playRequested) exoPlayer?.play()
    }

    override fun onHidden() {
        exoPlayer?.pause()
    }

    override fun onDestroy() {
        destroyed = true
        playbackGeneration++
        loadJob?.cancel()
        osdJob?.cancel()
        idleJob?.cancel()
        exoPlayer?.let { player ->
            player.release()
        }
        exoPlayer = null
        scope.cancel()
    }

    override fun onBackPressed(): Boolean {
        if (drawerOpen) {
            closeDrawer()
            return true
        }
        nav.back()
        return true
    }

    override fun dispatchRemoteKey(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN) return false
        if (event.keyCode == KeyEvent.KEYCODE_MENU) {
            if (event.repeatCount == 0) toggleDrawer()
            return true
        }
        if (drawerOpen && drawerGrid.hasFocus() && event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            drawerGroupButtons[drawerGroup]?.requestFocus()
            return true
        }
        if (drawerOpen) return false
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                zap(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> {
                zap(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                switchLine(-1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                switchLine(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (errorBox.visibility == View.VISIBLE) return false
                if (event.repeatCount == 0) openDrawer()
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) setPlaying(!playRequested)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                setPlaying(true)
                return true
            }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                setPlaying(false)
                return true
            }
        }
        return false
    }

    private fun buildLayout() {
        root.addView(surfaceView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
        root.addView(videoShutter, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, or, ob ->
            if (r - l != or - ol || b - t != ob - ot) lastVideoSize?.let { adjustVideoAspect(it) }
        }
        root.addView(centerSpinner, FrameLayout.LayoutParams(CinemaTheme.dp(ctx, 46), CinemaTheme.dp(ctx, 46), Gravity.CENTER))

        osdBox.addView(osdIcon)
        osdBox.addView(osdTv)
        root.addView(osdBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = m.safeV + CinemaTheme.dp(ctx, 58)
        })

        topShade.addView(CinemaTheme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 15, padV = 7, sp = 13.5f).apply {
            isFocusable = false
            background = CinemaTheme.focusBox(ctx, CinemaTheme.GLASS_STRONG, CinemaTheme.FILL_2, CinemaTheme.LINE_2, CinemaTheme.BAMBOO_400, radiusDp = 999)
            setOnClickListener { onBackPressed() }
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = CinemaTheme.dp(ctx, 18)
            }
        })
        val heading = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        heading.addView(titleTv)
        heading.addView(subtitleTv.apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = CinemaTheme.dp(ctx, 2)
            }
        })
        topShade.addView(heading, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        channelBtn.isFocusable = false
        channelBtn.setOnClickListener { toggleDrawer() }
        topShade.addView(channelBtn)
        root.addView(topShade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))

        bottomShade.addView(hintTv)
        root.addView(bottomShade, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))

        drawerPanel.addView(drawerTitle)
        val drawerBody = LinearLayout(ctx)
        drawerBody.addView(ScrollView(ctx).apply {
            isFocusable = false
            isVerticalScrollBarEnabled = false
            addView(drawerGroups)
        }, LinearLayout.LayoutParams(CinemaTheme.dp(ctx, 140), -1).apply { rightMargin = CinemaTheme.dp(ctx, 12) })
        drawerBody.addView(drawerGrid, LinearLayout.LayoutParams(0, -1, 1f))
        drawerPanel.addView(drawerBody, LinearLayout.LayoutParams(-1, 0, 1f))
        drawerPanel.addView(CinemaTheme.label(ctx, Copy.Live.DRAWER_HINT, sp = 11f, color = CinemaTheme.PAPER_52))
        drawerGrid.setOnKeyInterceptListener { event ->
            event.action == KeyEvent.ACTION_DOWN && when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> true
                KeyEvent.KEYCODE_DPAD_UP -> drawerGrid.selectedPosition <= 0
                KeyEvent.KEYCODE_DPAD_DOWN -> drawerGrid.selectedPosition >= drawerChannels.lastIndex
                else -> false
            }
        }
        root.addView(errorBox, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(drawerScrim, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        root.addView(drawerPanel)
    }

    private fun buildPlayer() {
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(2_000, 20_000, 1_000, 2_000)
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val player = ExoPlayer.Builder(ctx, DefaultRenderersFactory(ctx).setEnableDecoderFallback(true))
            .setLoadControl(loadControl)
            .experimentalSetDynamicSchedulingEnabled(true)
            .build()
        player.setVideoSurfaceView(surfaceView)
        player.addListener(object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: VideoSize) {
                lastVideoSize = videoSize
                adjustVideoAspect(videoSize)
            }

            override fun onRenderedFirstFrame() {
                videoShutter.visibility = View.GONE
                centerSpinner.visibility = View.GONE
                showOverlay()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_BUFFERING -> centerSpinner.visibility = View.VISIBLE
                    Player.STATE_READY -> centerSpinner.visibility = View.GONE
                    else -> Unit
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) scheduleIdleHide()
            }

            override fun onPlayerError(error: PlaybackException) {
                handlePlaybackError(error)
            }
        })
        exoPlayer = player
    }

    private fun adjustVideoAspect(size: VideoSize) {
        if (size.width <= 0 || size.height <= 0) return
        val parentW = root.width
        val parentH = root.height
        if (parentW <= 0 || parentH <= 0) return
        val videoAspect = (size.width * size.pixelWidthHeightRatio) / size.height.toFloat()
        val viewAspect = parentW.toFloat() / parentH.toFloat()
        val lp = surfaceView.layoutParams as FrameLayout.LayoutParams
        if (videoAspect > viewAspect) {
            lp.width = parentW
            lp.height = (parentW / videoAspect).toInt()
        } else {
            lp.width = (parentH * videoAspect).toInt()
            lp.height = parentH
        }
        lp.gravity = Gravity.CENTER
        surfaceView.layoutParams = lp
    }

    private fun currentChannel(): LiveChannel? = channels.getOrNull(channelIndex)

    private fun playChannel(index: Int, line: Int) {
        val channel = channels.getOrNull(index) ?: return
        if (channel.lines.isEmpty()) return
        channelIndex = index
        playRequested = true
        lineIndex = line.coerceIn(0, channel.lines.size - 1)
        nav.app.tvBox.liveStore.rememberChannel(channel.id)
        titleTv.text = channel.name
        subtitleTv.text = channel.group + if (channel.lines.size > 1) " · ${channel.lines.size} ${Copy.Live.LINES}" else ""
        exoPlayer?.let(::startLine)
        if (drawerOpen) {
            drawerGrid.selectedPosition = drawerChannels.indexOfFirst { it.id == channel.id }.coerceAtLeast(0)
            drawerGrid.adapter?.notifyDataSetChanged()
        }
    }

    private fun startLine(player: ExoPlayer) {
        val channel = currentChannel() ?: return
        val line = channel.lines.getOrNull(lineIndex) ?: return
        val generation = ++playbackGeneration
        videoShutter.visibility = View.VISIBLE
        centerSpinner.visibility = View.VISIBLE
        errorBox.visibility = View.GONE

        val httpFactory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setUserAgent(line.userAgent.ifBlank { "Mozilla/5.0 (Linux; Android 11; TV) PandaTV/1.0" })
        val requestHeaders = LinkedHashMap<String, String>()
        requestHeaders.putAll(line.headers)
        if (line.referer.isNotBlank()) requestHeaders["Referer"] = line.referer
        if (requestHeaders.isNotEmpty()) httpFactory.setDefaultRequestProperties(requestHeaders)
        val source = DefaultMediaSourceFactory(httpFactory).createMediaSource(
            Media3Item.Builder()
                .setUri(line.url)
                .setMediaId("${channel.id}:$lineIndex:$generation")
                .build()
        )
        player.setMediaSource(source)
        player.prepare()
        player.playWhenReady = playRequested
        showOsd(buildString {
            append(String.format(java.util.Locale.US, "%03d", channel.number))
            append("  ")
            append(channel.name)
            if (channel.lines.size > 1) {
                append(" · ")
                append(Copy.Live.LINE)
                append(" ")
                append(lineIndex + 1)
                append("/")
                append(channel.lines.size)
            }
        })
        showOverlay()
    }

    private fun handlePlaybackError(error: PlaybackException) {
        if (destroyed) return
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            exoPlayer?.let { player ->
                player.seekToDefaultPosition()
                player.prepare()
            }
            return
        }
        val channel = currentChannel() ?: return
        if (lineIndex + 1 < channel.lines.size) {
            lineIndex += 1
            showOsd("${Copy.Live.LINE} ${lineIndex + 1}/${channel.lines.size}")
            exoPlayer?.let(::startLine)
            return
        }
        showError(Copy.Live.SOURCE_UNAVAILABLE)
    }

    private fun showError(message: String) {
        centerSpinner.visibility = View.GONE
        videoShutter.visibility = View.VISIBLE
        errorBox.removeAllViews()
        val box = CinemaTheme.emptyOrErrorBox(ctx, message, Copy.Action.RETRY, focusRetry = !drawerOpen) {
            if (channels.isEmpty()) {
                errorBox.visibility = View.GONE
                startPlaylistLoad()
            } else {
                lineIndex = 0
                errorBox.visibility = View.GONE
                exoPlayer?.let(::startLine)
            }
        }
        box.addView(CinemaTheme.label(ctx, Copy.Live.ERROR_HINT, sp = 13f, color = CinemaTheme.PAPER_70, maxLines = 2).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = CinemaTheme.dp(ctx, 12)
            }
        })
        errorBox.addView(box)
        errorBox.visibility = View.VISIBLE
    }

    private fun setPlaying(value: Boolean) {
        val player = exoPlayer ?: return
        playRequested = value
        if (playRequested) player.play() else player.pause()
        showOsd(if (playRequested) Copy.Player.PLAY else Copy.Player.PAUSE)
    }

    private fun zap(delta: Int) {
        if (channels.isEmpty()) return
        val next = Math.floorMod(channelIndex + delta, channels.size)
        playChannel(next, 0)
        showOverlay()
    }

    private fun switchLine(delta: Int) {
        val channel = currentChannel() ?: return
        if (channel.lines.size <= 1) return
        lineIndex = Math.floorMod(lineIndex + delta, channel.lines.size)
        exoPlayer?.let(::startLine)
    }

    private fun buildDrawer(loaded: ParsedLivePlaylist) {
        drawerGroups.removeAllViews()
        drawerGroupButtons.clear()
        for (name in listOf<String?>(null) + loaded.groups.filter { it.channels.isNotEmpty() }.map { it.name }) {
            val button = CinemaTheme.navPill(ctx, name ?: Copy.Live.ALL_GROUPS).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                maxLines = 1
                setOnFocusChangeListener { _, focused -> if (focused) filterDrawer(name) }
                setOnClickListener { filterDrawer(name); drawerGrid.requestFocus() }
                setOnKeyListener { _, key, event ->
                    event.action == KeyEvent.ACTION_DOWN && when (key) {
                        KeyEvent.KEYCODE_DPAD_RIGHT -> { drawerGrid.requestFocus(); true }
                        KeyEvent.KEYCODE_DPAD_LEFT -> true
                        KeyEvent.KEYCODE_DPAD_UP -> name == null
                        else -> false
                    }
                }
            }
            drawerGroupButtons[name] = button
            drawerGroups.addView(button, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = CinemaTheme.dp(ctx, 5) })
        }
        filterDrawer(null)
    }

    private fun filterDrawer(group: String?) {
        drawerGroup = group
        drawerGroupButtons.forEach { (name, button) -> button.isSelected = group == name }
        drawerChannels = if (group == null) channels else channels.filter { it.group == group }
        drawerGrid.adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun getItemCount(): Int = drawerChannels.size
            override fun getItemId(position: Int): Long = drawerChannels[position].id.hashCode().toLong()
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder =
                object : RecyclerView.ViewHolder(drawerRow()) {}
            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val channel = drawerChannels[position]
                val row = holder.itemView as TextView
                row.text = "${String.format(java.util.Locale.US, "%03d", channel.number)}  ${channel.name}"
                row.isSelected = channel.id == currentChannel()?.id
                row.setOnClickListener {
                    closeDrawer()
                    playChannel(channels.indexOfFirst { it.id == channel.id }, 0)
                }
            }
        }
        drawerGrid.selectedPosition = drawerChannels.indexOfFirst { it.id == currentChannel()?.id }.coerceAtLeast(0)
    }

    private fun drawerRow(): TextView = TextView(ctx).apply {
        CinemaTheme.applyTypeface(this)
        setTextSize(TypedValue.COMPLEX_UNIT_PX, 14f * CinemaTheme.unit(ctx))
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        isFocusable = true
        isFocusableInTouchMode = true
        isClickable = true
        setPadding(CinemaTheme.dp(ctx, 14), CinemaTheme.dp(ctx, 11), CinemaTheme.dp(ctx, 14), CinemaTheme.dp(ctx, 11))
        background = CinemaTheme.focusBox(ctx, CinemaTheme.INK_900, CinemaTheme.FILL_2, CinemaTheme.LINE, CinemaTheme.BAMBOO_400, radiusDp = 10)
        setTextColor(
            android.content.res.ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf(android.R.attr.state_selected), intArrayOf()),
                intArrayOf(CinemaTheme.PAPER_50, CinemaTheme.BAMBOO_400, CinemaTheme.PAPER_100),
            )
        )
        layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun toggleDrawer() {
        if (drawerOpen) closeDrawer() else openDrawer()
    }

    private fun openDrawer() {
        if (playlist == null) return
        drawerOpen = true
        errorBox.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        drawerTitle.text = Copy.Live.CHANNEL_LIST
        filterDrawer(currentChannel()?.group?.takeIf { drawerGroupButtons.containsKey(it) })
        drawerScrim.visibility = View.VISIBLE
        drawerPanel.visibility = View.VISIBLE
        drawerPanel.animate().cancel()
        val motion = TvMotion.enabled(ctx)
        drawerPanel.alpha = if (motion) 0.9f else 1f
        drawerPanel.translationX = if (motion) -CinemaTheme.dp(ctx, 18).toFloat() else 0f
        if (motion) drawerPanel.animate().alpha(1f).translationX(0f).setDuration(120L).setInterpolator(CinemaTheme.decelerate).start()
        drawerGrid.requestFocus()
    }

    private fun closeDrawer() {
        if (!drawerOpen) return
        drawerOpen = false
        drawerScrim.visibility = View.GONE
        drawerPanel.visibility = View.GONE
        drawerPanel.alpha = 1f
        drawerPanel.translationX = 0f
        errorBox.descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        if (errorBox.visibility == View.VISIBLE) errorBox.requestFocus()
        setOverlayVisible(true)
    }

    private fun showOverlay() {
        if (drawerOpen) return
        setOverlayVisible(true)
    }

    private fun setOverlayVisible(value: Boolean) {
        overlayVisible = value
        val vis = if (value) View.VISIBLE else View.GONE
        topShade.visibility = vis
        bottomShade.visibility = vis
        if (value) {
            CinemaTheme.reveal(topShade, -CinemaTheme.dp(ctx, 4))
            CinemaTheme.reveal(bottomShade, CinemaTheme.dp(ctx, 4))
            scheduleIdleHide()
        } else {
            idleJob?.cancel()
        }
    }

    private fun scheduleIdleHide() {
        idleJob?.cancel()
        idleJob = scope.launch {
            delay(4_500L)
            if (!destroyed && overlayVisible && !drawerOpen && errorBox.visibility != View.VISIBLE &&
                playRequested && exoPlayer?.playbackState != Player.STATE_IDLE
            ) {
                setOverlayVisible(false)
            }
        }
    }

    private fun showOsd(text: String) {
        if (destroyed) return
        osdTv.text = text
        osdBox.visibility = View.VISIBLE
        osdJob?.cancel()
        osdJob = scope.launch {
            delay(2_200L)
            if (!destroyed) osdBox.visibility = View.GONE
        }
    }
}
