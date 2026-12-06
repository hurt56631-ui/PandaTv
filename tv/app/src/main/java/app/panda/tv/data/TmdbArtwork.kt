package app.panda.tv.data

import android.content.Context
import android.net.Uri
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.net.PublicNetwork
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URI
import java.util.Locale

/**
 * Optional artwork only. Douban IDs, ratings, metadata, and playback are untouched.
 * Never bundle a shared API key; credentials are stored in private app preferences.
 */
class TmdbArtwork(context: Context) {
    private val prefs = context.getSharedPreferences("tmdb-artwork-settings", Context.MODE_PRIVATE)
    private val cache = context.getSharedPreferences("tmdb-artwork-cache", Context.MODE_PRIVATE)
    private val mutex = Mutex()
    @Volatile private var retryAfter = 0L

    fun key(): String = prefs.getString("key", "").orEmpty()
    fun enabled(): Boolean = prefs.getBoolean("enabled", false) && key().isNotBlank()
    fun apiBase(): String = prefs.getString("api", API).orEmpty().ifBlank { API }
    fun imageBase(): String = prefs.getString("images", IMAGES).orEmpty().ifBlank { IMAGES }

    fun configure(enabled: Boolean, key: String, api: String, images: String): Boolean {
        val k = key.trim()
        val a = base(api.ifBlank { API }) ?: return false
        val i = base(images.ifBlank { IMAGES }) ?: return false
        if (k.isNotEmpty() && !Regex("[a-fA-F0-9]{32}").matches(k)) return false
        if (enabled && k.isEmpty()) return false
        val changed = k != this.key() || a != apiBase() || i != imageBase()
        val revision = prefs.getInt("revision", 0) + 1
        prefs.edit().putString("key", k).putString("api", a).putString("images", i)
            .putBoolean("enabled", enabled).putInt("revision", revision).apply()
        if (changed) cache.edit().clear().apply()
        retryAfter = 0L
        return true
    }

    // Only accept our generated TMDB image paths, not arbitrary URLs from metadata.
    fun imageUrl(raw: String?): String? {
        val value = raw ?: return null
        for (prefix in setOf(IMAGES, imageBase())) {
            if (!value.startsWith("$prefix/")) continue
            val tail = value.removePrefix(prefix)
            if (Regex("/(?:original|w1280|w780|w500)/[A-Za-z0-9_-]+[.](?:jpg|jpeg|png|webp)").matches(tail)) {
                return value.takeIf { base(prefix) != null }
            }
        }
        return null
    }

    suspend fun backdrop(item: MediaItem): String? = backdrops(item).firstOrNull()

    suspend fun backdrops(item: MediaItem): List<String> = withContext(Dispatchers.IO) {
        if (!enabled() || item.year == null) return@withContext emptyList()
        val kind = when (item.type) {
            MediaType.MOVIE -> "movie"
            MediaType.TV -> "tv"
            else -> return@withContext emptyList()
        }
        mutex.withLock {
            if (!enabled()) return@withLock emptyList()
            val revision = prefs.getInt("revision", 0)
            val now = System.currentTimeMillis()
            val id = "gallery-v2:${item.id}:${item.year}:$kind"
            val saved = cache.getString(id, null)
            if (saved != null) {
                val at = cache.getLong("$id:at", 0L)
                val ttl = if (saved.isEmpty()) 6 * 60 * 60_000L else 30 * 24 * 60 * 60_000L
                if (now >= at && now - at < ttl) return@withLock saved.split('|')
                    .filter { it.isNotEmpty() }.mapNotNull { imageUrl("${imageBase()}/original$it") }.take(5)
            }
            if (now < retryAfter) return@withLock emptyList()
            val api = apiBase()
            val token = key()
            try {
                val names = listOfNotNull(item.title, item.originalTitle).filter { it.isNotBlank() }.distinct()
                val normalized = names.map(::titleKey).filter { it.isNotBlank() }.toSet()
                var match: Int? = null
                for (query in names) {
                    val rows = request(api, token, "search/$kind", mapOf(
                        "query" to query, "language" to "zh-CN", "include_adult" to "false",
                        (if (kind == "movie") "year" else "first_air_date_year") to item.year.toString()
                    )).optJSONArray("results") ?: continue
                    val ids = LinkedHashSet<Int>()
                    for (n in 0 until rows.length()) {
                        val row = rows.optJSONObject(n) ?: continue
                        if (row.optBoolean("adult", false)) continue
                        val date = row.optString(if (kind == "movie") "release_date" else "first_air_date")
                        if (date.take(4).toIntOrNull() != item.year) continue
                        val titles = listOf(row.optString("title"), row.optString("name"),
                            row.optString("original_title"), row.optString("original_name"))
                        if (titles.none { titleKey(it) in normalized }) continue
                        row.optInt("id").takeIf { it > 0 }?.let { ids.add(it) }
                    }
                    if (ids.size > 1) break // Never guess between same-title, same-year records.
                    if (ids.size == 1) { match = ids.first(); break }
                }
                val paths = match?.let { tmdbId ->
                    val rows = request(api, token, "$kind/$tmdbId/images", mapOf(
                        "include_image_language" to "null,zh,en"
                    )).optJSONArray("backdrops")
                    val candidates = ArrayList<Pair<String, Double>>()
                    if (rows != null) for (n in 0 until rows.length()) {
                        val row = rows.optJSONObject(n) ?: continue
                        val w = row.optInt("width")
                        val h = row.optInt("height")
                        val file = row.optString("file_path")
                        if (w < 1280 || h < 720 || w.toDouble() / h !in 1.55..2.1 ||
                            !Regex("/[A-Za-z0-9_-]+[.](?:jpg|jpeg|png|webp)").matches(file)) continue
                        val noText = row.isNull("iso_639_1") || row.optString("iso_639_1").isBlank()
                        // Prefer 1080p+ clean artwork and the community's higher-rated picks.
                        val rank = minOf(w, 1920) / 10.0 + row.optDouble("vote_average", 0.0) * 12 +
                            (if (noText) 24 else 0) - kotlin.math.abs(w.toDouble() / h - 16.0 / 9.0) * 100
                        candidates.add(file to rank)
                    }
                    candidates.sortedByDescending { it.second }.map { it.first }.distinct().take(5)
                }.orEmpty()
                if (prefs.getInt("revision", 0) != revision) return@withLock emptyList()
                // Bound preference storage. The image bytes have their own disk LRU.
                val edit = cache.edit()
                if (cache.all.size >= 512) edit.clear()
                edit.putString(id, paths.joinToString("|")).putLong("$id:at", now).apply()
                paths.mapNotNull { imageUrl("${imageBase()}/original$it") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Stop repeatedly hitting an unreachable proxy/API. Never block Douban.
                if (prefs.getInt("revision", 0) == revision) retryAfter = now + 90_000L
                emptyList()
            }
        }
    }

    private fun request(api: String, key: String, path: String, query: Map<String, String>): JSONObject {
        val url = Uri.parse("$api/$path").buildUpon().appendQueryParameter("api_key", key)
        query.forEach { (k, v) -> url.appendQueryParameter(k, v) }
        val allowed = URI(api)
        val (body, _) = PublicNetwork.getText(url.build().toString(),
            headers = mapOf("Accept" to "application/json"), connectTimeoutMs = 2200,
            readTimeoutMs = 3200, limitBytes = 2 * 1024 * 1024,
            onConnection = { connection ->
                // Do not forward credentials across origins or downgrade HTTPS.
                require(connection.url.protocol == "https" &&
                    connection.url.host.equals(allowed.host, true) &&
                    connection.url.port == allowed.port)
            })
        return JSONObject(body)
    }

    private fun titleKey(value: String): String =
        value.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun base(raw: String): String? = runCatching {
        val value = raw.trim().trimEnd('/')
        val uri = PublicNetwork.validatePublicUrl(value)
        require(uri.scheme == "https" && uri.query == null && uri.fragment == null && uri.userInfo == null)
        value
    }.getOrNull()

    companion object {
        const val API = "https://api.themoviedb.org/3"
        const val IMAGES = "https://image.tmdb.org/t/p"
    }
}
