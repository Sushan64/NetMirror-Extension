package com.horis.cncverse

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.CommonActivity
import com.lagradost.cloudstream3.utils.*
import com.lagradost.cloudstream3.utils.AppUtils.toJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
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

        // Used only for the bounded parallel title lookup of web-home cards.
        private val homeClient by lazy { OkHttpClient() }
    }

    override var mainUrl = WEB_BASE
    override val hasMainPage = true
    override val supportedTypes = setOf(TvType.Movie, TvType.TvSeries)
    override var lang = "hi"

    /** per-provider display hint for the home page row, e.g. "Netflix" */
    protected abstract fun homeTitle(): String

    /** net11.cc OTT selector cookie for this provider's web home. */
    protected open fun homeOtt(): String? = when (homeTitle()) {
        "Netflix" -> "nf"
        "Prime Video" -> "pv"
        "Hotstar" -> "hs"
        "Disney+" -> "dp"
        else -> null
    }

    private data class WebHomeCard(val id: String, val poster: String, val rank: Int? = null)
    private data class WebHomeRow(val title: String, val cards: List<WebHomeCard>)
    private data class WebHomeMeta(
        val title: String,
        val type: String? = null,
        val year: Int? = null,
        val score: Double? = null
    )
    private data class WebBillboard(
        val id: String,
        val backdrop: String? = null,
        val logo: String? = null
    )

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

    private fun cleanHtmlTitle(raw: String): String = raw
        .replace("&amp;", "&")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&quot;", "\"")
        .replace("&nbsp;", " ")
        .replace(Regex("<[^>]+>"), "")
        .trim()

    /**
     * net11.cc renders the real home rows (same order, row names and card order as
     * the website) as server HTML once the login + ott cookies are present. The
     * card DOM only carries ids and a placeholder aria-label, so titles are resolved
     * from post.php?id=... in a small bounded parallel batch and cached in prefs.
     */
    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse? {
        if (page > 1) return null

        val webRows = try { fetchWebHomeRows() } catch (_: Exception) { emptyList() }
        if (webRows.isNotEmpty()) {
            return newHomePageResponse(webRows, hasNext = false)
        }

        // Fallback when not logged in / the web home is unavailable: keep the
        // provider usable with the public search endpoint.
        val keywords = listOf("a", "the", "love", "king", "indian")
        val items = ArrayList<HomePageList>()
        for (kw in keywords) {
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
                    items.add(HomePageList("NetMirror \u2014 \"$kw\"", results, isHorizontalImages = false))
                }
            } catch (_: Exception) {
                // skip failed row
            }
        }
        return newHomePageResponse(items, hasNext = false)
    }

    private suspend fun fetchWebHomeRows(): List<HomePageList> {
        val rawCookie = NetflixMirrorStorage.getWebCookie()?.takeIf { it.isNotBlank() }
        val cookie = rawCookie?.let { withHomeOtt(it) }
        val headers = mutableMapOf(
            "User-Agent" to USER_AGENT,
            "Referer" to "$WEB_BASE/home",
            "Accept" to "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language" to "en-US,en;q=0.9"
        )
        if (cookie != null) headers["Cookie"] = cookie

        val html = app.get("$WEB_BASE/home", headers = headers).text
        val rows = parseWebHomeRows(html)
        if (rows.isEmpty()) return emptyList()

        val uniqueCards = rows.flatMap { it.cards }.distinctBy { it.id }
        val metas = resolveHomeMetas(uniqueCards)
        if (metas.isEmpty()) return emptyList()

        val billboard = parseWebBillboard(html)
        val heroMeta = billboard?.let { bb ->
            metas[bb.id] ?: fetchPostMeta(bb.id)?.also { meta ->
                NetflixMirrorStorage.saveHomeMetas(mapOf(bb.id to homeMetaToJson(meta)))
                NetflixMirrorStorage.saveHomeTitles(mapOf(bb.id to meta.title))
            }
        }

        val out = ArrayList<HomePageList>(rows.size + 1)
        if (billboard != null && heroMeta != null && hasPatchedHeroSupport()) {
            NetflixMirrorStorage.saveHeroArt(billboard.id, billboard.backdrop, billboard.logo)
            val heroImage = billboard.backdrop ?: poster(billboard.id)
            val heroItem = newMovieSearchResponse(
                name = heroMeta.title,
                url = WebId(billboard.id).toJson(),
                type = if (heroMeta.type == "t") TvType.TvSeries else TvType.Movie
            ) {
                posterUrl = heroImage
                year = heroMeta.year
                score = heroMeta.score?.let { Score.from100(it) }
            }
            // Hidden row understood by the patched CloudStream 4.9.1 hero loader.
            out.add(HomePageList(name = "__hero__", list = listOf(heroItem), isHorizontalImages = false))
        }

        for (row in rows) {
            val isTop10 = row.title.startsWith("Top 10", ignoreCase = true)
            val results = row.cards.mapNotNull { card ->
                val meta = metas[card.id] ?: return@mapNotNull null
                val display = if (isTop10 && card.rank != null) "${card.rank}. ${meta.title}" else meta.title
                // MovieBox-style native card pattern: typed MovieSearchResponse with year/rating.
                newMovieSearchResponse(
                    name = display,
                    url = WebId(card.id).toJson(),
                    type = if (meta.type == "t") TvType.TvSeries else TvType.Movie
                ) {
                    posterUrl = card.poster
                    year = meta.year
                    score = meta.score?.let { Score.from100(it) }
                }
            }
            if (results.isNotEmpty()) {
                out.add(
                    HomePageList(
                        name = row.title,
                        list = results,
                        // Same native row style as MovieBoxIN: portrait poster cards.
                        isHorizontalImages = false
                    )
                )
            }
        }
        return out
    }

    private fun withHomeOtt(rawCookie: String): String {
        val ott = homeOtt()?.takeIf { it.isNotBlank() } ?: return rawCookie
        val stripped = rawCookie.split(";")
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("ott=") }
            .joinToString("; ")
        return if (stripped.isEmpty()) "ott=$ott" else "$stripped; ott=$ott"
    }

    /**
     * The hidden "__hero__" row is only understood by the patched CloudStream 4.9.1 core.
     * Stock CloudStream must never receive that row, otherwise it would render as a normal row.
     */
    private fun hasPatchedHeroSupport(): Boolean {
        return try {
            Class.forName("com.lagradost.cloudstream3.ui.home.HomeViewModel")
                .declaredFields.any { it.name == "HERO_ROW_NAME" }
        } catch (_: Throwable) {
            false
        }
    }

    private fun parseWebBillboard(html: String): WebBillboard? {
        val billboardRow = html.indexOf("class=\"billboard-row\"")
        if (billboardRow < 0) return null
        val note = html.indexOf("class=\"dlappmsg\"", billboardRow)
        val end = if (note > billboardRow) note else minOf(html.length, billboardRow + 25000)
        val part = html.substring(billboardRow, end)

        val id = Regex("class=\"billboard-links[^\"]*\"[^>]*data-post=\"([A-Za-z0-9]+)\"")
            .find(part)?.groupValues?.get(1) ?: return null
        val backdrop = Regex("<img class=\"hero[^\"]*\"[^>]*src=\"([^\"]+)\"")
            .find(part)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
        val logo = Regex("<img[^>]*class=\"title-logo\"[^>]*src=\"([^\"]+)\"")
            .find(part)?.groupValues?.get(1)?.takeIf { it.startsWith("http") }
        return WebBillboard(id = id, backdrop = backdrop, logo = logo)
    }

    private fun parseWebHomeRows(html: String): List<WebHomeRow> {
        val rowMarker = "<div class=\"lolomoRow "
        val starts = ArrayList<Int>()
        var pos = html.indexOf(rowMarker)
        while (pos >= 0) {
            starts.add(pos)
            pos = html.indexOf(rowMarker, pos + rowMarker.length)
        }
        if (starts.isEmpty()) return emptyList()

        val titleRegex = Regex("<div class=\"row-header-title\">(.*?)</div>", RegexOption.DOT_MATCHES_ALL)
        val cardStartRegex = Regex("<div class=\"slider-item[^\"]*\"[^>]*?data-post=\"([A-Za-z0-9]+)\"")
        val imageRegex = Regex("(?:data-src|src)=\"(https://imgcdn\\.kim/[^\"]+)\"")

        val rows = ArrayList<WebHomeRow>()
        for (i in starts.indices) {
            val end = if (i + 1 < starts.size) starts[i + 1] else html.length
            val part = html.substring(starts[i], end)
            val rowTitle = titleRegex.find(part)?.groupValues?.get(1)?.let { cleanHtmlTitle(it) }
                ?.takeIf { it.isNotBlank() } ?: continue

            val cardMatches = cardStartRegex.findAll(part).toList()
            if (cardMatches.isEmpty()) continue

            val isTop10 = rowTitle.startsWith("Top 10", ignoreCase = true)
            val cards = cardMatches.mapIndexedNotNull { index, match ->
                val id = match.groupValues[1]
                if (id.length < 4) return@mapIndexedNotNull null
                val cardEnd = if (index + 1 < cardMatches.size) cardMatches[index + 1].range.first else part.length
                val cardHtml = part.substring(match.range.first, cardEnd)
                val image = imageRegex.find(cardHtml)?.groupValues?.get(1)
                    ?: "$IMG_BASE/poster/341/$id.jpg"
                WebHomeCard(
                    id = id,
                    poster = if (image.startsWith("//")) "https:$image" else image,
                    rank = if (isTop10) index + 1 else null
                )
            }.distinctBy { it.id }

            if (cards.isNotEmpty()) rows.add(WebHomeRow(rowTitle, cards))
        }
        return rows
    }

    private suspend fun resolveHomeMetas(cards: List<WebHomeCard>): Map<String, WebHomeMeta> {
        val cached = HashMap<String, WebHomeMeta>()
        val missing = ArrayList<String>()
        for (card in cards) {
            val raw = NetflixMirrorStorage.getHomeMeta(card.id)
            val known = raw?.let { parseHomeMeta(it) }
            if (known != null) cached[card.id] = known else missing.add(card.id)
        }
        if (missing.isEmpty()) return cached

        val semaphore = Semaphore(20)
        val fetched = coroutineScope {
            missing.map { id ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        val meta = fetchPostMeta(id)
                        if (meta != null) id to meta else null
                    }
                }
            }.awaitAll().filterNotNull().toMap()
        }
        if (fetched.isNotEmpty()) {
            NetflixMirrorStorage.saveHomeMetas(fetched.mapValues { (_, m) -> homeMetaToJson(m) })
            NetflixMirrorStorage.saveHomeTitles(fetched.mapValues { (_, m) -> m.title })
        }
        cached.putAll(fetched)

        // If a metadata refresh failed for an id that had a cached title from v50, keep the card usable.
        for (card in cards) {
            if (!cached.containsKey(card.id)) {
                NetflixMirrorStorage.getHomeTitle(card.id)?.let { title ->
                    cached[card.id] = WebHomeMeta(title = title)
                }
            }
        }
        return cached
    }

    private fun parseHomeMeta(raw: String): WebHomeMeta? {
        return try {
            val json = JSONObject(raw)
            val title = json.optString("title").takeIf { it.isNotBlank() && it != "null" } ?: return null
            WebHomeMeta(
                title = title,
                type = json.optString("type").takeIf { it.isNotBlank() && it != "null" },
                year = if (json.isNull("year")) null else json.optInt("year").takeIf { it > 0 },
                score = if (json.isNull("score")) null else json.optDouble("score").takeIf { !it.isNaN() }
            )
        } catch (_: Throwable) {
            null
        }
    }

    private fun homeMetaToJson(meta: WebHomeMeta): String {
        return JSONObject()
            .put("title", meta.title)
            .put("type", meta.type ?: JSONObject.NULL)
            .put("year", meta.year ?: JSONObject.NULL)
            .put("score", meta.score ?: JSONObject.NULL)
            .toString()
    }

    private suspend fun fetchPostMeta(id: String): WebHomeMeta? = withContext(Dispatchers.IO) {
        try {
            val cookie = NetflixMirrorStorage.getWebCookie()
            val builder = Request.Builder()
                .url("$WEB_BASE/post.php?id=$id")
                .header("User-Agent", USER_AGENT)
                .header("Referer", "$WEB_BASE/home")
                .header("Accept", "application/json, text/plain, */*")
                .header("X-Requested-With", "XMLHttpRequest")
            if (!cookie.isNullOrBlank()) builder.header("Cookie", cookie)
            homeClient.newCall(builder.build()).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string().orEmpty()
                if (body.isBlank() || !body.trimStart().startsWith("{")) return@use null
                val json = JSONObject(body)
                if (json.optString("status") != "y") return@use null
                val title = json.optString("title").takeIf { it.isNotBlank() && it != "null" }
                    ?: return@use null
                WebHomeMeta(
                    title = title,
                    type = json.optString("type").takeIf { it == "m" || it == "t" },
                    year = json.optString("year").toIntOrNull(),
                    score = json.optString("match").substringBefore("%").trim().toDoubleOrNull()
                )
            }
        } catch (_: Throwable) {
            null
        }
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
                backgroundPosterUrl = NetflixMirrorStorage.getHeroBackdrop(id) ?: poster(id)
                logoUrl = NetflixMirrorStorage.getHeroLogo(id)
                plot = data.desc
                year = data.year?.toIntOrNull()
                tags = genre?.takeIf { it.isNotEmpty() } ?: data.thismovieis?.split(",")?.map(String::trim)?.filter(String::isNotEmpty)
                actors = cast
                score = Score.from100(data.match?.substringBefore("%")?.trim()?.toDoubleOrNull())
                this.duration = convertRuntimeToMinutes(data.runtime.orEmpty())
                this.recommendations = recommendations
            }
        } else {
            newMovieLoadResponse(title, url, TvType.Movie, WebLoadData(title, id).toJson()) {
                posterUrl = poster(id)
                backgroundPosterUrl = NetflixMirrorStorage.getHeroBackdrop(id) ?: poster(id)
                logoUrl = NetflixMirrorStorage.getHeroLogo(id)
                plot = data.desc
                year = data.year?.toIntOrNull()
                tags = genre
                actors = cast
                score = Score.from100(data.match?.substringBefore("%")?.trim()?.toDoubleOrNull())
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
