package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

class YouTubeProvider : MainAPI() {
    override var mainUrl = "https://www.youtube.com"
    override var name = "YouTube"
    override var lang = "ar"
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Others, TvType.TvSeries)

    override val mainPage = mainPageOf(
        "أخبار" to "أخبار",
        "أفلام عربية كاملة" to "أفلام عربية",
        "مسلسلات عربية كاملة" to "مسلسلات عربية",
        "music" to "Music",
        "gaming" to "Gaming",
        "documentary" to "Documentary",
        "technology" to "Technology"
    )

    private val headers = mapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
        "Accept-Language" to "en-US,en;q=0.9"
    )

    private val cookies = mapOf("SOCS" to "CAI", "CONSENT" to "YES+1")

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        val items = searchQuery(request.data)
        return newHomePageResponse(request.name, items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse>? {
        return searchQuery(query)
    }

    private suspend fun searchQuery(query: String): List<SearchResponse> {
        val url = "$mainUrl/results?search_query=${URLEncoder.encode(query, "UTF-8")}&hl=en"
        val data = fetchInitialData(url) ?: return emptyList()

        val videos = mutableListOf<JSONObject>()
        val playlists = mutableListOf<JSONObject>()
        val channels = mutableListOf<JSONObject>()
        collect(data, "videoRenderer", videos)
        collect(data, "playlistRenderer", playlists)
        collect(data, "channelRenderer", channels)

        val results = mutableListOf<SearchResponse>()

        videos.forEach { v ->
            val id = v.optString("videoId")
            val title = v.text("title")
            if (id.isNotBlank() && title != null) {
                results.add(
                    newMovieSearchResponse(title, watchUrl(id), TvType.Others) {
                        this.posterUrl = thumb(id)
                    }
                )
            }
        }

        playlists.forEach { p ->
            val id = p.optString("playlistId")
            val title = p.text("title")
            val poster = p.optJSONArray("thumbnails")
                ?.optJSONObject(0)
                ?.optJSONArray("thumbnails")
                ?.optJSONObject(0)
                ?.optString("url")
            if (id.isNotBlank() && title != null) {
                results.add(
                    newTvSeriesSearchResponse(
                        "[Playlist] $title",
                        "$mainUrl/playlist?list=$id",
                        TvType.TvSeries
                    ) {
                        this.posterUrl = fixUrlNull(poster)
                    }
                )
            }
        }

        channels.forEach { c ->
            val id = c.optString("channelId")
            val title = c.text("title")
            val poster = c.optJSONObject("thumbnail")
                ?.optJSONArray("thumbnails")
                ?.optJSONObject(0)
                ?.optString("url")
            if (id.isNotBlank() && title != null) {
                results.add(
                    newTvSeriesSearchResponse(
                        "[Channel] $title",
                        "$mainUrl/channel/$id",
                        TvType.TvSeries
                    ) {
                        this.posterUrl = fixUrlNull(poster)
                    }
                )
            }
        }

        return results
    }

    override suspend fun load(url: String): LoadResponse? {
        return when {
            url.contains("/playlist") -> loadPlaylist(url)
            url.contains("/channel/") || url.contains("/@") ||
                    url.contains("/c/") || url.contains("/user/") -> loadChannel(url)
            videoId(url) != null -> loadVideo(url)
            else -> null
        }
    }

    private suspend fun loadVideo(url: String): LoadResponse? {
        val id = videoId(url) ?: return null
        val watch = watchUrl(id)

        val res = app.get(watch, headers = headers, cookies = cookies)
        val doc = res.document
        val html = res.text

        val title = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?.ifBlank { null } ?: doc.title().ifBlank { "YouTube" }

        val description = try {
            Regex("\"shortDescription\":\"((?:[^\"\\\\]|\\\\.)*)\"")
                .find(html)?.groupValues?.get(1)
                ?.let { JSONObject("{\"d\":\"$it\"}").getString("d") }
        } catch (e: Exception) {
            null
        } ?: doc.selectFirst("meta[property=og:description]")?.attr("content")

        val minutes = Regex("\"lengthSeconds\":\"(\\d+)\"")
            .find(html)?.groupValues?.get(1)?.toIntOrNull()?.div(60)

        return newMovieLoadResponse(title, watch, TvType.Others, watch) {
            this.posterUrl = thumb(id)
            this.plot = description
            this.duration = minutes
        }
    }

    private suspend fun loadPlaylist(url: String): LoadResponse? {
        val listId = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)?.groupValues?.get(1)
            ?: return null
        val data = fetchInitialData("$mainUrl/playlist?list=$listId&hl=en") ?: return null

        val items = mutableListOf<JSONObject>()
        collect(data, "playlistVideoRenderer", items)
        val episodes = items.toEpisodes()
        if (episodes.isEmpty()) return null

        val title = data.optJSONObject("metadata")
            ?.optJSONObject("playlistMetadataRenderer")
            ?.optString("title")
            ?.ifBlank { null } ?: "Playlist"

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = episodes.firstOrNull()?.posterUrl
        }
    }

    private suspend fun loadChannel(url: String): LoadResponse? {
        val base = url.substringBefore("?").trimEnd('/').removeSuffix("/videos")
        val data = fetchInitialData("$base/videos?hl=en") ?: return null

        val videos = mutableListOf<JSONObject>()
        collect(data, "videoRenderer", videos)
        val episodes = videos.toEpisodes()
        if (episodes.isEmpty()) return null

        val meta = data.optJSONObject("metadata")?.optJSONObject("channelMetadataRenderer")
        val title = meta?.optString("title")?.ifBlank { null } ?: "YouTube Channel"
        val avatar = meta?.optJSONObject("avatar")
            ?.optJSONArray("thumbnails")
            ?.optJSONObject(0)
            ?.optString("url")
        val about = meta?.optString("description")?.ifBlank { null }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = fixUrlNull(avatar)
            this.plot = about
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        return loadExtractor(data, subtitleCallback, callback)
    }

    private fun watchUrl(id: String) = "$mainUrl/watch?v=$id"

    private fun thumb(id: String) = "https://i.ytimg.com/vi/$id/hqdefault.jpg"

    private fun videoId(url: String): String? =
        Regex("(?:v=|youtu\\.be/|/shorts/|/embed/)([A-Za-z0-9_-]{11})")
            .find(url)?.groupValues?.get(1)

    private suspend fun fetchInitialData(url: String): JSONObject? {
        return try {
            val html = app.get(url, headers = headers, cookies = cookies).text
            val raw = Regex(
                "(?:var ytInitialData|window\\[\"ytInitialData\"\\])\\s*=\\s*(\\{.*?\\});\\s*</script>",
                RegexOption.DOT_MATCHES_ALL
            ).find(html)?.groupValues?.get(1) ?: return null
            JSONObject(raw)
        } catch (e: Exception) {
            null
        }
    }

    private fun collect(node: Any?, key: String, out: MutableList<JSONObject>) {
        when (node) {
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = node.opt(k)
                    if (k == key && v is JSONObject) out.add(v) else collect(v, key, out)
                }
            }
            is JSONArray -> {
                for (i in 0 until node.length()) collect(node.opt(i), key, out)
            }
        }
    }

    private fun JSONObject.text(key: String): String? {
        val obj = optJSONObject(key) ?: return null
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return null
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text") ?: "")
        }
        return sb.toString().ifBlank { null }
    }

    private suspend fun List<JSONObject>.toEpisodes(): List<Episode> {
        return mapIndexedNotNull { index, r ->
            val id = r.optString("videoId")
            if (id.isBlank()) {
                null
            } else {
                newEpisode(watchUrl(id)) {
                    this.name = r.text("title")
                    this.posterUrl = thumb(id)
                    this.episode = index + 1
                }
            }
        }.distinctBy { it.data }
    }
}
