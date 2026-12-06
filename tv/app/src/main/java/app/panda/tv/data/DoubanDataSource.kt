package app.panda.tv.data

import app.panda.tv.model.Base64Codec
import app.panda.tv.model.ChannelFilters
import app.panda.tv.model.ChannelQuery
import app.panda.tv.model.Copy
import app.panda.tv.model.Credit
import app.panda.tv.model.HomeFeed
import app.panda.tv.model.Json
import app.panda.tv.model.MediaItem
import app.panda.tv.model.MediaType
import app.panda.tv.model.Page
import app.panda.tv.model.PersonInfo
import app.panda.tv.model.RankBoard
import app.panda.tv.model.Shelf
import app.panda.tv.playback.WorkHints
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import app.panda.tv.net.PublicNetwork
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.URLEncoder
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

class PartialPage(val rows: Int, val total: Int, val response: Map<String, Any?>) :
    RuntimeException("Listing incomplete: $rows of $total titles")

data class LibraryFailure(val id: String, val code: DataErrorCode)
data class LibraryPage(val items: List<MediaItem>, val next: String?, val failures: List<LibraryFailure>, val pending: List<String>)

class DoubanDataSource(
    private val cacheDir: File? = null,
    fetcher: MetadataFetcher? = null,
    private val partialWaitMs: Long = 800L,
    private val homeRetryMs: List<Long> = listOf(2000L, 6000L),
    private val titleIndex: (() -> TitleSearchIndex)? = null,
    private val onSearchDiagnostic: (String) -> Unit = {},
    private val onWarning: (DataWarning) -> Unit = {},
) {
    private val http = DoubanHttp(fetcher = fetcher)
    private val fallbackHttp = DoubanHttp(fetcher = fetcher, intervalMs = 1000L, burst = 1, maxConcurrent = 2, maxEntries = 64, maxBytes = 2 * 1024 * 1024)
    private val store = MetadataStore(cacheDir, ::warn)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val warnings = ArrayList<DataWarning>()
    private val flights = HashMap<String, CompletableDeferred<MediaItem>>()
    private val searchTitles by lazy { titleIndex?.invoke() }
    @Volatile private var searchFallbackFailure: SearchFallbackFailure? = null

    private data class SearchFallbackFailure(val until: Long, val error: DataError)

    @Volatile
    private var homeState: CachedHome? = null
    @Volatile
    private var homeLoaded = false
    @Volatile
    private var homeInFlight = false
    @Volatile
    private var channelsLoaded = false
    private val channelCache = LinkedHashMap<String, CachedChannel>()

    private data class CachedHome(val at: Long, val lists: Map<String, List<MediaItem>>)
    private val collectionMutex = Mutex()
    private var collectionState: CollectionSnapshot? = null
    private var collectionLoaded = false
    private var collectionRetryAt = 0L
    private data class CollectionSnapshot(val day: String, val rows: List<DailyCollection>)
    private data class CachedChannel(val at: Long, val items: List<MediaItem>)

    private data class Cursor(
        val fingerprint: String,
        val offsets: MutableList<Int>,
        val done: MutableList<Boolean>,
    )

    fun getWarnings(): List<DataWarning> = synchronized(lock) { warnings.toList() }

    fun workHints(id: String): WorkHints {
        val rawId = Normalize.subjectId(id)
        val rec = store.get("db-$rawId")
        return WorkHints(
            single = rec?.kind == "movie",
            aliases = rec?.aliases,
            totalEpisodes = rec?.totalEpisodes,
        )
    }

    suspend fun flush() {
        store.flush()
    }

    private fun warn(w: DataWarning) {
        synchronized(lock) {
            if (warnings.size >= 50) warnings.removeAt(0)
            warnings.add(w)
        }
        onWarning(w)
    }

    private fun diagnostic(op: String, t: Throwable) {
        val code = if (t is DataError) t.code.name else "UPSTREAM"
        val msg = if (t is DataError) t.message ?: "Upstream error" else "Optional metadata unavailable"
        warn(DataWarning(code, op, msg, System.currentTimeMillis()))
    }

    private fun endpoint(path: String, params: Map<String, String> = emptyMap()): String {
        if (params.isEmpty()) return "$BASE/$path"
        val query = params.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }
        return "$BASE/$path?$query"
    }

    private suspend fun page(
        path: String,
        params: Map<String, String>,
        start: Int,
        count: Int,
        field: String,
    ): Map<String, Any?> {
        val merged = LinkedHashMap<String, String>().apply {
            put("start", start.toString())
            put("count", count.toString())
            putAll(params)
        }
        return http.json(endpoint(path, merged), LIST_TTL, { value ->
            val rows = Normalize.requiredArray(value, field)
            val response = Json.row(value)
            val total = Json.positiveInt(response["total"]) ?: 0
            if (rows.size < min(count, total - start)) {
                throw PartialPage(rows.size, total, response)
            }
            response
        }, patient = true)
    }

    private suspend fun listing(
        path: String,
        params: Map<String, String>,
        start: Int,
        field: String = "items",
    ): Map<String, Any?> {
        suspend fun read(offset: Int, level: Int): Map<String, Any?> {
            val size = READ_SIZES[level]
            val firstPartial: PartialPage = try {
                return page(path, params, offset, size, field)
            } catch (e: PartialPage) {
                e
            }
            val expected = min(size, maxOf(0, firstPartial.total - offset))
            // Warm Douban listings regularly omit 1-7 server-filtered/chart cards (e.g. 25-29 of 30);
            // accept near-complete pages immediately without wasting a second request.
            if (firstPartial.rows >= PAGE_TARGET && firstPartial.rows >= kotlin.math.ceil(expected * 0.75).toInt()) {
                return firstPartial.response
            }
            // On sub-slices (level > 0), accept any non-empty result directly instead of cascading retries.
            if (level > 0) {
                if (firstPartial.rows > 0) return firstPartial.response
                throw DataError(DataErrorCode.TIMEOUT, firstPartial.message ?: "Listing incomplete", retryable = true)
            }
            var best = firstPartial
            if (partialWaitMs > 0L) delay(partialWaitMs)
            try {
                return page(path, params, offset, size, field)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: PartialPage) {
                if (e.rows >= best.rows) best = e
            } catch (e: Throwable) {
                if (best.rows > 0) return best.response
                throw e
            }
            if (best.rows >= min(expected, PAGE_TARGET) || best.rows >= kotlin.math.ceil(expected * 0.5).toInt()) {
                return best.response
            }
            val nextLevel = level + 1
            if (nextLevel >= READ_SIZES.size) {
                if (best.rows > 0) return best.response
                throw DataError(DataErrorCode.TIMEOUT, best.message ?: "Listing incomplete", retryable = true)
            }
            val smaller = READ_SIZES[nextLevel]
            val offsets = ArrayList<Int>()
            var at = offset
            val limit = min(offset + size, best.total)
            while (at < limit) {
                offsets.add(at)
                at += smaller
            }
            val settled = supervisorScope {
                offsets.map { o ->
                    async {
                        try {
                            Result.success(read(o, nextLevel))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Throwable) {
                            Result.failure<Map<String, Any?>>(e)
                        }
                    }
                }.map { it.await() }
            }
            val parts = settled.mapNotNull { it.getOrNull() }
            val combinedRows = parts.flatMap { Normalize.requiredArray(it, field) }
            if (combinedRows.size > best.rows && parts.isNotEmpty()) {
                val out = LinkedHashMap(parts.first())
                out["count"] = size
                out[field] = combinedRows
                return out
            }
            if (best.rows > 0) return best.response
            val firstError = settled.firstOrNull { it.isFailure }?.exceptionOrNull()
            if (firstError is DataError) throw firstError
            throw DataError(DataErrorCode.TIMEOUT, best.message ?: "Listing incomplete", retryable = true)
        }
        return read(start, 0)
    }

    private suspend fun enrichHeroBackdrops(items: List<MediaItem>, count: Int, fallbackKind: String): List<MediaItem> = coroutineScope {
        items.mapIndexed { index, item ->
            async(Dispatchers.IO) {
                if (index >= count) return@async item
                try {
                    val rawId = Normalize.subjectId(item.id)
                    val kind = store.get(item.id)?.kind ?: fallbackKind
                    val photos = http.json(endpoint("$kind/$rawId/photos", mapOf("count" to "8")), DETAIL_TTL, {
                        Normalize.requiredArray(it, "photos")
                        it
                    })
                    val backdrop = Normalize.landscapePhotos(photos).firstOrNull() ?: return@async item
                    val updated = item.copy(backdrop = backdrop)
                    store.get(item.id)?.let { existing ->
                        store.set(listOf(Normalized(existing.item.copy(backdrop = backdrop), existing.kind, existing.totalEpisodes, existing.tags, existing.aliases)))
                    }
                    updated
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    item
                }
            }
        }.map { it.await() }
    }

    private fun keep(values: List<Normalized>): List<MediaItem> {
        store.set(values)
        return values.mapNotNull { store.get(it.item.id)?.item }
    }

    suspend fun home(onUpdate: ((HomeFeed) -> Unit)? = null): HomeFeed {
        ensureHomeLoaded()
        val known = homeState
        if (known != null) {
            if (System.currentTimeMillis() - known.at >= LIST_TTL) {
                refreshHomeInBackground(known.lists, onUpdate)
            }
            return buildFeed(known.lists, known.lists["movies"] ?: emptyList())
        }
        return loadFreshHome(onUpdate)
    }

    private fun refreshHomeInBackground(saved: Map<String, List<MediaItem>>, onUpdate: ((HomeFeed) -> Unit)?) {
        synchronized(lock) {
            if (homeInFlight) return
            homeInFlight = true
        }
        scope.launch {
            try {
                val results = fetchAllHomeLists(saved = true)
                if (results.errors.isNotEmpty()) {
                    warn(DataWarning("CACHED", "home", "Showing saved shelves whose refresh failed", System.currentTimeMillis()))
                }
                val refreshed = saved + results.lists.filterKeys { it !in results.errors }
                val at = if (results.errors.isEmpty()) System.currentTimeMillis() else homeState?.at ?: 0L
                val updated = CachedHome(at, refreshed)
                homeState = updated
                if (results.errors.isEmpty() || refreshed != saved) saveHome(updated)
                if (refreshed != saved) onUpdate?.invoke(buildFeed(refreshed, refreshed["movies"].orEmpty()))
            } finally {
                synchronized(lock) { homeInFlight = false }
            }
        }
    }

    private suspend fun loadFreshHome(onUpdate: ((HomeFeed) -> Unit)?): HomeFeed {
        val result = fetchAllHomeLists(saved = false, onUpdate = onUpdate)
        if (result.lists.values.all { it.isEmpty() } && result.errors.isNotEmpty()) {
            throw result.errors.values.first()
        }
        if (result.lists.values.any { it.isNotEmpty() }) {
            // Partial cold-start results are useful offline too. Mark them stale so
            // the next online visit retries missing shelves rather than treating them as fresh.
            val snapshot = CachedHome(if (result.errors.isEmpty()) System.currentTimeMillis() else 1L, result.lists)
            homeState = snapshot
            saveHome(snapshot)
        }
        result.errors.forEach { (name, error) -> diagnostic("home:$name", error) }
        return buildFeed(result.lists, result.lists["movies"].orEmpty())
    }

    private data class AllListsResult(
        val lists: Map<String, List<MediaItem>>,
        val errors: Map<String, Throwable>,
    )

    private suspend fun fetchAllHomeLists(
        saved: Boolean,
        onUpdate: ((HomeFeed) -> Unit)? = null,
    ): AllListsResult = coroutineScope {
        val tasks = mapOf<String, suspend () -> List<MediaItem>>(
            "tv" to { channel(MediaType.TV, ChannelQuery(sort = "hot")).items.take(14) },
            "movies" to { chartItems("movie_latest", 20).take(14) },
            "tvRank" to { chartItems("tv_hot").take(5) },
            "movieRank" to { chartItems("movie_real_time_hotest", 14).take(14) },
            "animeRank" to { chartItems("tv_animation").take(5) },
            "variety" to { channel(MediaType.VARIETY, ChannelQuery(sort = "hot")).items.take(14) },
            "anime" to { channel(MediaType.ANIME, ChannelQuery(sort = "hot")).items.take(14) },
            "doc" to { channel(MediaType.DOC, ChannelQuery(sort = "hot")).items.take(14) },
        )
        val replies = Channel<Pair<String, Result<List<MediaItem>>>>(tasks.size)
        for ((name, read) in tasks) launch(Dispatchers.IO) {
            val result = try {
                val pauses = if (saved || name == "tv" || name == "movies") emptyList() else homeRetryMs
                var attempt = 0
                var rows: List<MediaItem>
                while (true) {
                    try {
                        rows = read()
                        break
                    } catch (e: DataError) {
                        if (!e.retryable || attempt >= pauses.size) throw e
                        delay(pauses[attempt++])
                    }
                }
                Result.success(rows)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { Result.failure(error) }
            replies.send(name to result)
        }
        val lists = LinkedHashMap<String, List<MediaItem>>()
        val errors = LinkedHashMap<String, Throwable>()
        val heroBackdropJobs = LinkedHashMap<String, Deferred<List<MediaItem>>>()
        repeat(tasks.size) {
            val (name, result) = replies.receive()
            val rows = result.getOrElse { error -> errors[name] = error; emptyList() }
            lists[name] = rows
            if (rows.isNotEmpty() && name == "movieRank") {
                heroBackdropJobs[name] = async(Dispatchers.IO) {
                    enrichHeroBackdrops(rows, 10, "movie")
                }
            }
            // Publish on the caller's context in receive order. The final return contains all replies.
            if (onUpdate != null && ("tv" in lists && "movies" in lists) && lists.values.any { it.isNotEmpty() }) {
                onUpdate(buildFeed(lists, lists["movies"].orEmpty()))
            }
        }
        for ((name, job) in heroBackdropJobs) {
            val enriched = job.await()
            if (enriched != lists[name]) {
                lists[name] = enriched
                if (onUpdate != null && lists.values.any { it.isNotEmpty() }) {
                    onUpdate(buildFeed(lists, lists["movies"].orEmpty()))
                }
            }
        }
        AllListsResult(lists, errors)
    }

    private fun buildFeed(lists: Map<String, List<MediaItem>>, heroMovies: List<MediaItem>): HomeFeed {
        val tv = lists["tv"] ?: emptyList()
        val movies = lists["movies"] ?: emptyList()
        // Stable for the entire local day and across partial Home updates.
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date())
        val hero = lists["movieRank"].orEmpty()
            .filter { it.poster != null || it.backdrop != null }.distinctBy { it.id }
            .take(10).shuffled(kotlin.random.Random(day.hashCode()))
        val boards = listOf(
            RankBoard(Copy.Data.RANK_TV, MediaType.TV, lists["tvRank"] ?: emptyList()),
            RankBoard(Copy.Data.RANK_MOVIE, MediaType.MOVIE, lists["movieRank"].orEmpty().take(5)),
            RankBoard(Copy.Data.RANK_ANIME, MediaType.ANIME, lists["animeRank"] ?: emptyList()),
        ).filter { it.items.isNotEmpty() }

        val shelves = ArrayList<Shelf>()
        shelves.add(Shelf.ContinueShelf())
        val hotMovies = lists["movieRank"].orEmpty()
        if (hotMovies.isNotEmpty()) shelves.add(Shelf.RowShelf("hot-movies", "wide", "热门电影", MediaType.MOVIE, hotMovies))
        if (tv.isNotEmpty()) shelves.add(Shelf.RowShelf("hot-tv", "wide", Copy.Data.HOME_HOT_TV, MediaType.TV, tv))
        if (boards.isNotEmpty()) shelves.add(Shelf.RankShelf("rank", boards))
        if (movies.isNotEmpty()) shelves.add(Shelf.RowShelf("new-movie", "wide", Copy.Data.HOME_NEW_MOVIE, MediaType.MOVIE, movies))
        val variety = lists["variety"] ?: emptyList()
        if (variety.isNotEmpty()) shelves.add(Shelf.RowShelf("variety", "wide", Copy.Nav.VARIETY, MediaType.VARIETY, variety))
        val anime = lists["anime"] ?: emptyList()
        if (anime.isNotEmpty()) shelves.add(Shelf.RowShelf("anime", "wide", Copy.Nav.ANIME, MediaType.ANIME, anime))
        val doc = lists["doc"] ?: emptyList()
        if (doc.isNotEmpty()) shelves.add(Shelf.RowShelf("doc", "wide", Copy.Nav.DOC, MediaType.DOC, doc))
        return HomeFeed(hero, shelves)
    }

    private suspend fun saveHome(cached: CachedHome) {
        val dir = cacheDir ?: return
        store.flush()
        withContext(Dispatchers.IO) {
            try {
                val listsObj = linkedMapOf<String, Any?>()
                for (name in HOME_LISTS) {
                    listsObj[name] = (cached.lists[name] ?: emptyList()).map { it.id }
                }
                val body = Json.stringify(
                    linkedMapOf(
                        "version" to 1,
                        "at" to cached.at,
                        "lists" to listsObj,
                    )
                )
                dir.mkdirs()
                val path = File(dir, HOME_FILE)
                val tmp = File(dir, "$HOME_FILE.${UUID.randomUUID()}.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(path)) {
                    path.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                warn(DataWarning("STORAGE", "home:save", "Home feed could not be saved", System.currentTimeMillis()))
            }
        }
    }

    private fun ensureHomeLoaded() {
        if (homeLoaded) return
        synchronized(lock) {
            if (homeLoaded) return
            homeLoaded = true
            val dir = cacheDir ?: return
            val file = File(dir, HOME_FILE)
            if (!file.exists()) return
            try {
                val saved = Json.parseObject(file.readText(Charsets.UTF_8))
                val at = (saved["at"] as? Number)?.toLong()?.takeIf { it > 0L } ?: return
                if ((saved["version"] as? Number)?.toInt() != 1) return
                store.ensureLoaded()
                val rawLists = Json.row(saved["lists"])
                val lists = LinkedHashMap<String, List<MediaItem>>()
                for (name in HOME_LISTS) {
                    val ids = Json.list(rawLists[name]).mapNotNull { it as? String }.take(14)
                    val items = ids.mapNotNull { store.get(it)?.item }
                    if (ids.isNotEmpty() && (items.isEmpty() || items.size * 2 < ids.size)) return
                    lists[name] = items
                }
                if (lists.values.all { it.isEmpty() }) return
                val now = System.currentTimeMillis()
                homeState = CachedHome(if (at > now) 0L else at, lists)
            } catch (_: Exception) {
            }
        }
    }

    private suspend fun chartItems(collection: String, count: Int = 10): List<MediaItem> {
        val values = http.json(
            endpoint("subject_collection/$collection/items", mapOf("start" to "0", "count" to count.toString())),
            LIST_TTL,
            { Normalize.requiredArray(it, "subject_collection_items") },
        )
        return keep(values.mapNotNull { Normalize.normalize(it) })
    }

    /** Optional shelves have a separate cache and never delay normal Home loading. */
    suspend fun dailyCollections(force: Boolean = false, onCached: ((List<DailyCollection>) -> Unit)? = null): List<DailyCollection> =
        withContext(Dispatchers.IO) {
            collectionMutex.withLock {
                if (!collectionLoaded) {
                    collectionState = readCollectionSnapshot()
                    collectionLoaded = true
                }
                val now = System.currentTimeMillis()
                val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.ROOT).format(java.util.Date(now))
                val old = collectionState
                if (!force && old != null && old.day == day && old.rows.size >= 6) return@withLock old.rows
                if (old != null) onCached?.invoke(old.rows)
                if (!force && now < collectionRetryAt) return@withLock old?.rows.orEmpty()
                // Set retry time after the attempt settles, not on entry. Leaving Home
                // while loading must not prevent its next visit from loading collections.
                val popular = try {
                    val (html, finalUrl) = PublicNetwork.getText("https://movie.douban.com/",
                        headers = mapOf("User-Agent" to PublicNetwork.USER_AGENT, "Accept" to "text/html"),
                        connectTimeoutMs = 2500, readTimeoutMs = 3500, limitBytes = 1024 * 1024,
                        onConnection = { conn ->
                            require(conn.url.protocol == "https" && conn.url.host == "movie.douban.com")
                        })
                    if (java.net.URI(finalUrl).host == "movie.douban.com") DoubanCollections.parsePopular(html)
                    else emptyList()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) { emptyList() }
                val random = kotlin.random.Random(day.hashCode())
                val choices = (popular.shuffled(random).take(6) + DoubanCollections.presets.shuffled(random))
                    .distinctBy { it.key }.take(14)
                val rows = ArrayList<DailyCollection>()
                // Publish settled pairs as they arrive. Keep at most two list calls in flight.
                for (batch in choices.chunked(2)) {
                    if (rows.size >= 8) break
                    currentCoroutineContext().ensureActive()
                    val loaded = supervisorScope {
                        batch.map { spec ->
                            async {
                                try {
                                    val page = withTimeoutOrNull(15_000L) { collectionPage(spec, 0) }
                                    page?.items?.takeIf { it.size >= 3 }?.let { DailyCollection(spec, it) }
                                } catch (cancelled: CancellationException) { throw cancelled }
                                catch (e: Exception) { diagnostic("collection:" + spec.key, e); null }
                            }
                        }.mapNotNull { it.await() }
                    }
                    rows.addAll(loaded)
                    if (loaded.isNotEmpty()) {
                        val partial = (rows + old?.rows.orEmpty()).distinctBy { it.spec.key }.take(8)
                        onCached?.invoke(partial)
                        // Keep a usable partial snapshot even if the user navigates away.
                        collectionState = CollectionSnapshot("", partial)
                    }
                }
                collectionRetryAt = System.currentTimeMillis() + 10 * 60_000L
                if (rows.isEmpty()) return@withLock old?.rows.orEmpty()
                val complete = (rows + old?.rows.orEmpty()).distinctBy { it.spec.key }.take(8)
                val snapshot = CollectionSnapshot(if (rows.size >= 6) day else "", complete)
                collectionState = snapshot
                saveCollectionSnapshot(snapshot)
                complete
            }
        }

    data class CollectionPage(val items: List<MediaItem>, val nextOffset: Int?)

    suspend fun collectionPage(spec: DoubanCollection, offset: Int): CollectionPage {
        require(DoubanCollections.valid(spec.id, spec.userList) && offset in 0..10000)
        val size = 12
        val params = linkedMapOf("start" to offset.toString(), "count" to size.toString(),
            "items_only" to "1", "for_mobile" to "1", "updated_at" to "", "type_tag" to "")
        if (spec.id == "EC7I7ZDRA" && !spec.userList) params["type"] = "rank"
        val path = if (spec.userList) "doulist/${spec.id}/items" else "subject_collection/${spec.id}/items"
        val field = if (spec.userList) "items" else "subject_collection_items"
        val response = http.json(endpoint(path, params), DETAIL_TTL, {
            Normalize.requiredArray(it, field)
            Json.row(it)
        })
        val raw = Normalize.requiredArray(response, field)
        val order = ArrayList<String>()
        val normalized = ArrayList<Normalized>()
        for (value in raw) {
            val row = Json.row(value)
            val target = Json.row(row["target"])
            // A user doulist can contain non-film entries (books, reviews, etc.).
            val kind = Json.text(target["type"]) ?: Json.text(row["target_type"]) ?: Json.text(row["type"])
            if (spec.userList && kind != "movie" && kind != "tv") continue
            val fallback = if (kind == "tv") "tv" else "movie"
            if (spec.userList) {
                // Doulist row.id identifies the list entry, not the movie. Never use it as a subject ID.
                val targetId = row["target_id"]?.toString()?.takeIf { Regex("[0-9]{1,16}").matches(it) }
                val norm = if (target.isNotEmpty()) Normalize.normalize(target, fallback) else null
                if (norm != null && (targetId == null || norm.item.id == "db-$targetId")) {
                    normalized.add(norm)
                    order.add(norm.item.id)
                } else if (target.isEmpty() && targetId != null) {
                    order.add("db-$targetId")
                }
            } else {
                val norm = Normalize.normalize(row, fallback) ?: continue
                normalized.add(norm)
                order.add(norm.item.id)
            }
        }
        keep(normalized)
        val ids = order.distinct()
        // Hydrate only sparse movie/TV targets via the existing bounded metadata loader.
        val known = ids.mapNotNull { store.get(it)?.item }.associateBy { it.id }.toMutableMap()
        val missing = ids.filter { it !in known }
        if (missing.isNotEmpty()) {
            try { byIds(missing).forEach { known[it.id] = it } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {}
        }
        val items = ids.mapNotNull { known[it] }
        val total = Json.positiveInt(response["total"])
        val next = (offset + raw.size).takeIf { raw.isNotEmpty() && it <= 10000 &&
            (if (total != null) it < total else raw.size >= size) }
        return CollectionPage(items, next)
    }

    private fun readCollectionSnapshot(): CollectionSnapshot? {
        val dir = cacheDir ?: return null
        return try {
            val file = File(dir, "daily-collections-v1.json")
            if (!file.isFile || file.length() > 256 * 1024) return null
            val raw = Json.parseObject(file.readText(Charsets.UTF_8))
            store.ensureLoaded()
            val rows = Json.list(raw["rows"]).take(8).mapNotNull { v ->
                val row = Json.row(v)
                val id = Json.text(row["id"]) ?: return@mapNotNull null
                val title = Json.text(row["title"]) ?: return@mapNotNull null
                val user = row["user"] == true
                if (!DoubanCollections.valid(id, user)) return@mapNotNull null
                val items = Json.list(row["items"]).take(12).mapNotNull { value ->
                    (value as? String)?.let { store.get(it)?.item }
                }
                if (items.isEmpty()) null else DailyCollection(DoubanCollection(id, title, user), items)
            }
            if (rows.isEmpty()) null else CollectionSnapshot(Json.text(raw["day"]).orEmpty(), rows)
        } catch (_: Exception) { null }
    }

    private suspend fun saveCollectionSnapshot(snapshot: CollectionSnapshot) {
        val dir = cacheDir ?: return
        try {
            store.flush()
            dir.mkdirs()
            val file = File(dir, "daily-collections-v1.json")
            val tmp = File(dir, "daily-collections-v1.tmp")
            tmp.writeText(Json.stringify(mapOf("day" to snapshot.day, "rows" to snapshot.rows.map {
                mapOf("id" to it.spec.id, "title" to it.spec.title, "user" to it.spec.userList,
                    "items" to it.items.map { item -> item.id })
            })), Charsets.UTF_8)
            if (!tmp.renameTo(file)) { file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8); tmp.delete() }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) {}
    }

    /** Optional gallery for the selected title only. Reuses the photos response cached by detail(). */
    suspend fun landscapeGallery(item: MediaItem): List<String> {
        val rawId = Normalize.subjectId(item.id)
        val kind = store.get(item.id)?.kind ?: if (item.type == MediaType.MOVIE) "movie" else "tv"
        return try {
            val photos = http.json(endpoint("$kind/$rawId/photos", mapOf("count" to "8")), DETAIL_TTL, {
                Normalize.requiredArray(it, "photos")
                it
            })
            Normalize.landscapePhotos(photos)
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { emptyList() }
    }

    /** Focus preview uses only landscape photos, not stretched portrait posters. */
    suspend fun landscapeBackdrop(item: MediaItem): String? =
        landscapeGallery(item).firstOrNull() ?: item.backdrop

    private fun ensureChannelsLoaded() {
        if (channelsLoaded) return
        synchronized(lock) {
            if (channelsLoaded) return
            channelsLoaded = true
            val dir = cacheDir ?: return
            val file = File(dir, CHANNELS_FILE)
            if (!file.exists()) return
            try {
                val saved = Json.parseObject(file.readText(Charsets.UTF_8))
                if ((saved["version"] as? Number)?.toInt() != 1) return
                store.ensureLoaded()
                val now = System.currentTimeMillis()
                val raw = Json.row(saved["channels"])
                for ((key, entry) in raw) {
                    val obj = Json.row(entry)
                    val at = (obj["at"] as? Number)?.toLong()?.takeIf { it > 0L } ?: 0L
                    val ids = Json.list(obj["ids"]).mapNotNull { it as? String }.take(PAGE_SIZE)
                    val items = ids.mapNotNull { store.get(it)?.item }
                    if (items.isNotEmpty() && items.size * 2 >= ids.size) {
                        channelCache[key] = CachedChannel(if (at > now) 0L else at, items)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun saveChannelsAsync() {
        val dir = cacheDir ?: return
        val snapshot = synchronized(lock) {
            if (channelCache.isEmpty()) return
            channelCache.mapValues { (_, v) -> v.at to v.items.take(PAGE_SIZE).map { it.id } }
        }
        scope.launch(Dispatchers.IO) {
            try {
                store.flush()
                val entries = linkedMapOf<String, Any?>()
                for ((key, pair) in snapshot) {
                    entries[key] = linkedMapOf("at" to pair.first, "ids" to pair.second)
                }
                val body = Json.stringify(linkedMapOf("version" to 1, "channels" to entries))
                dir.mkdirs()
                val path = File(dir, CHANNELS_FILE)
                val tmp = File(dir, "$CHANNELS_FILE.${UUID.randomUUID()}.tmp")
                tmp.writeText(body, Charsets.UTF_8)
                if (!tmp.renameTo(path)) {
                    path.writeText(body, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (_: Exception) {
                warn(DataWarning("STORAGE", "channel:save", "Channel cache could not be saved", System.currentTimeMillis()))
            }
        }
    }

    private fun fallbackCollectionsFor(type: MediaType, sort: String): List<String> = when (type) {
        MediaType.MOVIE -> if (sort == "new") listOf("movie_latest", "movie_hot_gaia") else listOf("movie_hot_gaia", "movie_latest")
        MediaType.TV -> listOf("tv_hot")
        MediaType.VARIETY -> listOf("tv_variety_show")
        MediaType.ANIME -> listOf("tv_animation")
        MediaType.DOC -> listOf("tv_documentary")
    }

    private fun homePartFor(type: MediaType): String = when (type) {
        MediaType.MOVIE -> "movies"
        MediaType.TV -> "tv"
        MediaType.VARIETY -> "variety"
        MediaType.ANIME -> "anime"
        MediaType.DOC -> "doc"
    }

    private suspend fun channelFallback(type: MediaType, sort: String): Page<MediaItem>? {
        for (collection in fallbackCollectionsFor(type, sort)) {
            val rows = try {
                chartItems(collection, PAGE_SIZE)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                emptyList()
            }
            if (rows.isNotEmpty()) {
                val items = when (sort) {
                    "score" -> rows.sortedByDescending { it.score ?: 0.0 }
                    "new" -> rows.sortedByDescending { it.year ?: 0 }
                    else -> rows
                }
                synchronized(lock) {
                    channelCache["${type.wire}:$sort"] = CachedChannel(System.currentTimeMillis(), items)
                }
                saveChannelsAsync()
                warn(DataWarning("PARTIAL", "channel:${type.wire}:fallback", "Serving $collection while recommend endpoint is slow", System.currentTimeMillis()))
                return Page(items, null)
            }
        }
        ensureChannelsLoaded()
        ensureHomeLoaded()
        val cached = synchronized(lock) { channelCache["${type.wire}:$sort"]?.items }
            ?: if (sort == "hot") homeState?.lists?.get(homePartFor(type)) else null
        if (!cached.isNullOrEmpty()) {
            warn(DataWarning("CACHED", "channel:${type.wire}:cached", "Showing saved channel titles while upstream is slow", System.currentTimeMillis()))
            return Page(cached, null)
        }
        return null
    }

    fun filters(type: MediaType): ChannelFilters = ChannelFilters(
        genres = Taxonomy.GENRES[type] ?: emptyList(),
        regions = Taxonomy.REGIONS[type] ?: emptyList(),
        years = Taxonomy.yearChoices(),
    )

    suspend fun channel(type: MediaType, query: ChannelQuery, cursor: String? = null): Page<MediaItem> {
        if (query.sort !in setOf("hot", "new", "score")) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel query")
        }
        val badFilter = Regex("[,，\\s]")
        for (value in listOfNotNull(query.genre, query.region, query.year)) {
            if (value.length > 40 || badFilter.containsMatchIn(value)) {
                throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel filter")
            }
        }
        if (query.year != null && Taxonomy.yearSpan(query.year) == null) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid year filter")
        }
        val lanes = Taxonomy.LANES[type] ?: throw DataError(DataErrorCode.INVALID_INPUT, "Invalid channel")
        val fingerprint = Json.stringify(
            listOf(type.wire, query.sort, query.genre ?: "", query.region ?: "", query.year ?: "")
        )
        val state = if (cursor != null) {
            decodeCursor(cursor, fingerprint, lanes.size)
        } else {
            Cursor(fingerprint, MutableList(lanes.size) { 0 }, MutableList(lanes.size) { false })
        }

        val sortCode = when (query.sort) {
            "new" -> "R"
            "score" -> "S"
            else -> "U"
        }

        suspend fun readLane(index: Int): List<Normalized> {
            val lane = lanes[index]
            val tags = (lane.tags + listOfNotNull(query.genre, query.region, query.year)).distinct()
            val response = listing(
                "${lane.kind}/recommend",
                mapOf("sort" to sortCode, "tags" to tags.joinToString(",")),
                state.offsets[index],
            )
            val rows = Normalize.requiredArray(response, "items")
            val total = Json.positiveInt(response["total"])
            state.offsets[index] += Json.positiveInt(response["count"]) ?: PAGE_SIZE
            state.done[index] = rows.isEmpty() || total == null || state.offsets[index] >= total
            return rows.mapNotNull { Normalize.normalize(it, lane.kind) }.filter { value ->
                val it = value.item
                val typeOk = if (type == MediaType.MOVIE) value.kind == "movie" else it.type == type
                typeOk && Taxonomy.matchesYear(it.year, query.year) && Taxonomy.matchesRegion(it.region, query.region)
            }
        }

        val isDefaultInitial = cursor == null && query.genre == null && query.region == null && query.year == null
        val startedAt = System.currentTimeMillis()
        val merged = ArrayList<Normalized>()
        val seen = HashSet<String>()
        for (round in 0 until PAGE_ROUNDS) {
            if (merged.size >= PAGE_TARGET || state.done.all { it }) break
            if (round > 0 && merged.isNotEmpty()) {
                val elapsed = System.currentTimeMillis() - startedAt
                if (elapsed >= CHANNEL_FILL_BUDGET_MS || (merged.size >= CHANNEL_FAST_ENOUGH_ITEMS && elapsed >= CHANNEL_FAST_ENOUGH_MS)) break
            }
            val open = lanes.indices.filter { !state.done[it] }
            val results = supervisorScope {
                open.map { idx ->
                    async {
                        try {
                            Result.success(readLane(idx))
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (e: Throwable) {
                            Result.failure<List<Normalized>>(e)
                        }
                    }
                }.map { it.await() }
            }
            val failed = results.filter { it.isFailure }
            val buckets = results.map { it.getOrElse { emptyList() } }
            if (failed.isNotEmpty() && merged.isEmpty() && buckets.all { it.isEmpty() }) {
                val reason = failed.first().exceptionOrNull()!!
                if (isDefaultInitial && reason is DataError && reason.retryable) {
                    val fallback = channelFallback(type, query.sort)
                    if (fallback != null) return fallback
                }
                throw reason
            }
            for (i in results.indices) {
                val err = results[i].exceptionOrNull()
                if (err != null) diagnostic("channel:${type.wire}:${lanes[open[i]].kind}", err)
            }
            val maxLen = buckets.maxOfOrNull { it.size } ?: 0
            for (i in 0 until maxLen) {
                for (bucket in buckets) {
                    val v = bucket.getOrNull(i) ?: continue
                    if (seen.add(v.item.id)) merged.add(v)
                }
            }
            if (failed.isNotEmpty()) break
        }
        if (lanes.size > 1 && query.sort == "score") merged.sortByDescending { it.item.score ?: 0.0 }
        if (lanes.size > 1 && query.sort == "new") merged.sortByDescending { it.item.year ?: 0 }
        val items = keep(merged)
        if (isDefaultInitial && items.isNotEmpty()) {
            synchronized(lock) {
                channelCache["${type.wire}:${query.sort}"] = CachedChannel(System.currentTimeMillis(), items)
            }
            saveChannelsAsync()
        }
        val next = if (state.done.all { it }) null else encodeCursor(state)
        return Page(items, next)
    }

    private fun encodeCursor(state: Cursor): String {
        val raw = Json.stringify(
            linkedMapOf(
                "fingerprint" to state.fingerprint,
                "offsets" to state.offsets,
                "done" to state.done,
            )
        )
        return Base64Codec.encodeUrl(raw.toByteArray(Charsets.UTF_8))
    }

    private fun decodeCursor(cursor: String, fingerprint: String, laneCount: Int): Cursor {
        try {
            if (cursor.length > 2000) error("too long")
            val decoded = Json.parseObject(Base64Codec.decode(cursor).toString(Charsets.UTF_8))
            if (decoded["fingerprint"] != fingerprint) error("mismatch")
            val offsetsRaw = Json.list(decoded["offsets"])
            val doneRaw = Json.list(decoded["done"])
            if (offsetsRaw.size != laneCount || doneRaw.size != laneCount) error("size")
            val offsets = offsetsRaw.map { n ->
                val v = (n as? Number)?.toInt() ?: error("offset")
                if (v < 0 || v > 10000 || n.toDouble() != v.toDouble()) error("range")
                v
            }.toMutableList()
            val done = doneRaw.map { it as? Boolean ?: error("done") }.toMutableList()
            return Cursor(fingerprint, offsets, done)
        } catch (_: Exception) {
            throw DataError(DataErrorCode.INVALID_INPUT, "Invalid or outdated channel cursor")
        }
    }

    suspend fun subject(id: String): MediaItem {
        val rawId = Normalize.subjectId(id)
        val norm = readSubject(rawId)
        currentCoroutineContext().ensureActive()
        val item = norm.item.copy(cast = norm.item.cast?.take(LEAD_ACTORS))
        return keep(listOf(norm.copy(item = item))).firstOrNull() ?: item
    }

    suspend fun detail(id: String): MediaItem {
        val rawId = Normalize.subjectId(id)
        while (true) {
        currentCoroutineContext().ensureActive()
        var existing: CompletableDeferred<MediaItem>?
        var created: CompletableDeferred<MediaItem>? = null
        synchronized(flights) {
            existing = flights[rawId]
            if (existing == null) {
                created = CompletableDeferred()
                flights[rawId] = created!!
            }
        }
        if (existing != null) {
            try { return existing!!.await() }
            catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                synchronized(flights) { if (flights[rawId] === existing) flights.remove(rawId) }
                continue
            }
        }
        val deferred = created!!
        return try {
            val loaded = loadDetail(rawId)
            deferred.complete(loaded)
            loaded
        } catch (t: Throwable) {
            deferred.completeExceptionally(t)
            throw t
        } finally {
            synchronized(flights) {
                if (flights[rawId] === deferred) flights.remove(rawId)
            }
        }
        }
    }

    private suspend fun readSubject(rawId: String): Normalized {
        val known = store.get("db-$rawId")
        val first = known?.kind ?: "movie"
        val kinds = listOf(first, if (first == "movie") "tv" else "movie")
        var detail: Normalized? = null
        for (kind in kinds) {
            try {
                detail = http.json(endpoint("$kind/$rawId"), DETAIL_TTL, { value ->
                    val normalized = Normalize.normalize(value, kind)
                    if (normalized == null || normalized.item.id != "db-$rawId") {
                        throw DataError(DataErrorCode.NOT_FOUND, "Douban subject not found")
                    }
                    normalized
                })
                break
            } catch (e: DataError) {
                if (e.code != DataErrorCode.NOT_FOUND || kind != first) throw e
            }
        }
        return detail ?: throw DataError(DataErrorCode.NOT_FOUND, "Douban subject not found")
    }

    private suspend fun loadDetail(rawId: String): MediaItem = coroutineScope {
        val norm = readSubject(rawId)
        val path = "${norm.kind}/$rawId"
        val creditsTask = async {
            runCatching {
                http.json(endpoint("$path/credits"), DETAIL_TTL, { Normalize.principalCredits(it) })
            }
        }
        val photosTask = async {
            runCatching {
                http.json(endpoint("$path/photos", mapOf("count" to "8")), DETAIL_TTL, {
                    Normalize.requiredArray(it, "photos")
                    it
                })
            }
        }
        val creditsRes = creditsTask.await()
        val photosRes = photosTask.await()

        val principal = creditsRes.getOrNull()
        creditsRes.exceptionOrNull()?.let { diagnostic("credits:$rawId", it) }

        val cast = if (principal != null && principal.cast.isNotEmpty()) principal.cast else norm.item.cast?.take(LEAD_ACTORS)
        val backdrop = photosRes.fold(
            onSuccess = { Normalize.landscapePhoto(it) },
            onFailure = { diagnostic("photos:$rawId", it); norm.item.backdrop },
        )
        val mergedItem = norm.item.copy(
            cast = cast ?: norm.item.cast,
            backdrop = backdrop,
        )
        val stored = keep(listOf(norm.copy(item = mergedItem))).firstOrNull() ?: mergedItem
        val people: List<Credit>? = principal?.people?.takeIf { it.isNotEmpty() }
        if (people != null) stored.copy(people = people) else stored
    }

    suspend fun person(id: String): PersonInfo {
        val rawId = Normalize.personId(id)
        return try {
            http.json(endpoint("celebrity/$rawId"), DETAIL_TTL, { value ->
                val source = Json.row(value)
                val cover = Json.row(source["cover"])
                val name = Json.text(source["title"])
                if (name == null || name.length > 100) {
                    throw DataError(DataErrorCode.INVALID_RESPONSE, "Missing name in person response")
                }
                val photo = Normalize.portraitUrl(Json.row(cover["normal"])["url"])
                    ?: Normalize.portraitUrl(Json.row(cover["large"])["url"])
                PersonInfo(rawId, name, photo)
            })
        } catch (e: DataError) {
            if (e.code == DataErrorCode.NOT_FOUND) throw DataError(DataErrorCode.UNAVAILABLE, Copy.Extra.PERSON_NOT_FOUND)
            throw e
        }
    }

    suspend fun personWorks(id: String, cursor: String? = null): Page<MediaItem> {
        val rawId = Normalize.personId(id)
        if (cursor != null) {
            val n = cursor.toIntOrNull()
            if (!Regex("^\\d{1,5}$").matches(cursor) || n == null || n % PAGE_SIZE != 0) {
                throw DataError(DataErrorCode.INVALID_INPUT, "Invalid works cursor")
            }
        }
        val start = cursor?.toInt() ?: 0
        return try {
            val response = listing("celebrity/$rawId/works", emptyMap(), start, field = "works")
            val values = Normalize.requiredArray(response, "works").mapNotNull { entry ->
                Normalize.normalize(Json.row(entry)["work"])
            }
            val total = Json.positiveInt(response["total"]) ?: 0
            val next = if (start + PAGE_SIZE < total) (start + PAGE_SIZE).toString() else null
            Page(keep(values), next)
        } catch (e: DataError) {
            if (e.code == DataErrorCode.NOT_FOUND) throw DataError(DataErrorCode.UNAVAILABLE, Copy.Extra.PERSON_NOT_FOUND)
            throw e
        }
    }

    suspend fun related(id: String): List<MediaItem> {
        val rawId = Normalize.subjectId(id)
        if (store.get("db-$rawId") == null) subject(rawId)
        val kind = store.get("db-$rawId")?.kind ?: "movie"
        val values = http.json(
            endpoint("$kind/$rawId/recommendations", mapOf("count" to "14")),
            LIST_TTL,
            { Normalize.requiredArray(it) },
        )
        return keep(values.mapNotNull { Normalize.normalize(it, kind) }.filter { it.item.id != "db-$rawId" }.take(14))
    }

    suspend fun byIds(ids: List<String>): List<MediaItem> {
        // The user library holds up to 10000 IDs; the cache budget does not
        // limit how many saved IDs can be read, including uncached titles.
        if (ids.size > 10000) throw DataError(DataErrorCode.INVALID_INPUT, "Too many metadata IDs")
        val output = ArrayList<MediaItem>()
        var cursor: String? = null
        var firstFailure: LibraryFailure? = null
        do {
            val page = libraryPage(ids, cursor)
            output.addAll(page.items)
            if (firstFailure == null) firstFailure = page.failures.firstOrNull { it.code != DataErrorCode.NOT_FOUND }
            cursor = page.next
        } while (cursor != null)
        if (output.isEmpty() && firstFailure != null) throw DataError(firstFailure.code, "Library metadata could not be read", true)
        return output
    }

    suspend fun libraryPage(ids: List<String>, cursor: String? = null, cachedOnly: Boolean = false): LibraryPage = coroutineScope {
        if (ids.size > 10000) throw DataError(DataErrorCode.INVALID_INPUT, "Too many metadata IDs")
        val checked = ids.map { "db-${Normalize.subjectId(it)}" }
        val start = cursor?.toIntOrNull() ?: 0
        if (cursor != null && (!Regex("^\\d{1,5}$").matches(cursor) || start % PAGE_SIZE != 0 || start >= checked.size)) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid library cursor")
        val chunk = checked.drop(start).take(PAGE_SIZE)
        val rows = arrayOfNulls<MediaItem>(chunk.size)
        val errors = arrayOfNulls<LibraryFailure>(chunk.size)
        val pending = arrayOfNulls<String>(chunk.size)
        val position = AtomicInteger(0)
        List(minOf(3, chunk.size)) {
            launch {
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val at = position.getAndIncrement()
                    if (at >= chunk.size) break
                    val id = chunk[at]
                    val cached = store.get(id)
                    if (cached != null) {
                        if (System.currentTimeMillis() - cached.updatedAt > DETAIL_TTL) warn(DataWarning("CACHED", "byIds:$id", "Showing saved metadata; freshness is not guaranteed", System.currentTimeMillis()))
                        rows[at] = cached.item
                    } else if (cachedOnly) pending[at] = id
                    else {
                        try { rows[at] = subject(id) }
                        catch (cancelled: CancellationException) { throw cancelled }
                        catch (error: Throwable) {
                            errors[at] = LibraryFailure(id, (error as? DataError)?.code ?: DataErrorCode.UNAVAILABLE)
                            diagnostic("byIds:$id", error)
                        }
                    }
                }
            }
        }.forEach { it.join() }
        currentCoroutineContext().ensureActive()
        val failures = errors.filterNotNull()
        if (failures.isNotEmpty()) warn(DataWarning("PARTIAL", "library", "Some saved titles could not be read", System.currentTimeMillis()))
        LibraryPage(rows.filterNotNull(), if (start + PAGE_SIZE < checked.size) (start + PAGE_SIZE).toString() else null, failures, pending.filterNotNull())
    }

    private suspend fun searchPage(q: String, start: Int, count: Int): Map<String, Any?> {
        return http.json(endpoint("search/movie", mapOf("q" to q, "start" to start.toString(), "count" to count.toString())), SEARCH_TTL, { value ->
            Normalize.requiredArray(value, "items")
            val r = Json.row(value)
            if (Json.text(r["banned"]) != null) throw DataError(DataErrorCode.UPSTREAM, "Search query was rejected")
            r
        })
    }

    private suspend fun searchRows(q: String, count: Int, paginate: Boolean): List<Normalized> {
        val fallbackFailure = searchFallbackFailure
        if (fallbackFailure != null && fallbackFailure.until > System.currentTimeMillis()) return searchFallback(q, count, fallbackFailure.error)
        val first = try { searchPage(q, 0, count) }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (e: DataError) {
            if (e.code == DataErrorCode.INVALID_INPUT || e.message == "Search query was rejected") throw e
            synchronized(lock) { searchFallbackFailure = SearchFallbackFailure(System.currentTimeMillis() + 60_000L, e) }
            diagnostic("search:primary", e)
            return searchFallback(q, count, e)
        }
        val total = Json.positiveInt(first["total"]) ?: 0
        val extraStarts = if (paginate) listOf(count, count * 2, count * 3).filter { it < total } else emptyList()
        val pages = if (extraStarts.isEmpty()) {
            listOf(first)
        } else {
            val rest = supervisorScope {
                extraStarts.map { s -> async {
                    try { Result.success(searchPage(q, s, count)) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) { Result.failure<Map<String, Any?>>(e) }
                } }.map { it.await() }
            }
            for (reply in rest) reply.exceptionOrNull()?.let { diagnostic("search:page", it) }
            listOf(first) + rest.mapNotNull { it.getOrNull() }
        }
        return pages.flatMap { Normalize.requiredArray(it, "items") }.mapNotNull { Normalize.normalize(it) }
    }

    private suspend fun searchFallback(q: String, count: Int, primaryError: DataError): List<Normalized> {
        try {
            val hints = fallbackHttp.json("https://movie.douban.com/j/subject_suggest?q=${URLEncoder.encode(q, "UTF-8")}", SEARCH_TTL, { Normalize.requiredArray(it) }, emptyTtlMs = 1000L)
            var ids = TitleSearchIndex.suggestedSubjectIds(hints).take(count)
            onSearchDiagnostic("fallback hints=${hints.size} identities=${ids.size}")
            if (ids.isEmpty()) {
                val cards = fallbackHttp.json("https://www.douban.com/j/search_suggest?q=${URLEncoder.encode(q, "UTF-8")}", SEARCH_TTL, { Normalize.requiredArray(it, "cards") }, emptyTtlMs = 1000L)
                ids = TitleSearchIndex.suggestedSubjectIds(cards).take(count)
                onSearchDiagnostic("global-fallback hints=${cards.size} identities=${ids.size}")
            }
            if (ids.isEmpty()) throw primaryError
            val replies = supervisorScope {
                ids.map { id -> async {
                    try { Result.success(readSubject(id)) }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (e: Exception) { Result.failure<Normalized>(e) }
                } }.map { it.await() }
            }
            val values = replies.mapNotNull { it.getOrNull() }
            if (values.isEmpty()) throw requireNotNull(replies.first().exceptionOrNull())
            for (reply in replies) reply.exceptionOrNull()?.let { diagnostic("search:subject", it) }
            return values
        } catch (error: Exception) {
            synchronized(lock) {
                if (searchFallbackFailure?.error === primaryError) searchFallbackFailure = null
            }
            throw error
        }
    }

    private suspend fun searchTitlesRows(q: String, suggestions: Boolean): List<Normalized> = withContext(Dispatchers.IO) {
        val count = if (suggestions) 20 else 50
        if (TitleSearchIndex.initialQuery(q) == null) return@withContext searchRows(q, if (suggestions) 8 else count, !suggestions)
        val vocabulary = try { searchTitles } catch (e: Exception) { diagnostic("search:initials", e); null }
        if (vocabulary == null) return@withContext searchRows(q, if (suggestions) 8 else count, !suggestions)
        fun score(value: Normalized): Double = (listOfNotNull(value.item.title, value.item.originalTitle) + value.aliases.orEmpty()).minOf { vocabulary.score(it, q) }
        val saved = store.values().map { Normalized(it.item, it.kind, it.totalEpisodes, it.tags, it.aliases) }.filter { score(it).isFinite() }
        val terms = vocabulary.terms(q, if (suggestions) 4 else 6)
        onSearchDiagnostic("initials vocabulary=${vocabulary.size} candidates=${terms.size}")
        val responses = supervisorScope {
            (listOf(q) + terms).map { term -> async {
                try { Result.success(searchRows(term, count, !suggestions)) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) { Result.failure<List<Normalized>>(e) }
            } }.map { it.await() }
        }
        val values = responses.flatMap { response -> response.getOrNull().orEmpty().filter { terms.isEmpty() || score(it).isFinite() } }
        onSearchDiagnostic("results returned=${values.size}")
        val failure = responses.firstOrNull { it.isFailure }?.exceptionOrNull()
        if (values.isEmpty() && saved.isEmpty() && failure != null) throw failure
        if (saved.isNotEmpty() && responses.all { it.isFailure }) warn(DataWarning("CACHED", "search:initials", "Showing saved title matches while metadata queries are unavailable", System.currentTimeMillis()))
        val merged = LinkedHashMap<String, Normalized>()
        for (value in saved + values) merged[value.item.id] = value
        merged.values.sortedBy { score(it) }.take(if (suggestions) 8 else 200)
    }

    suspend fun search(query: String): List<MediaItem> {
        if (query.length > 100) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid search query")
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        val seen = HashSet<String>()
        return keep(searchTitlesRows(q, false).filter { seen.add(it.item.id) })
    }

    suspend fun suggest(query: String): List<MediaItem> {
        if (query.length > 100) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid search query")
        val q = query.trim()
        if (q.isEmpty()) return emptyList()
        return keep(searchTitlesRows(q, true).take(8))
    }

    suspend fun titleHints(query: String): List<String> = withContext(Dispatchers.IO) {
        if (query.length > 100) throw DataError(DataErrorCode.INVALID_INPUT, "Invalid search query")
        if (TitleSearchIndex.initialQuery(query) == null) emptyList() else searchTitles?.hints(query).orEmpty()
    }

    suspend fun hotSearches(): List<String> = coroutineScope {
        val movie = async {
            http.json("https://top.baidu.com/api/board?platform=wise&tab=movie", HOT_TTL, { HotSearch.hotQueries(it, "movie") })
        }
        val teleplay = async {
            http.json("https://top.baidu.com/api/board?platform=wise&tab=teleplay", HOT_TTL, { HotSearch.hotQueries(it, "teleplay") })
        }
        HotSearch.combineHotQueries(listOf(movie.await(), teleplay.await()))
    }

    companion object {
        private const val BASE = "https://m.douban.com/rexxar/api/v2"
        private const val LIST_TTL = 10 * 60_000L
        private const val DETAIL_TTL = 24 * 60 * 60_000L
        private const val SEARCH_TTL = 2 * 60_000L
        private const val HOT_TTL = 15 * 60_000L
        private const val PAGE_SIZE = 30
        private const val PAGE_TARGET = 18
        private const val PAGE_ROUNDS = 4
        private const val CHANNEL_FILL_BUDGET_MS = 9_000L
        private const val CHANNEL_FAST_ENOUGH_MS = 4_500L
        private const val CHANNEL_FAST_ENOUGH_ITEMS = 12
        private const val LEAD_ACTORS = 6
        private const val HOME_FILE = "home-v1.json"
        private const val CHANNELS_FILE = "channels-v1.json"
        private val READ_SIZES = listOf(PAGE_SIZE, 10)
        private val HOME_LISTS = listOf("tv", "movies", "variety", "anime", "doc", "tvRank", "movieRank", "animeRank")
    }
}
