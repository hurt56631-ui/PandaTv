package app.panda.tv.data

import app.panda.tv.model.MediaItem
import java.util.Locale

/**
 * Collection endpoint conventions and preset identifiers were independently
 * adapted from ForwardWidgets (huangxd-, Apache-2.0):
 * https://github.com/huangxd-/ForwardWidgets/blob/main/widgets/douban.js
 * No Forward widget runtime or TMDB conversion is required.
 */
data class DoubanCollection(val id: String, val title: String, val userList: Boolean) {
    val key: String get() = (if (userList) "doulist-" else "chart-") + id
    val sourceUrl: String get() = if (userList) "https://www.douban.com/doulist/$id/"
        else "https://m.douban.com/subject_collection/$id"
}
data class DailyCollection(val spec: DoubanCollection, val items: List<MediaItem>)

object DoubanCollections {
    val presets = listOf(
        DoubanCollection("movie_top250", "豆瓣 Top 250", false),
        DoubanCollection("movie_weekly_best", "一周电影口碑榜", false),
        DoubanCollection("tv_chinese_best_weekly", "华语口碑剧集榜", false),
        DoubanCollection("tv_global_best_weekly", "全球口碑剧集榜", false),
        DoubanCollection("EC7I7ZDRA", "第97届奥斯卡", false),
        DoubanCollection("1518184", "IMDb 电影 Top 250", true),
        DoubanCollection("41573512", "IMDb 剧集 Top 250", true),
        DoubanCollection("11324", "意外结局电影", true)
    )

    fun valid(id: String, userList: Boolean): Boolean =
        if (userList) Regex("[0-9]{1,16}").matches(id) else Regex("[A-Za-z0-9_]{1,64}").matches(id)

    fun parseLink(url: String, title: String): DoubanCollection? {
        val link = runCatching { java.net.URI(url.trim()) }.getOrNull() ?: return null
        if (link.scheme != "https" || link.userInfo != null ||
            link.host?.lowercase(Locale.ROOT) !in setOf("www.douban.com", "m.douban.com", "movie.douban.com")) return null
        val pieces = link.path.trim('/').split('/')
        if (pieces.size != 2 || pieces[0] !in setOf("doulist", "subject_collection")) return null
        val user = pieces[0] == "doulist"
        if (!valid(pieces[1], user)) return null
        return DoubanCollection(pieces[1], title.trim().take(100).ifBlank { "豆瓣片单" }, user)
    }

    // Only inspect the public "热门片单" section, never arbitrary links from the page.
    // HTML is used as discovery, not as an authoritative source of film metadata.
    fun parsePopular(html: String): List<DoubanCollection> {
        val marker = Regex("""<h[23]\b[^>]*>\s*热门片单\s*</h[23]>""", RegexOption.IGNORE_CASE).find(html)
            ?: return emptyList()
        val tail = html.substring(marker.range.last + 1).take(48_000)
        val section = tail.substring(0, Regex("""<h[23]\b""", RegexOption.IGNORE_CASE).find(tail)?.range?.first ?: tail.length)
        val anchors = Regex("""<a\b[^>]*\bhref\s*=\s*["']((?:https:)?//(?:www|m|movie)\.douban\.com/doulist/[0-9]{1,16}/?(?:\?[^"']*)?)["'][^>]*>(.*?)</a\s*>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        return anchors.findAll(section).mapNotNull { match ->
            val title = match.groupValues[2].replace(Regex("<[^>]+>"), "")
                .replace("&amp;", "&").replace("&quot;", "\"").replace("&#39;", "'")
                .replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " ")
                .replace(Regex("\\s+"), " ").trim()
            if (title.isBlank()) null
            else parseLink(match.groupValues[1].let { if (it.startsWith("//")) "https:$it" else it }, title)
        }.distinctBy { it.key }.take(20).toList()
    }
}
