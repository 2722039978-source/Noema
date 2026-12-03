package dev.noema.web

import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

enum class SearchProvider(val fixedUrl: String?) {
    Tavily("https://api.tavily.com/search"),
    Brave("https://api.search.brave.com/res/v1/web/search"),
    Serper("https://google.serper.dev/search"),
    SearXNG(null),
}

data class SearchHit(val title: String, val url: String, val domain: String, val summary: String)

data class SearchEndpoint(val provider: SearchProvider, val url: String) {
    init {
        require(provider.fixedUrl == null || provider.fixedUrl == url)
        require(publicUrl(url)?.let { it.query == null } == true)
    }

    internal fun request(query: String, key: String?): Request {
        require(query.isNotBlank() && query.length <= 1024 && query.none(Char::isISOControl))
        val builder = Request.Builder().header("Accept", "application/json")
        val target = requireNotNull(publicUrl(url))
        if (provider != SearchProvider.SearXNG) require(!key.isNullOrEmpty() && key.all { it in '!'..'~' })
        when (provider) {
            SearchProvider.Brave -> builder.url(target.newBuilder().addQueryParameter("q", query).addQueryParameter("count", "8").build())
                .header("X-Subscription-Token", requireNotNull(key))
            SearchProvider.SearXNG -> builder.url(target.newBuilder().addQueryParameter("q", query).addQueryParameter("format", "json").build())
            SearchProvider.Tavily, SearchProvider.Serper -> {
                val tavily = provider == SearchProvider.Tavily
                val json = buildJsonObject {
                    put(if (tavily) "query" else "q", query)
                    put(if (tavily) "max_results" else "num", 8)
                }
                builder.url(target).post(json.toString().toRequestBody("application/json".toMediaType()))
                if (tavily) builder.header("Authorization", "Bearer " + requireNotNull(key))
                else builder.header("X-API-KEY", requireNotNull(key))
            }
        }
        return builder.build()
    }

    fun decodeResults(raw: String): List<SearchHit> {
        val obj = dev.noema.skills.wire.parseWireJsonObject(raw)
        val rows = when (provider) {
            SearchProvider.Tavily, SearchProvider.SearXNG -> obj["results"]
            SearchProvider.Brave -> (obj["web"] as? JsonObject)?.get("results")
            SearchProvider.Serper -> obj["organic"]
        } as? JsonArray ?: return emptyList()
        return rows.asSequence().filterIsInstance<JsonObject>().mapNotNull { row ->
            fun string(key: String) = (row[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            val link = publicUrl(string(if (provider == SearchProvider.Serper) "link" else "url")) ?: return@mapNotNull null
            val summary = string(when (provider) {
                SearchProvider.Brave -> "description"
                SearchProvider.Serper -> "snippet"
                else -> "content"
            })
            SearchHit(htmlMarkdown(string("title").take(1024), link).take(200), link.toString(), link.host,
                htmlMarkdown(summary.take(8192), link).take(1000))
        }.distinctBy { it.url }.take(8).toList()
    }
}

