package com.horis.cncverse

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import java.net.URLEncoder

/**
 * Web-version (net11.cc) provider base — replaces the dead NewTV API
 * (mobiledetect.* -> tv.imgcdn.kim, Cloudflare 522).
 *
 * Verified chain (2026-12-28):
 *   search:  GET  net11.cc/search.php?s=                        (no auth)
 *   details: GET  net11.cc/post.php?id=                         (login cookies)
 *   links:   POST net11.cc/play.php {id}        -> {"u","h"}
 *            GET  <u>?id=<id>&<h>               -> player HTML, data-h attr
 *            GET  net90.cc/playlist.php?id&t&tm&h -> sources /hls/<id>.m3u8?in=
 *            resolve /hls/... against net90.cc  -> master m3u8 (sXX.makhi23.top CDN)
 */
abstract class WebMirrorBaseProvider(
    override var name: String
) : MainAPI() {

    companion object {
        const val WEB_BASE = "https://net11.cc"
        const val PLAY_BASE = "https://net90.cc"
        const val IMG_BASE = "https://imgcdn.kim"
        const val CDN_REFERER = "$PLAY_BASE/"
    }

    override var mainUrl = WEB_BASE
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "hi"

    /** per-provider display hint for the home page row, e.g. "Netflix" */
    protected abstract fun homeTitle(): String

    private fun baseHeaders(extra: Map<String, String> = emptyMap()): Map<String, String> {
        val map = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$WEB_BASE/",
            "Accept" to "application/json, text/plain, */*",
            "X-Requested-With" to "XMLHttpRequest"
        )
        NetflixMirrorStorage.getWebCookie()?.takeIf { it.isNotBlank() }?.let { map["Cookie"] = it }
        map.putAll(extra)
        return map
    }

    private fun poster(id: String) = "$IMG_BASE/poster/h/$id.jpg"

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        // The web /home HTML is Cloudflare-gated for plain HTTP; use the JSON
        // endpoints instead: a few rows built from popular searches is not possible,
        // so we surface curated lists via search on genre keywords.
        val rows = listOf(
            "a", "the", "love", "king", "indian"
        )
        val items = ArrayList<HomePageList>()
        for (kw in rows) {
            if (page > 1) break
            try {
                val res = app.get(
                    "$WEB_BASE/search.php?s=${URLEncoder.encode(kw, "UTF-8")}",
                    headers = baseHeaders()
                ).parsed<WebSearchResponse>()
                val results = res.searchResult.orEmpty().mapNotNull { item ->
                    val id = item.id ?: return@mapNotNull null
                    val t = item.t.orEmpty().ifBlank { id }
                    newAnimeSearchResponse(t, WebId(id).toJson()) {
                        posterUrl = poster(id)
                    }
                }
                if (results.isNotEmpty()) {
                    items.add(HomePageList("NetMirror — \"$kw\"", results, isHorizontalImages = false))
                }
            } catch (_: Exception) {
                // skip failed row
            }
        }
        return newHomePageResponse(items, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val res = app.get(
            "$WEB_BASE/search.php?s=${URLEncoder.encode(query.trim(), "UTF-8")}",
            headers = baseHeaders()
        ).parsed<WebSearchResponse>()

        return res.searchResult.orEmpty().mapNotNull { item ->
            val id = item.id ?: return@mapNotNull null
            val t = item.t.orEmpty().ifBlank { id }
            newAnimeSearchResponse(t, WebId(id).toJson()) {
                posterUrl = poster(id)
            }
        }
    }

    override suspend fun load(url: String): LoadResponse? {
        val id = tryParseJson<WebId>(url)?.id
            ?: tryParseJson<WebLoadData>(url)?.id
            ?: url.trim().removeSurrounding("\"")

        val data = app.get(
            "$WEB_BASE/post.php?id=$id",
            headers = baseHeaders()
        ).parsed<WebPostResponse>()

        if (data.status != "y") {
            if (data.error?.contains("Invalid User", ignoreCase = true) == true && !NetflixMirrorStorage.hasLoginCookies()) {
                // one-time login prompt: opens net11.cc, captures t_hash_p + user_token
                try { CNCVersePlugin.openLogin(CommonActivity.activity) } catch (_: Exception) {}
            }
            throw ErrorLoadingException(data.error ?: "Invalid User — open NetMirror in the extension to log in")
        }

        val title = data.title?.takeIf { it.isNotBlank() } ?: id

        val cast = data.cast.orEmpty().split(",").map(String::trim).filter(String::isNotEmpty)
            .map { ActorData(Actor(it)) }
        val genre = data.genre?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)

        val recommendations = data.suggest.orEmpty().mapNotNull { s ->
            val sid = s.id ?: return@mapNotNull null
            newAnimeSearchResponse(sid, WebId(sid).toJson()) {
                posterUrl = poster(sid)
            }
        }

        val episodesOut = ArrayList<Episode>()
        val hasEpisodes = data.episodes.orEmpty().any { !it?.id.isNullOrBlank() }
        val isSeries = data.type == "t" || hasEpisodes

        if (isSeries) {
            // episodes embedded for the selected season; other seasons via nextPageSeason + episodes.php paging
            addEpisodes(episodesOut, data.episodes.orEmpty().filterNotNull(), seasonFallback = 1)

            if (data.nextPageShow == 1 && !data.nextPage.isNullOrBlank()) {
                episodesOut.addAll(fetchMoreEpisodes(data.nextPage!!, 2, 1))
            }
            val currentSeasonId = data.season?.firstOrNull { it.sele?.contains("selected") == true }?.id
                ?: data.nextPageSeason
            data.season.orEmpty().forEachIndexed { idx, season ->
                val sid = season.id ?: return@forEachIndexed
                if (sid.isNotBlank() && sid != currentSeasonId) {
                    episodesOut.addAll(fetchEpisodesForSeason(sid, idx + 1))
                }
            }
        } else {
            episodesOut.add(newEpisode(WebLoadData(title, id)) { name = title })
        }

        return if (isSeries) {
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodesOut) {
                posterUrl = poster(id)
                backgroundPosterUrl = "$IMG_BASE/poster/1920/$id.jpg"
                plot = data.desc
                year = data.year?.toIntOrNull()
                tags = genre?.takeIf { it.isNotEmpty() } ?: data.thismovieis?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)
                actors = cast
                score = Score.from10(data.match?.replace("% match", "")?.toDoubleOrNull()?.toString())
                this.duration = convertRuntimeToMinutes(data.runtime.orEmpty())
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, WebLoadData(title, id).toJson()) {
                posterUrl = poster(id)
                backgroundPosterUrl = "$IMG_BASE/poster/1920/$id.jpg"
                plot = data.desc
                year = data.year?.toIntOrNull()
                tags = genre
                actors = cast
                score = Score.from10(data.match?.replace("% match", "")?.toDoubleOrNull()?.toString())
                this.duration = convertRuntimeToMinutes(data.runtime.orEmpty())
                this.recommendations = recommendations
            }
        }
    }

    private fun addEpisodes(
        out: MutableList<Episode>,
        list: List<WebEpisode>,
        seasonFallback: Int?
    ) {
        list.mapTo(out) { ep ->
            val epNum = ep.ep.removePrefix("E").trim().toIntOrNull()
            val seasonNum = ep.s.removePrefix("S").trim().toIntOrNull() ?: seasonFallback
            newEpisode(WebLoadData("", ep.id)) {
                name = ep.t.ifBlank { "Episode ${epNum ?: (out.size + 1)}" }
                episode = epNum
                season = seasonNum
                posterUrl = episodePosterSafe(ep.id)
            }
        }
    }

    private fun episodePosterSafe(id: String) = "$IMG_BASE/epimg/150/$id.jpg"

    private suspend fun fetchMoreEpisodes(nextPage: String, page: Int, seasonNumber: Int?): List<Episode> {
        val out = ArrayList<Episode>()
        var currentPage = page
        while (true) {
            val res = app.get(
                "$WEB_BASE/episodes.php?id=$nextPage&page=$currentPage",
                headers = baseHeaders()
            ).parsed<WebPostResponse>()
            addEpisodes(out, res.episodes.orEmpty().filterNotNull(), seasonNumber)
            if (res.nextPageShow != 1 || res.nextPage.isNullOrBlank()) break
            currentPage++
        }
        return out
    }

    private suspend fun fetchEpisodesForSeason(seasonId: String, seasonNumber: Int): List<Episode> {
        val out = ArrayList<Episode>()
        var page = 1
        while (true) {
            val res = app.get(
                "$WEB_BASE/episodes.php?id=$seasonId&page=$page",
                headers = baseHeaders()
            ).parsed<WebPostResponse>()
            addEpisodes(out, res.episodes.orEmpty().filterNotNull(), seasonNumber)
            if (res.nextPageShow != 1 || res.nextPage.isNullOrBlank()) break
            page++
        }
        return out
    }

    /**
     * Full playback resolution:
     *  1) POST play.php -> h ("in=..."), u (player host)
     *  2) GET u?id&h          -> player page; reuse h from step 1
     *  3) playlist.php        -> "/hls/<id>.m3u8?in=<fresh>"
     *  4) resolve relative /hls against the player host -> absolute m3u8
     */
    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = tryParseJson<WebLoadData>(data)?.id
            ?: tryParseJson<WebId>(data)?.id
            ?: data.trim().removeSurrounding("\"")

        // Step 1 — mint the signed hash
        val formBody = okhttp3.FormBody.Builder().add("id", id).build()
        val tokenRes = app.post(
            "$WEB_BASE/play.php",
            headers = baseHeaders(mapOf("Referer" to "$WEB_BASE/home")),
            data = mapOf("id" to id)
        ).parsed<WebPlayToken>()

        val inParam = tokenRes.h?.takeIf { it.startsWith("in=") } ?: return false
        val playerHost = tokenRes.u?.takeIf { it.isNotBlank() } ?: "$PLAY_BASE/play.php"

        // Step 2 — player page (also validates the hash server-side)
        val playerHtml = try {
            app.get("$playerHost?id=$id&$inParam", headers = baseHeaders(mapOf("Referer" to "$WEB_BASE/"))).text
        } catch (_: Exception) {
            ""
        }

        // Step 3 — playlist with h from the player page's data-h attribute
        var file: String? = null
        val dataH = Regex("""data-h="([^"]+)"""").find(playerHtml)?.groupValues?.get(1)
        if (!dataH.isNullOrBlank()) {
            val tm = Regex("""data-time="(\d+)"""").find(playerHtml)?.groupValues?.get(1)
                ?: ((System.currentTimeMillis() / 1000).toString())
            val titleEnc = URLEncoder.encode(
                Regex("""data-title="([^"]*)"""").find(playerHtml)?.groupValues?.get(1).orEmpty(), "UTF-8"
            )
            try {
                val playlistText = app.get(
                    "$PLAY_BASE/playlist.php?id=$id&t=$titleEnc&tm=$tm&h=${java.net.URLEncoder.encode(dataH, "UTF-8")}",
                    headers = baseHeaders(mapOf("Referer" to CDN_REFERER))
                ).text
                file = parsePlaylistSource(playlistText)
            } catch (_: Exception) {
            }
        }
        if (file.isNullOrBlank()) {
            // fallback: reuse step-1 hash directly on playlist endpoint
            try {
                val playlistText = app.get(
                    "$PLAY_BASE/playlist.php?id=$id&h=${java.net.URLEncoder.encode(inParam, "UTF-8")}",
                    headers = baseHeaders(mapOf("Referer" to CDN_REFERER))
                ).text
                file = parsePlaylistSource(playlistText)
            } catch (_: Exception) {
            }
        }
        if (file.isNullOrBlank()) return false

        // Step 4 — absolute URL of the master playlist
        val streamUrl = when {
            file!!.startsWith("http") -> file
            else -> "$PLAY_BASE${if (file.startsWith("/")) "" else "/"}$file"
        }

        callback(
            newExtractorLink(name, name, streamUrl, type = ExtractorLinkType.M3U8) {
                referer = CDN_REFERER
            }
        )
        return true
    }

    private fun parsePlaylistSource(text: String): String? {
        return try {
            val arr = com.fasterxml.jackson.databind.ObjectMapper().readTree(text)
            val src = arr.firstOrNull()?.withArray<com.fasterxml.jackson.databind.JsonNode>("sources")
                ?.firstOrNull() ?: return null
            src.get("file")?.asText()
        } catch (_: Exception) {
            null
        }
    }
}
