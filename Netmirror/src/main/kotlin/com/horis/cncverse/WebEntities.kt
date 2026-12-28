package com.horis.cncverse

import com.fasterxml.jackson.annotation.JsonIgnoreProperties

data class WebId(val id: String)
data class WebLoadData(val title: String, val id: String)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebSearchResponse(
    val head: String? = null,
    val type: Int? = null,
    val searchResult: List<WebSearchItem>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebSearchItem(
    val id: String? = null,
    val t: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebSeason(
    val s: String? = null,
    val id: String? = null,
    val ep: String? = null,
    val sele: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebEpisode(
    val id: String = "",
    val t: String = "",
    val s: String = "",
    val ep: String = "",
    val ep_desc: String? = null,
    val time: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebSuggest(
    val id: String? = null,
    val d: String? = null,
    val ua: String? = null,
    val t: String? = null,
    val y: String? = null,
    val m: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebPostResponse(
    val status: String? = null,
    val error: String? = null,
    val title: String? = null,
    val year: String? = null,
    val ua: String? = null,
    val match: String? = null,
    val runtime: String? = null,
    val hdsd: String? = null,
    val type: String? = null,
    val director: String? = null,
    val writer: String? = null,
    val cast: String? = null,
    val genre: String? = null,
    val thismovieis: String? = null,
    val desc: String? = null,
    val season: List<WebSeason>? = null,
    val episodes: List<WebEpisode?>? = null,
    val nextPageShow: Int? = null,
    val nextPage: String? = null,
    val nextPageSeason: String? = null,
    val suggest: List<WebSuggest>? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebPlayToken(
    val h: String? = null,
    val u: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebPlaylistSource(
    val file: String? = null,
    val label: String? = null,
    val `type`: String? = null
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class WebPlaylistItem(
    val title: String? = null,
    val image2: String? = null,
    val sources: List<WebPlaylistSource>? = null
)
