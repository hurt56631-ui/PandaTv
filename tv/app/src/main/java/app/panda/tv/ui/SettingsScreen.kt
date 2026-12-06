package app.panda.tv.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.panda.tv.R
import app.panda.tv.data.TvRelease
import app.panda.tv.data.TvUpdates
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import app.panda.tv.model.Constants
import app.panda.tv.model.Copy
import app.panda.tv.model.Rules
import app.panda.tv.model.StateAction
import java.io.File

class SettingsScreen(ctx: Context, nav: Navigator) : Screen(ctx, nav) {
    override val chromeFocusKey = "settings"
    override val activeTab: String? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updateJob: Job? = null
    private val m = Theme.metrics(ctx)
    private val scroll = Theme.focusScrollView(ctx).apply {
        isFocusable = false
        isVerticalScrollBarEnabled = false
        clipChildren = true
        clipToPadding = false
        setBackgroundColor(Theme.INK_950)
    }
    private val outer = FrameLayout(ctx).apply {
        clipChildren = false
        clipToPadding = false
        setPadding(m.pageH, Theme.dp(ctx, 18), m.pageH, Theme.dp(ctx, 48))
    }
    private val col = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        clipChildren = false
        clipToPadding = false
        val colW = minOf(m.innerW, Theme.dp(ctx, 740))
        layoutParams = FrameLayout.LayoutParams(colW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
    }

    private lateinit var autoNextSwitch: SwitchView
    private lateinit var skipIntroSwitch: SwitchView
    private lateinit var qualityValueTv: TextView
    private lateinit var speedValueTv: TextView
    private lateinit var tvBoxValueTv: TextView
    private lateinit var cloudValueTv: TextView
    private lateinit var firstRow: LinearLayout

    override val view: View get() = scroll

    init {
        Theme.configureScrollView(ctx, scroll)
        outer.addView(col)
        scroll.addView(outer, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        buildContent()
    }

    override fun onShown() {
        syncValues()
    }

    override fun onDestroy() { scope.cancel() }

    private fun buildContent() {
        val s = nav.app.userStore.get().settings

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            clipChildren = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 14)
            }
        }
        head.addView(Theme.label(ctx, Copy.SettingsCopy.TITLE, sp = 22f, color = Theme.PAPER_100, bold = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val backBtn = Theme.pillButton(ctx, Copy.Action.BACK, icon = TvIcon.BACK, padH = 15, padV = 7, sp = 13.5f).apply {
            setOnKeyListener { _, keyCode, event ->
                if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    nav.focusTopBar()
                    true
                } else false
            }
            setOnClickListener { nav.back() }
        }
        head.addView(backBtn)
        col.addView(head)

        col.addView(sectionLabel(Copy.SettingsCopy.PLAYBACK))

        autoNextSwitch = SwitchView(ctx, s.autoNext)
        firstRow = rowShell(Copy.SettingsCopy.AUTO_NEXT, trailing = autoNextSwitch) {
            nav.saveUser({ StateAction.UpdateSettings(autoNext = !it.settings.autoNext) }) { syncValues() }
        }
        col.addView(firstRow)

        col.addView(sectionLabel("界面风格"))
        val appearances = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }
        for (style in Theme.Appearance.values()) {
            val btn = Theme.pillButton(ctx, style.label, padH = 12, padV = 12, sp = 14f)
            btn.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = Theme.dp(ctx, 8)
            }
            Theme.setPillSelected(btn, Theme.appearance == style)
            btn.setOnClickListener { Theme.selectAppearance(ctx, style) }
            appearances.addView(btn)
        }
        col.addView(appearances)


        skipIntroSwitch = SwitchView(ctx, s.skipIntro)
        col.addView(rowShell(Copy.SettingsCopy.SKIP_INTRO, trailing = skipIntroSwitch) {
            nav.saveUser({ StateAction.UpdateSettings(skipIntro = !it.settings.skipIntro) }) { syncValues() }
        })

        qualityValueTv = Theme.label(ctx, s.quality.label, sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(Copy.SettingsCopy.QUALITY, trailing = qualityValueTv) {
            nav.saveUser({
                val idx = Constants.QUALITIES.indexOf(it.settings.quality)
                StateAction.UpdateSettings(quality = Constants.QUALITIES[(idx + 1) % Constants.QUALITIES.size])
            }) { syncValues() }
        })

        speedValueTv = Theme.label(ctx, Rules.speedLabel(s.speed), sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(Copy.SettingsCopy.SPEED, trailing = speedValueTv) {
            nav.saveUser({
                val idx = Constants.SPEEDS.indexOf(it.settings.speed)
                StateAction.UpdateSettings(speed = Constants.SPEEDS[(idx + 1) % Constants.SPEEDS.size])
            }) { syncValues() }
        })

        col.addView(sectionLabel("高清海报增强"))
        val artworkStatus = Theme.label(ctx, if (nav.app.artwork.enabled()) "已启用" else "关闭", sp = 14f, color = Theme.BAMBOO_400)
        col.addView(rowShell("TMDB 高清背景（可选）", trailing = artworkStatus) {
            val settings = nav.app.artwork
            val layout = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 8), Theme.dp(ctx, 20), Theme.dp(ctx, 8))
            }
            fun field(hint: String, value: String, secret: Boolean = false): android.widget.EditText {
                val input = android.widget.EditText(ctx).apply {
                    this.hint = hint
                    setSingleLine(true)
                    inputType = if (secret) android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
                        else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
                    setText(value)
                }
                layout.addView(input)
                return input
            }
            val enabled = android.widget.CheckBox(ctx).apply {
                text = "启用高清图片增强"
                isChecked = settings.enabled()
            }
            layout.addView(enabled)
            val key = field("TMDB v3 API Key（32位）", settings.key(), true)
            val api = field("API 地址", settings.apiBase())
            val images = field("图片 CDN 地址", settings.imageBase())
            layout.addView(TextView(ctx).apply {
                text = "TMDB 提供可选高清图片，连接失败自动使用豆瓣。This product uses the TMDB API but is not endorsed or certified by TMDB. 自定义代理仅使用可信 HTTPS 服务。"
                setTextSize(12f)
            })
            val dialog = android.app.AlertDialog.Builder(ctx).setTitle("高清海报设置")
                .setView(layout).setNegativeButton("取消", null).setPositiveButton("保存", null).create()
            dialog.setOnShowListener {
                dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    if (settings.configure(enabled.isChecked, key.text.toString(), api.text.toString(), images.text.toString())) {
                        artworkStatus.text = if (settings.enabled()) "已启用" else "关闭"
                        nav.toast("已保存，返回首页生效")
                        dialog.dismiss()
                    } else key.error = "检查 API Key 和 HTTPS 地址"
                }
            }
            dialog.show()
        })

        col.addView(sectionLabel("自定义线路与网盘"))
        val cloudRoutes = SwitchView(ctx, nav.app.tvBox.cloudRoutesEnabled())
        col.addView(rowShell("允许网盘播放线路", trailing = cloudRoutes) {
            val next = !nav.app.tvBox.cloudRoutesEnabled()
            nav.app.tvBox.setCloudRoutesEnabled(next)
            cloudRoutes.setChecked(next)
        })
        val magnetRoutes = SwitchView(ctx, nav.app.tvBox.magnetRoutesEnabled())
        col.addView(rowShell("允许磁力播放线路", trailing = magnetRoutes) {
            val next = !nav.app.tvBox.magnetRoutesEnabled()
            nav.app.tvBox.setMagnetRoutesEnabled(next)
            magnetRoutes.setChecked(next)
        })
        tvBoxValueTv = Theme.label(ctx, "未配置", sp = 14f, color = Theme.BAMBOO_400, bold = true, maxLines = 1)
        col.addView(rowShell("TVBox 自定义线路 / 同 WiFi 扫码推送", trailing = tvBoxValueTv) {
            nav.openTvBoxConfig()
        })
        cloudValueTv = Theme.label(ctx, "未登录", sp = 14f, color = Theme.PAPER_70, bold = true, maxLines = 1)
        col.addView(rowShell("网盘登录管理（夸克 / UC / 阿里云盘 / 115）", trailing = cloudValueTv) {
            nav.openCloudDrives()
        })

        col.addView(sectionLabel(Copy.SettingsCopy.DATA))
        col.addView(rowShell(Copy.SettingsCopy.CLEAR_HISTORY, trailing = Theme.label(ctx, Copy.Action.CLEAR, sp = 14f, color = Theme.CINNABAR_400, bold = true), danger = true) {
            nav.confirm(Copy.Me.CLEAR_HISTORY_TITLE, Copy.Action.CLEAR, destructive = true) {
                nav.saveUser(StateAction.ClearHistory) { nav.toast(Copy.Toast.CLEARED) }
            }
        })
        col.addView(rowShell(Copy.SettingsCopy.CLEAR_SEARCHES, trailing = Theme.label(ctx, Copy.Action.CLEAR, sp = 14f, color = Theme.CINNABAR_400, bold = true), danger = true) {
            nav.confirm(Copy.SettingsCopy.CLEAR_SEARCHES_TITLE, Copy.Action.CLEAR, destructive = true) {
                nav.saveUser(StateAction.ClearSearches) { nav.toast(Copy.Toast.CLEARED) }
            }
        })

        @Suppress("DEPRECATION")
        val verName = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }
            .getOrNull()?.takeIf { it.isNotBlank() }
        col.addView(sectionLabel(Copy.SettingsCopy.ABOUT))
        val versionLabel = verName?.let { Copy.fmt(Copy.App.VERSION, "v" to it) } ?: Copy.App.NAME
        val updateLabel = Theme.label(ctx, Copy.SettingsCopy.CHECK_UPDATE, sp = 14f, color = Theme.PAPER_70, bold = true)
        col.addView(rowShell(versionLabel, trailing = updateLabel) {
            if (updateJob?.isActive != true && verName != null) {
                updateLabel.setText(R.string.update_checking)
                updateJob = scope.launch {
                    try {
                        val release = awaitScreenRequest(scope, 20_000L) { TvUpdates.latest() }
                        if (release == null) {
                            updateLabel.setText(R.string.update_no_release)
                        } else if (TvUpdates.compareVersions(release.version, verName) <= 0) {
                            updateLabel.setText(R.string.update_current)
                        } else {
                            val announcement = ctx.getString(R.string.update_available, release.version)
                            updateLabel.text = announcement
                            if (scroll.isShown) {
                                val action = if (release.asset != null) R.string.update_download else R.string.update_open_release
                                nav.confirm(announcement, ctx.getString(action)) {
                                    if (release.asset != null) downloadUpdate(release, updateLabel) else openRelease(release)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { updateLabel.setText(R.string.update_failed) }
                }
            }
        })

        firstRow.post { firstRow.requestFocus() }
    }

    private fun openRelease(release: TvRelease) {
        try { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.page))) }
        catch (_: ActivityNotFoundException) { nav.toast(ctx.getString(R.string.update_no_browser)) }
    }

    private fun downloadUpdate(release: TvRelease, label: TextView) {
        val asset = release.asset ?: return
        if (updateJob?.isActive == true) return
        label.setText(R.string.update_downloading)
        updateJob = scope.launch {
            try {
                val archive = awaitScreenRequest(scope, 300_000L) {
                    TvUpdates.download(asset, File(ctx.cacheDir, "updates"))
                }
                label.setText(R.string.update_downloaded)
                if (scroll.isShown) {
                    val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", archive)
                    ctx.startActivity(Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(uri, "application/vnd.android.package-archive")
                        clipData = ClipData.newRawUri(archive.name, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                    })
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: ActivityNotFoundException) {
                offerRelease(release, label, R.string.update_no_installer)
            } catch (_: Exception) {
                offerRelease(release, label, R.string.update_download_failed)
            }
        }
    }

    private fun offerRelease(release: TvRelease, label: TextView, message: Int) {
        label.setText(message)
        if (scroll.isShown) nav.confirm(ctx.getString(message), ctx.getString(R.string.update_open_release)) {
            openRelease(release)
        }
    }

    private fun syncValues() {
        val s = nav.app.userStore.get().settings
        autoNextSwitch.setChecked(s.autoNext)
        skipIntroSwitch.setChecked(s.skipIntro)
        qualityValueTv.text = s.quality.label
        speedValueTv.text = Rules.speedLabel(s.speed)
        val activeRoute = nav.app.tvBox.routeStore.get().activeRoute()
        tvBoxValueTv.text = activeRoute?.name ?: "扫码 / 手动添加"
        val cloudCount = nav.app.tvBox.cloudStore.all().size
        cloudValueTv.text = if (cloudCount > 0) "已登录 $cloudCount 个网盘" else "未登录"
    }

    private fun sectionLabel(title: String): TextView {
        return Theme.label(ctx, title, sp = 13.5f, color = Theme.BAMBOO_400, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = Theme.dp(ctx, 20)
                bottomMargin = Theme.dp(ctx, 10)
            }
        }
    }

    private fun rowShell(
        title: String,
        trailing: View,
        danger: Boolean = false,
        onClick: () -> Unit,
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isFocusable = true
            isFocusableInTouchMode = true
            isClickable = true
            setPadding(Theme.dp(ctx, 20), Theme.dp(ctx, 15), Theme.dp(ctx, 20), Theme.dp(ctx, 15))
            background = Theme.focusBox(
                ctx,
                normalBg = Theme.INK_900,
                focusedBg = Theme.INK_850,
                normalStroke = Theme.LINE,
                focusedStroke = if (danger) Theme.CINNABAR_400 else Theme.BAMBOO_400,
                radiusDp = 14,
            )
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = Theme.dp(ctx, 10)
            }
            Theme.focusScale(this, 1.02f)
            setOnClickListener { onClick() }
        }
        row.addView(
            Theme.label(ctx, title, sp = 15f, color = Theme.PAPER_100),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = Theme.dp(ctx, 16)
            }
        )
        row.addView(trailing)
        return row
    }
}
