package app.panda.tv

import app.panda.tv.data.*
import app.panda.tv.model.Json
import app.panda.tv.net.PublicResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URLDecoder

class HomeAndUpdatesTest {
    @get:Rule val temporaryFolder = TemporaryFolder()

    private fun homeSource(gate: CompletableDeferred<Unit>, missingMovies: Boolean = false) = DoubanDataSource(
        fetcher = MetadataFetcher { raw, _ ->
            val url = URLDecoder.decode(raw, "UTF-8")
            if (url.contains("subject_collection/tv_hot/")) gate.await()
            if (url.contains("movie_latest") && missingMovies) return@MetadataFetcher HttpReply(404, "{}")
            val chart = url.contains("subject_collection/")
            val type = if (url.contains("movie")) "movie" else "tv"
            val genre = when {
                "综艺" in url -> "真人秀"
                "动画" in url -> "动画"
                "纪录片" in url -> "纪录片"
                else -> "剧情"
            }
            val id = (url.hashCode().toLong() + 2147483648).toString()
            val row = mapOf("id" to id, "title" to "片名$id", "type" to type, "genres" to listOf(genre),
                "cover_url" to "https://img1.doubanio.com/view/poster.jpg")
            HttpReply(200, Json.stringify(mapOf((if (chart) "subject_collection_items" else "items") to listOf(row), "total" to 1, "count" to 1)))
        }, homeRetryMs = emptyList())

    @Test fun coldHomeKeepsEveryPublishedShelf() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val snapshots = mutableListOf<List<String>>()
        val feed = withTimeout(5000) {
            homeSource(gate).home { update -> snapshots.add(update.shelves.map { it.id }); gate.complete(Unit) }
        }
        val finalIds = feed.shelves.map { it.id }
        assertEquals(setOf("continue","hot-movies","hot-tv","new-movie","rank","variety","anime","doc"), finalIds.toSet())
        assertTrue(snapshots.first().size < finalIds.size)
        assertTrue(snapshots.zipWithNext().all { (a,b) -> b.containsAll(a) })
        assertEquals(finalIds, snapshots.last())
        // A short upstream ranking is still usable; never pad with fabricated films.
        assertEquals(1, feed.hero.size)
    }

    @Test fun coldHomeKeepsUsableSectionsWhenOnePrimaryFeedFails() = runBlocking {
        val feed = homeSource(CompletableDeferred(Unit), missingMovies = true).home()
        assertTrue(feed.shelves.any { it.id == "hot-tv" })
        assertFalse(feed.shelves.any { it.id == "new-movie" })
    }

    @Test fun warmStablePartialListingAndHeroMovieBackdropEnrichmentWork() = runBlocking {
        val tvRows = (0 until 27).map { i ->
            mapOf(
                "id" to (100 + i).toString(),
                "title" to "剧集$i",
                "type" to "tv",
                "genres" to listOf("剧情"),
                "cover_url" to "https://img1.doubanio.com/view/tv-$i.jpg",
                "photos" to listOf("https://img1.doubanio.com/view/tv-still-$i.jpg"),
            )
        }
        // Distinct fixtures for the realtime movie chart and the latest releases:
        // Home now showcases the former exclusively rather than mixing TV and new releases.
        val movieRows = (0 until 14).map { i ->
            mapOf(
                "id" to (200 + i).toString(),
                "title" to "电影$i",
                "type" to "movie",
                "genres" to listOf("剧情"),
                "cover_url" to "https://img1.doubanio.com/view/mv-$i.jpg",
            )
        }
        val latestRows = (0 until 3).map { i ->
            mapOf(
                "id" to (300 + i).toString(),
                "title" to "新片$i",
                "type" to "movie",
                "genres" to listOf("剧情"),
                "cover_url" to "https://img1.doubanio.com/view/latest-$i.jpg",
            )
        }
        val source = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                val url = URLDecoder.decode(raw, "UTF-8")
                when {
                    url.contains("movie/200/photos") || url.contains("movie/209/photos") -> HttpReply(
                        200,
                        Json.stringify(
                            mapOf(
                                "photos" to listOf(
                                    mapOf(
                                        "image" to mapOf(
                                            "large" to mapOf(
                                                "url" to "https://img1.doubanio.com/view/mv-${if (url.contains("movie/209/photos")) 209 else 200}-wide.jpg",
                                                "width" to 1920,
                                                "height" to 1080,
                                            )
                                        )
                                    )
                                )
                            )
                        ),
                    )
                    url.contains("subject_collection/movie_real_time_hotest/") -> HttpReply(
                        200,
                        Json.stringify(mapOf("subject_collection_items" to movieRows, "total" to movieRows.size, "count" to movieRows.size)),
                    )
                    url.contains("subject_collection/movie_latest/") -> HttpReply(
                        200,
                        Json.stringify(mapOf("subject_collection_items" to latestRows, "total" to 20, "count" to 20)),
                    )
                    url.contains("subject_collection/") -> HttpReply(
                        200,
                        Json.stringify(mapOf("subject_collection_items" to listOf(tvRows.first()), "total" to 1, "count" to 1)),
                    )
                    else -> HttpReply(
                        200,
                        Json.stringify(mapOf("items" to tvRows, "total" to 500, "count" to 30)),
                    )
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val feed = source.home()
        assertTrue(feed.shelves.any { it.id == "hot-tv" })
        // Spotlight is the ten highest-ranked eligible movies, shuffled once per day.
        // Compare membership independently of the daily presentation order.
        assertEquals(10, feed.hero.size)
        assertEquals((200..209).map { "db-$it" }.toSet(), feed.hero.map { it.id }.toSet())
        assertEquals(feed.hero.map { it.id }, source.home().hero.map { it.id })
        assertTrue(feed.hero.all { it.type == app.panda.tv.model.MediaType.MOVIE })
        val heroMovie = feed.hero.firstOrNull { it.id == "db-200" }
        assertEquals("https://img1.doubanio.com/view/mv-200-wide.jpg", heroMovie?.backdrop)
        assertEquals("https://img1.doubanio.com/view/mv-209-wide.jpg", feed.hero.firstOrNull { it.id == "db-209" }?.backdrop)
        val hot = feed.shelves.filterIsInstance<app.panda.tv.model.Shelf.RowShelf>().single { it.id == "hot-movies" }
        assertEquals((200..213).map { "db-$it" }, hot.items.map { it.id })
        val latest = feed.shelves.filterIsInstance<app.panda.tv.model.Shelf.RowShelf>().single { it.id == "new-movie" }
        assertEquals((300..302).map { "db-$it" }, latest.items.map { it.id })
    }

    @Test fun secondaryChannelRetriesPatientTimeoutKeepsPartialPageAndFallsBackToCollection() = runBlocking {
        val movieRows = (0 until 17).map { i ->
            mapOf(
                "id" to (300 + i).toString(),
                "title" to "电影$i",
                "type" to "movie",
                "genres" to listOf("动作"),
                "cover_url" to "https://img1.doubanio.com/view/mv-$i.jpg",
            )
        }
        var recommendCalls = 0
        val partialSource = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                if (raw.contains("movie/recommend")) {
                    recommendCalls++
                    if (recommendCalls == 1) throw java.net.SocketTimeoutException("Read timed out")
                    HttpReply(200, Json.stringify(mapOf("items" to movieRows, "total" to 126, "count" to 30)))
                } else {
                    HttpReply(404, "{}")
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val filtered = partialSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(sort = "hot", genre = "动作"))
        assertEquals(17, filtered.items.size)
        assertEquals("db-300", filtered.items.first().id)

        val fallbackSource = DoubanDataSource(
            fetcher = MetadataFetcher { raw, _ ->
                when {
                    raw.contains("movie/recommend") -> throw java.net.SocketTimeoutException("Read timed out")
                    raw.contains("subject_collection/movie_hot_gaia/") ->
                        HttpReply(200, Json.stringify(mapOf("subject_collection_items" to movieRows, "total" to 324, "count" to 30)))
                    else -> HttpReply(404, "{}")
                }
            },
            partialWaitMs = 0L,
            homeRetryMs = emptyList(),
        )
        val recovered = fallbackSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(sort = "hot"))
        assertEquals(17, recovered.items.size)
        assertEquals("db-300", recovered.items.first().id)
        assertTrue(fallbackSource.getWarnings().any { it.operation == "channel:movie:fallback" })

        val filteredErr = runCatching {
            fallbackSource.channel(app.panda.tv.model.MediaType.MOVIE, app.panda.tv.model.ChannelQuery(sort = "hot", genre = "动作"))
        }.exceptionOrNull()
        assertTrue(filteredErr is DataError && filteredErr.code == DataErrorCode.TIMEOUT)
    }

    @Test fun updateUsesTheSignedTvAssetFromPublishedStableReleases() {
        val origin = "https://github.com/7788dev/PandaTv/releases/download/v3.0.1/"
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        fun release(name: String, draft: Boolean = false, pre: Boolean = false, url: String = origin + name) = mapOf("draft" to draft,
            "prerelease" to pre, "html_url" to "https://github.com/7788dev/PandaTv/releases/tag/v3.0.1",
            "tag_name" to "v3.0.1", "assets" to listOf(mapOf("state" to "uploaded", "name" to name, "size" to 5000,
                "browser_download_url" to url, "digest" to "sha256:$digest")))
        val rows = listOf(release("Panda-3.0.1-Setup.exe"), release("Panda-TV-5.0.0.apk", draft = true),
            release("Panda-TV-3.0.0.apk", pre = true), release("Panda-TV-2.0.0-unsigned.apk"),
            release("Panda-TV-1.0.9.apk"), release("Panda-TV-1.0.15.apk"))
        val latest = requireNotNull(TvUpdates.latest { Json.stringify(rows) })
        assertEquals("1.0.15", latest.version)
        assertEquals(TvUpdateAsset("Panda-TV-1.0.15.apk", origin + "Panda-TV-1.0.15.apk", 5000, digest), latest.asset)
        assertTrue(TvUpdates.compareVersions(latest.version, "1.0.9") > 0)
        assertNull(TvUpdates.latest { Json.stringify(listOf(release("Panda-TV-1.0.15.apk", url = "https://example.org/apk"))) }?.asset)
        assertNull(TvUpdates.latest { "[]" })
        assertTrue(runCatching { TvUpdates.latest { "{}" } }.isFailure)
    }

    @Test fun updateRetriesUnverifiedAndUnavailableMirrorsBeforeSavingTheOfficialApk() = runBlocking {
        val name = "Panda-TV-1.0.15.apk"
        val origin = "https://github.com/7788dev/PandaTv/releases/download/v1.1.5/$name"
        val digest = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val directory = temporaryFolder.newFolder()
        val calls = mutableListOf<String>()
        val apk = TvUpdates.download(TvUpdateAsset(name, origin, 3, digest), directory) { url ->
            calls.add(url)
            if (url.startsWith("https://gh-proxy.com/")) throw IOException("unavailable")
            val body = if (url == origin) "abc" else "bad"
            val connection = object : HttpURLConnection(URI(url).toURL()) {
                override fun disconnect() = Unit
                override fun usingProxy() = false
                override fun connect() = Unit
            }
            PublicResponse(200, url, "application/octet-stream", 3, null, null, body.byteInputStream(), connection)
        }
        assertEquals(listOf("https://ghfast.top/$origin", "https://gh-proxy.com/$origin", origin), calls)
        assertEquals(listOf(name), directory.list()?.toList())
        assertEquals("abc", apk.readText())

        // Reuses previously verified APK without hitting network again, and removes stale APK/part files.
        java.io.File(directory, "Panda-TV-1.0.9.apk").writeText("stale")
        java.io.File(directory, "panda-update-old.part").writeText("partial")
        java.io.File(directory, "keep.txt").writeText("unrelated")
        val secondCalls = mutableListOf<String>()
        val reused = TvUpdates.download(TvUpdateAsset(name, origin, 3, digest), directory) { url ->
            secondCalls.add(url)
            throw IOException("should not re-download verified APK")
        }
        assertTrue(secondCalls.isEmpty())
        assertEquals(apk.absolutePath, reused.absolutePath)
        assertEquals(listOf(name, "keep.txt").sorted(), directory.list()?.sorted())
    }
}
